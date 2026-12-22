package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryAttempt
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationProperties
import com.hookfault.signing.DemoSigningKey
import com.hookfault.signing.DemoSigningKeyUnavailableException
import com.hookfault.signing.SignedWebhookEvent
import com.hookfault.signing.WebhookEventSigner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class InvalidSignatureScenarioTest {
    @TempDir
    lateinit var directory: Path
    private val now = Instant.parse("2026-12-05T10:00:00Z")
    private val endpoint = WebhookEndpoint(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks", now)
    private val factory = WebhookEventFactory(Clock.fixed(now, ZoneOffset.UTC))
    private val serializer = WebhookEventSerializer(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())
    private val destinations = WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090")))
    private val endpoints = Mockito.mock(WebhookEndpointService::class.java) { endpoint }
    private val sent = mutableListOf<SignedWebhookEvent>()
    private val records = mutableListOf<WebhookDeliveryAttempt>()
    private var httpStatus: Int? = 401
    private var failure: WebhookAttemptFailure? = null
    private lateinit var stored: SerializedWebhookEvent
    private lateinit var scenario: WebhookTestScenario
    private var finished: WebhookTestRunStatus? = null
    private val repository = Mockito.mock(WebhookTestRunRepository::class.java) { call ->
        when (call.method.name) {
            "create" -> { stored = call.getArgument(2); scenario = call.getArgument(3); null }
            "finish" -> { finished = call.getArgument(1); null }
            "findById" -> {
                val attempts = records.map { TestRunAttemptResponse(it.id, it.attemptNumber, it.outcome,
                    it.httpStatus, it.failureReason, it.durationMs, it.startedAt, it.completedAt) }
                WebhookTestRunResponse(stored.envelope.runId, endpoint.id, scenario.name, checkNotNull(finished),
                    now, now, stored.envelope, attempts.firstOrNull(), scenario.plannedDeliveries, attempts)
            }
            else -> error("Unexpected repository call")
        }
    }
    private val delivery = Mockito.mock(WebhookDeliveryService::class.java) { call ->
        val event = call.getArgument<SignedWebhookEvent>(1)
        sent.add(event)
        WebhookDeliveryAttempt(UUID.randomUUID(), endpoint.id, event.event.envelope.runId, event.event.envelope.id,
            call.getArgument(2), now, now, 0,
            if (failure == null) WebhookAttemptOutcome.HTTP_RESPONSE else WebhookAttemptOutcome.FAILED,
            httpStatus, failure).also { records.add(it) }
    }
    private lateinit var signer: WebhookEventSigner
    private lateinit var subject: WebhookTestRunService

    @BeforeEach
    fun configure() {
        val key = Files.write(directory.resolve("test-key"), ByteArray(32) { it.toByte() })
        signer = WebhookEventSigner(DemoSigningKey(MockEnvironment().withProperty("HOOKFAULT_DEMO_SIGNING_KEY_FILE", key.toString())))
        subject = service(signer)
    }

    @Test
    fun changesOnlyOneSignatureDigitAndPreservesBodyTimestampAndHeaderFormat() {
        val result = subject.execute(endpoint.id, WebhookTestScenario.INVALID_SIGNATURE)
        val outbound = sent.single()
        val valid = signer.sign(stored, Instant.ofEpochSecond(outbound.timestamp))
        assertThat(outbound.event).isSameAs(stored)
        assertThat(outbound.event.bodyBytes()).isEqualTo(stored.bodyBytes())
        assertThat(outbound.timestamp).isEqualTo(valid.timestamp)
        assertThat(outbound.signature).matches("v1=[0-9a-f]{64}")
        assertThat(outbound.signature.zip(valid.signature).count { (actual, expected) -> actual != expected }).isEqualTo(1)
        assertThat(result.event).isEqualTo(stored.envelope)
        assertThat(result.plannedDeliveries).isEqualTo(1)
        assertThat(result.attempts.map { it.attemptNumber }).containsExactly(1)
        assertThat(result.signatureReaction).isEqualTo(InvalidSignatureReaction.REJECTED_WITH_401)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.FAILED)
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 204, 299, 301, 400, 401, 403, 404, 429, 500, 503])
    fun describesOnlyTheCompleteResponseActuallyReceived(status: Int) {
        httpStatus = status
        val result = subject.execute(endpoint.id, WebhookTestScenario.INVALID_SIGNATURE)
        val expected = when (status) {
            401 -> InvalidSignatureReaction.REJECTED_WITH_401
            in 200..299 -> InvalidSignatureReaction.ACCEPTED_WITH_2XX
            else -> InvalidSignatureReaction.OTHER_HTTP_RESPONSE
        }
        assertThat(result.signatureReaction).isEqualTo(expected)
        assertThat(result.attempt?.httpStatus).isEqualTo(status)
        assertThat(result.status).isEqualTo(if (status in 200..299) WebhookTestRunStatus.HTTP_ACCEPTED else WebhookTestRunStatus.FAILED)
        assertThat(sent).hasSize(1)
    }

    @ParameterizedTest
    @EnumSource(WebhookAttemptFailure::class)
    fun anObserved401DoesNotBecomeAConfirmedRejectionWhenDeliveryFailed(reason: WebhookAttemptFailure) {
        failure = reason
        val result = subject.execute(endpoint.id, WebhookTestScenario.INVALID_SIGNATURE)
        assertThat(result.signatureReaction).isEqualTo(InvalidSignatureReaction.DELIVERY_FAILURE)
        assertThat(result.attempt?.httpStatus).isEqualTo(401)
        assertThat(result.attempt?.failureReason).isEqualTo(reason)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.FAILED)
        assertThat(sent).hasSize(1)
    }

    @Test
    fun doesNotInventAResponseWhenNoHeadersWereReceived() {
        httpStatus = null
        failure = WebhookAttemptFailure.TIMEOUT
        val result = subject.execute(endpoint.id, WebhookTestScenario.INVALID_SIGNATURE)
        assertThat(result.signatureReaction).isEqualTo(InvalidSignatureReaction.DELIVERY_FAILURE)
        assertThat(result.attempt?.httpStatus).isNull()
    }

    @ParameterizedTest
    @EnumSource(value = WebhookTestScenario::class, names = ["HAPPY_PATH", "DUPLICATE_DELIVERY"])
    fun keepsValidSignaturesAndNoFaultReactionForOtherScenarios(value: WebhookTestScenario) {
        httpStatus = 204
        val result = subject.execute(endpoint.id, value)
        assertThat(result.signatureReaction).isNull()
        assertThat(sent).hasSize(value.plannedDeliveries)
        sent.forEach { assertThat(it.signature).isEqualTo(signer.sign(it.event, Instant.ofEpochSecond(it.timestamp)).signature) }
    }

    @Test
    fun leavesAnUnfinishedFaultPendingRatherThanClaimingRejection() {
        val event = factory.userCreated(UUID.randomUUID(), UUID.randomUUID())
        val pending = WebhookTestRunResponse(event.runId, endpoint.id, "INVALID_SIGNATURE", WebhookTestRunStatus.IN_PROGRESS,
            now, null, event, null)
        assertThat(pending.signatureReaction).isEqualTo(InvalidSignatureReaction.PENDING)
        val inProgress = TestRunAttemptResponse(UUID.randomUUID(), 1, WebhookAttemptOutcome.IN_PROGRESS, null, null, null, now, null)
        assertThat(pending.copy(attempt = inProgress, attempts = listOf(inProgress)).signatureReaction).isEqualTo(InvalidSignatureReaction.PENDING)
    }

    @Test
    fun stillRequiresAConfiguredKeyBeforeCreatingTheFaultRun() {
        val unavailable = service(WebhookEventSigner(DemoSigningKey(MockEnvironment())))
        assertThatThrownBy { unavailable.execute(endpoint.id, WebhookTestScenario.INVALID_SIGNATURE) }
            .isInstanceOf(DemoSigningKeyUnavailableException::class.java)
        Mockito.verifyNoInteractions(repository, delivery)
    }

    private fun service(signer: WebhookEventSigner) =
        WebhookTestRunService(endpoints, destinations, factory, serializer, signer, delivery, repository, WebhookRetryDelay())
}
