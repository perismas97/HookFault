package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationProperties
import com.hookfault.http.WebhookDestinationRejectedException
import com.hookfault.signing.DemoSigningKey
import com.hookfault.signing.DemoSigningKeyUnavailableException
import com.hookfault.signing.WebhookEventSigner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class WebhookTestRunServiceTest {
    private val endpointId = UUID.randomUUID()
    private val now = Instant.parse("2026-11-27T10:00:00Z")
    private val endpoints = Mockito.mock(WebhookEndpointService::class.java)
    private val delivery = Mockito.mock(WebhookDeliveryService::class.java)
    private val runs = Mockito.mock(WebhookTestRunRepository::class.java)
    private val serializer = WebhookEventSerializer(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())
    private val signer = WebhookEventSigner(DemoSigningKey(MockEnvironment()))
    private val service = WebhookTestRunService(
        endpoints, WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090"))),
        WebhookEventFactory(Clock.fixed(now, ZoneOffset.UTC)), serializer, signer, delivery, runs, WebhookRetryDelay(),
    )

    @Test
    fun refusesToCreateOrSendAnythingWithoutTheConfiguredSigningKey() {
        Mockito.`when`(endpoints.get(endpointId)).thenReturn(WebhookEndpoint(endpointId, "Demo", "http://localhost:8090/webhooks", now))
        assertThatThrownBy { service.execute(endpointId) }.isInstanceOf(DemoSigningKeyUnavailableException::class.java)
        Mockito.verifyNoInteractions(runs, delivery)
    }

    @Test
    fun revalidatesAStoredEndpointBeforeCreatingARunOrSigning() {
        Mockito.`when`(endpoints.get(endpointId)).thenReturn(WebhookEndpoint(endpointId, "Old", "http://example.com/webhooks", now))
        assertThatThrownBy { service.execute(endpointId) }.isInstanceOf(WebhookDestinationRejectedException::class.java)
        Mockito.verifyNoInteractions(runs, delivery)
    }

    @Test
    fun readsMissingRunsWithoutEverDelivering() {
        val id = UUID.randomUUID()
        assertThatThrownBy { service.get(id) }.isInstanceOf(WebhookTestRunNotFoundException::class.java)
        Mockito.verifyNoInteractions(delivery, endpoints)
    }

    @Test
    fun listsBoundedMetadataWithoutSigningOrContactingAReceiver() {
        val summaries = (1..3).map {
            WebhookTestRunSummary(UUID.randomUUID(), endpointId, UUID.randomUUID(), "HAPPY_PATH",
                WebhookTestRunStatus.IN_PROGRESS, now, null, 1, 1)
        }
        Mockito.`when`(runs.findPage(3, 10)).thenReturn(summaries)
        val page = service.list(2, 10)
        assertThat(page.items).containsExactlyElementsOf(summaries.take(2))
        assertThat(page.limit).isEqualTo(2)
        assertThat(page.offset).isEqualTo(10)
        assertThat(page.hasMore).isTrue()
        Mockito.verify(runs).findPage(3, 10)
        Mockito.verifyNoMoreInteractions(runs)
        Mockito.verifyNoInteractions(delivery, endpoints)
    }

    @Test
    fun distinguishesEmptyAttemptPagesFromUnknownRunsWithoutDelivering() {
        val existing = UUID.randomUUID()
        Mockito.`when`(runs.findAttemptPage(existing, 21, 1000)).thenReturn(emptyList())
        val page = service.listAttempts(existing, 20, 1000)
        assertThat(page.runId).isEqualTo(existing)
        assertThat(page.items).isEmpty()
        assertThat(page.hasMore).isFalse()
        val missing = UUID.randomUUID()
        Mockito.`when`(runs.findAttemptPage(missing, 21, 0)).thenReturn(null)
        assertThatThrownBy { service.listAttempts(missing, 20, 0) }.isInstanceOf(WebhookTestRunNotFoundException::class.java)
        Mockito.verifyNoInteractions(delivery, endpoints)
    }

    @Test
    fun readsOneExtraAttemptToDetermineWhetherAnotherPageExists() {
        val id = UUID.randomUUID()
        val attempts = (1..3).map {
            TestRunAttemptResponse(UUID.randomUUID(), it, WebhookAttemptOutcome.HTTP_RESPONSE, 204, null, 10, now, now)
        }
        Mockito.`when`(runs.findAttemptPage(id, 3, 0)).thenReturn(attempts)
        val page = service.listAttempts(id, 2, 0)
        assertThat(page.items).containsExactlyElementsOf(attempts.take(2))
        assertThat(page.hasMore).isTrue()
        Mockito.verify(runs).findAttemptPage(id, 3, 0)
        Mockito.verifyNoMoreInteractions(runs)
        Mockito.verifyNoInteractions(delivery, endpoints)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -1, 101, Int.MAX_VALUE])
    fun rejectsInvalidHistoryLimitsBeforeAnyQuery(limit: Int) {
        assertThatThrownBy { service.list(limit, 0) }.isInstanceOf(InvalidTestRunPaginationException::class.java)
        assertThatThrownBy { service.listAttempts(UUID.randomUUID(), limit, 0) }.isInstanceOf(InvalidTestRunPaginationException::class.java)
        Mockito.verifyNoInteractions(runs, delivery, endpoints)
    }

    @Test
    fun rejectsNegativeHistoryOffsetsBeforeAnyQuery() {
        assertThatThrownBy { service.list(20, -1) }.isInstanceOf(InvalidTestRunPaginationException::class.java)
        assertThatThrownBy { service.listAttempts(UUID.randomUUID(), 20, -1) }.isInstanceOf(InvalidTestRunPaginationException::class.java)
        Mockito.verifyNoInteractions(runs, delivery, endpoints)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun neverResendsWhenARunWriteFails(afterDelivery: Boolean) {
        val error = DataAccessResourceFailureException("test storage failure")
        var sends = 0
        val repository = Mockito.mock(WebhookTestRunRepository::class.java) { call ->
            if ((call.method.name == "create" && !afterDelivery) || call.method.name == "finish") throw error
            null
        }
        val signedEvents = Mockito.mock(WebhookEventSigner::class.java) { call ->
            val event = call.getArgument<SerializedWebhookEvent>(0)
            signer.sign(event, ByteArray(32), Instant.now())
        }
        val sender = Mockito.mock(WebhookDeliveryService::class.java) { call ->
            sends++
            val event = call.getArgument<com.hookfault.signing.SignedWebhookEvent>(1).event.envelope
            com.hookfault.delivery.WebhookDeliveryAttempt(
                UUID.randomUUID(), endpointId, event.runId, event.id, 1, now, now, 0,
                WebhookAttemptOutcome.HTTP_RESPONSE, 204, null,
            )
        }
        Mockito.`when`(endpoints.get(endpointId)).thenReturn(WebhookEndpoint(endpointId, "Demo", "http://localhost:8090/webhooks", now))
        val subject = WebhookTestRunService(endpoints,
            WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090"))),
            WebhookEventFactory(Clock.fixed(now, ZoneOffset.UTC)), serializer, signedEvents, sender, repository, WebhookRetryDelay())
        assertThatThrownBy { subject.execute(endpointId) }.isSameAs(error)
        assertThat(sends).isEqualTo(if (afterDelivery) 1 else 0)
    }
}
