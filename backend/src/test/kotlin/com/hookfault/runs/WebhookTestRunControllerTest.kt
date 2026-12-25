package com.hookfault.runs

import com.hookfault.api.ApiExceptionHandler
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.endpoints.WebhookEndpointNotFoundException
import com.hookfault.events.DemoUserCreatedPayload
import com.hookfault.events.WebhookEventEnvelope
import com.hookfault.events.WebhookEventType
import com.hookfault.http.ApiRequestBodyLimitFilter
import com.hookfault.signing.DemoSigningKeyUnavailableException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.time.Instant
import java.util.UUID

class WebhookTestRunControllerTest {
    private val path = "/api/v1/test-runs"
    private val service = Mockito.mock(WebhookTestRunService::class.java)
    private val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
    private val validator = LocalValidatorFactoryBean().apply { afterPropertiesSet() }
    private val mvc = MockMvcBuilders.standaloneSetup(WebhookTestRunController(service))
        .setControllerAdvice(ApiExceptionHandler()).setValidator(validator)
        .setMessageConverters(JacksonJsonHttpMessageConverter(mapper))
        .addFilters<StandaloneMockMvcBuilder>(ApiRequestBodyLimitFilter(mapper)).build()
    private val id = UUID.randomUUID()
    private val endpoint = UUID.randomUUID()
    private val now = Instant.parse("2026-11-27T10:00:00Z")
    private val run = WebhookTestRunResponse(
        id, endpoint, "HAPPY_PATH", WebhookTestRunStatus.HTTP_ACCEPTED, now, now,
        WebhookEventEnvelope(1, UUID.randomUUID(), WebhookEventType.DEMO_USER_CREATED, now, id,
            DemoUserCreatedPayload(UUID.randomUUID(), "Demo user")),
        TestRunAttemptResponse(UUID.randomUUID(), 1, WebhookAttemptOutcome.HTTP_RESPONSE, 204, null, 15, now, now),
    )

    @AfterEach
    fun closeValidator() = validator.close()

    @Test
    fun createsARunWithAnExplicitSafeResponseLocationAndNoCache() {
        Mockito.`when`(service.execute(endpoint)).thenReturn(run)
        val result = mvc.perform(post(path).contentType("application/json").content("""{"endpointId":"$endpoint"}""")).andReturn()
        assertThat(result.response.status).isEqualTo(201)
        assertThat(result.response.getHeader("Location")).isEqualTo("$path/$id")
        assertThat(result.response.getHeader("Cache-Control")).isEqualTo("no-store")
        val body = mapper.readTree(result.response.contentAsString)
        assertThat(body.size()).isEqualTo(13)
        assertThat(body.path("attempt").size()).isEqualTo(8)
        assertThat(body.path("attempts").size()).isEqualTo(1)
        assertThat(body.path("plannedDeliveries").asInt()).isEqualTo(1)
        assertThat(body.path("id").asString()).isEqualTo(id.toString())
        assertThat(body.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(body.path("signatureReaction").isNull).isTrue()
        assertThat(body.path("retryOutcome").isNull).isTrue()
        assertThat(body.path("maxAttempts").asInt()).isEqualTo(1)
        assertThat(result.response.contentAsString).doesNotContain("\"signature\":", "X-HookFault-Signature", "secret", "event_body")
        Mockito.verify(service).execute(endpoint)
    }

    @Test
    fun readsUppercaseCanonicalIdsWithoutExecutingAnotherRun() {
        Mockito.`when`(service.get(id)).thenReturn(run)
        val result = mvc.perform(get("$path/${id.toString().uppercase()}")).andReturn()
        assertThat(result.response.status).isEqualTo(200)
        assertThat(result.response.getHeader("Cache-Control")).isEqualTo("no-store")
        Mockito.verify(service).get(id)
        Mockito.verifyNoMoreInteractions(service)
    }

    @Test
    fun listsRunMetadataWithDefaultPaginationAndNoCache() {
        val summary = WebhookTestRunSummary(id, endpoint, run.event.id, run.scenario, run.status, now, now, 1, 1)
        Mockito.`when`(service.list(20, 0)).thenReturn(WebhookTestRunListResponse(listOf(summary), 20, 0, false))
        val response = mvc.perform(get(path)).andReturn().response
        assertThat(response.status).isEqualTo(200)
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store")
        val body = mapper.readTree(response.contentAsString)
        assertThat(body.size()).isEqualTo(4)
        assertThat(body.path("items").first().size()).isEqualTo(9)
        assertThat(body.path("items").first().path("id").asString()).isEqualTo(id.toString())
        assertThat(response.contentAsString).doesNotContain("payload", "event_body", "X-HookFault", "Demo user")
        Mockito.verify(service).list(20, 0)
        Mockito.verifyNoMoreInteractions(service)
    }

    @Test
    fun listsAttemptPagesUsingCanonicalIdsAndExplicitPagination() {
        Mockito.`when`(service.listAttempts(id, 1, 2)).thenReturn(TestRunAttemptListResponse(id, listOf(checkNotNull(run.attempt)), 1, 2, false))
        val response = mvc.perform(get("$path/${id.toString().uppercase()}/attempts?limit=1&offset=2")).andReturn().response
        assertThat(response.status).isEqualTo(200)
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store")
        val body = mapper.readTree(response.contentAsString)
        assertThat(body.size()).isEqualTo(5)
        assertThat(body.path("items").first().size()).isEqualTo(8)
        assertThat(body.path("runId").asString()).isEqualTo(id.toString())
        assertThat(body.path("offset").asInt()).isEqualTo(2)
        Mockito.verify(service).listAttempts(id, 1, 2)
        Mockito.verifyNoMoreInteractions(service)
    }

    @ParameterizedTest
    @ValueSource(strings = ["invalid", "1-1-1-1-1", "00000000000000000000000000000000"])
    fun rejectsInvalidIdsForAttemptHistory(value: String) {
        problem(mvc.perform(get("$path/$value/attempts")).andReturn(), 400, "INVALID_RUN_ID")
        Mockito.verifyNoInteractions(service)
    }

    @Test
    fun reportsInvalidHistoryPaginationAndUnknownRunsSafely() {
        Mockito.`when`(service.list(0, 0)).thenThrow(InvalidTestRunPaginationException())
        problem(mvc.perform(get("$path?limit=0")).andReturn(), 400, "INVALID_PAGINATION")
        Mockito.`when`(service.listAttempts(id, 20, 0)).thenThrow(WebhookTestRunNotFoundException())
        problem(mvc.perform(get("$path/$id/attempts")).andReturn(), 404, "RUN_NOT_FOUND")
    }

    @ParameterizedTest
    @ValueSource(strings = ["{", "{}", "null", "[]", "{\"endpointId\":null}", "{\"endpointId\":{}}", "{\"endpointId\":[]}"])
    fun rejectsMalformedOrMissingInputBeforeExecuting(body: String) {
        problem(mvc.perform(post(path).contentType("application/json").content(body)).andReturn(), 400, "INVALID_JSON")
        Mockito.verifyNoInteractions(service)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "invalid", "1-1-1-1-1", "00000000000000000000000000000000"])
    fun returnsSafeFieldValidationForNonCanonicalEndpointIds(value: String) {
        val result = mvc.perform(post(path).contentType("application/json")
            .content(mapper.writeValueAsString(mapOf("endpointId" to value)))).andReturn()
        problem(result, 400, "VALIDATION_FAILED")
        assertThat(mapper.readTree(result.response.contentAsString).path("errors").first().path("field").asString())
            .isEqualTo("endpointId")
        Mockito.verifyNoInteractions(service)
    }

    @ParameterizedTest
    @ValueSource(strings = ["url", "payload", "repeatCount", "plannedDeliveries", "maxAttempts", "retryDelayMs"])
    fun rejectsUnsupportedFieldsInsteadOfSilentlyRunningAnotherScenario(field: String) {
        val body = mapper.writeValueAsString(mapOf("endpointId" to endpoint.toString(), field to "do-not-expose"))
        val result = mvc.perform(post(path).contentType("application/json").content(body)).andReturn()
        problem(result, 400, "INVALID_JSON")
        assertThat(result.response.contentAsString).doesNotContain("do-not-expose")
        Mockito.verifyNoInteractions(service)
    }

    @Test
    fun acceptsTheDuplicateScenarioAndExposesAllItsAttempts() {
        val attempts = (1..3).map { checkNotNull(run.attempt).copy(id = UUID.randomUUID(), attemptNumber = it) }
        val duplicate = run.copy(scenario = "DUPLICATE_DELIVERY", plannedDeliveries = 3, attempt = attempts.first(), attempts = attempts, maxAttempts = 3)
        Mockito.`when`(service.execute(endpoint, WebhookTestScenario.DUPLICATE_DELIVERY)).thenReturn(duplicate)
        val result = mvc.perform(post(path).contentType("application/json")
            .content("""{"endpointId":"$endpoint","scenario":"DUPLICATE_DELIVERY"}""")).andReturn()
        assertThat(result.response.status).isEqualTo(201)
        val body = mapper.readTree(result.response.contentAsString)
        assertThat(body.path("scenario").asString()).isEqualTo("DUPLICATE_DELIVERY")
        assertThat(body.path("plannedDeliveries").asInt()).isEqualTo(3)
        assertThat(body.path("attempts").size()).isEqualTo(3)
        assertThat(body.path("attempt")).isEqualTo(body.path("attempts").first())
        Mockito.verify(service).execute(endpoint, WebhookTestScenario.DUPLICATE_DELIVERY)
    }

    @Test
    fun exposesExplicitRejectionAsHttpEvidenceRatherThanAPassedSecurityVerdict() {
        val rejectedAttempt = checkNotNull(run.attempt).copy(httpStatus = 401)
        val rejected = run.copy(scenario = "INVALID_SIGNATURE", status = WebhookTestRunStatus.FAILED,
            attempt = rejectedAttempt, attempts = listOf(rejectedAttempt))
        Mockito.`when`(service.execute(endpoint, WebhookTestScenario.INVALID_SIGNATURE)).thenReturn(rejected)
        val result = mvc.perform(post(path).contentType("application/json")
            .content("""{"endpointId":"$endpoint","scenario":"INVALID_SIGNATURE"}""")).andReturn()
        assertThat(result.response.status).isEqualTo(201)
        val body = mapper.readTree(result.response.contentAsString)
        assertThat(body.path("status").asString()).isEqualTo("FAILED")
        assertThat(body.path("signatureReaction").asString()).isEqualTo("REJECTED_WITH_401")
        assertThat(body.path("attempt").path("httpStatus").asInt()).isEqualTo(401)
        assertThat(body.path("plannedDeliveries").asInt()).isEqualTo(1)
        assertThat(body.path("attempts").size()).isEqualTo(1)
        assertThat(result.response.contentAsString).doesNotContain("\"signature\":", "X-HookFault-Signature", "secret")
        Mockito.verify(service).execute(endpoint, WebhookTestScenario.INVALID_SIGNATURE)
    }

    @Test
    fun acceptsTheRetryScenarioAndExposesItsLimitAndFinalOutcome() {
        val first = checkNotNull(run.attempt).copy(httpStatus = 500)
        val second = first.copy(id = UUID.randomUUID(), attemptNumber = 2, httpStatus = 204)
        val retried = run.copy(scenario = "TRANSIENT_FAILURE", attempt = first, attempts = listOf(first, second), maxAttempts = 3)
        Mockito.`when`(service.execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE)).thenReturn(retried)
        val response = mvc.perform(post(path).contentType("application/json")
            .content("""{"endpointId":"$endpoint","scenario":"TRANSIENT_FAILURE"}""")).andReturn().response
        assertThat(response.status).isEqualTo(201)
        val body = mapper.readTree(response.contentAsString)
        assertThat(body.path("maxAttempts").asInt()).isEqualTo(3)
        assertThat(body.path("retryOutcome").asString()).isEqualTo("DELIVERED")
        assertThat(body.path("attempts").size()).isEqualTo(2)
        Mockito.verify(service).execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE)
    }

    @ParameterizedTest
    @ValueSource(strings = ["\"UNKNOWN\"", "\"DUPLICATE\"", "\"duplicate_delivery\"", "\"\"", "0", "1", "true", "null", "{}", "[]"])
    fun rejectsUnsupportedOrNonStringScenariosBeforeExecution(scenario: String) {
        val result = mvc.perform(post(path).contentType("application/json")
            .content("""{"endpointId":"$endpoint","scenario":$scenario}""")).andReturn()
        problem(result, 400, "INVALID_JSON")
        Mockito.verifyNoInteractions(service)
    }

    @ParameterizedTest
    @ValueSource(strings = ["invalid", "1-1-1-1-1", "00000000000000000000000000000000"])
    fun rejectsInvalidRunIdsWithoutCallingTheService(value: String) {
        problem(mvc.perform(get("$path/$value")).andReturn(), 400, "INVALID_RUN_ID")
        Mockito.verifyNoInteractions(service)
    }

    @Test
    fun distinguishesAMissingRunAndAMissingEndpoint() {
        Mockito.`when`(service.get(id)).thenThrow(WebhookTestRunNotFoundException())
        problem(mvc.perform(get("$path/$id")).andReturn(), 404, "RUN_NOT_FOUND")
        Mockito.`when`(service.execute(endpoint)).thenThrow(WebhookEndpointNotFoundException())
        problem(mvc.perform(post(path).contentType("application/json").content("""{"endpointId":"$endpoint"}""")).andReturn(),
            404, "ENDPOINT_NOT_FOUND")
    }

    @Test
    fun reportsUnavailableSigningWithoutExposingKeyDetails() {
        Mockito.`when`(service.execute(endpoint)).thenThrow(DemoSigningKeyUnavailableException())
        val result = mvc.perform(post("$path?token=do-not-expose").contentType("application/json")
            .content("""{"endpointId":"$endpoint"}""")).andReturn()
        problem(result, 503, "SIGNING_NOT_CONFIGURED")
        assertThat(result.response.contentAsString).doesNotContain("do-not-expose", "HOOKFAULT_DEMO_SIGNING_KEY_FILE", "/run/secrets")
    }

    @Test
    fun appliesTheExistingBodyLimitBeforeExecution() {
        problem(mvc.perform(post(path).contentType("application/json").content("x".repeat(16385))).andReturn(),
            413, "REQUEST_TOO_LARGE")
        Mockito.verifyNoInteractions(service)
    }

    private fun problem(result: MvcResult, status: Int, code: String) {
        assertThat(result.response.status).isEqualTo(status)
        assertThat(result.response.contentType).startsWith("application/problem+json")
        val body = mapper.readTree(result.response.contentAsString)
        assertThat(body.size()).isEqualTo(7)
        assertThat(body.path("code").asString()).isEqualTo(code)
        assertThat(body.path("instance").asString()).doesNotContain("?")
    }
}
