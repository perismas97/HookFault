package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryAttempt
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.*
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationProperties
import com.hookfault.signing.DemoSigningKey
import com.hookfault.signing.SignedWebhookEvent
import com.hookfault.signing.WebhookEventSigner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class OutOfOrderScenarioTest {
    private val now = Instant.parse("2026-11-01T10:00:00Z")
    private val endpoint = WebhookEndpoint(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks", now)
    private val serializer = WebhookEventSerializer(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())
    private var planned = emptyList<SerializedWebhookEvent>()
    private val sent = mutableListOf<SignedWebhookEvent>()
    private var finished: WebhookTestRunStatus? = null
    private var failSecond = false
    private var firstStatus = 204
    private val repository = Mockito.mock(WebhookTestRunRepository::class.java) { call ->
        when (call.method.name) {
            "create" -> {
                assertThat(call.getArgument<WebhookTestScenario>(3)).isEqualTo(WebhookTestScenario.OUT_OF_ORDER)
                planned = listOf(call.getArgument<SerializedWebhookEvent>(2)) + call.getArgument<List<SerializedWebhookEvent>>(5)
                null
            }
            "finish" -> { finished = call.getArgument(1); null }
            "findById" -> WebhookTestRunResponse(planned[0].envelope.runId, endpoint.id, "OUT_OF_ORDER", checkNotNull(finished),
                now, now, planned[0].envelope, null, 2, emptyList(), 2, 20000, planned.map { it.envelope })
            else -> error("Unexpected repository call")
        }
    }
    private val sender = Mockito.mock(WebhookDeliveryService::class.java) { call ->
        val signed = call.getArgument<SignedWebhookEvent>(1)
        val number = call.getArgument<Int>(2)
        assertThat(planned).hasSize(2)
        assertThat(signed.event).isSameAs(planned[number - 1])
        if (number == 2 && failSecond) throw DataAccessResourceFailureException("Test persistence failure")
        sent.add(signed)
        WebhookDeliveryAttempt(UUID.randomUUID(), endpoint.id, signed.event.envelope.runId, signed.event.envelope.id,
            number, now, now, 0, WebhookAttemptOutcome.HTTP_RESPONSE, if (number == 1) firstStatus else 204, null)
    }
    private val realSigner = WebhookEventSigner(DemoSigningKey(MockEnvironment()))
    private val signer = Mockito.mock(WebhookEventSigner::class.java) { call -> realSigner.sign(call.getArgument(0), ByteArray(32), Instant.now()) }
    private val subject = WebhookTestRunService(Mockito.mock(WebhookEndpointService::class.java) { endpoint },
        WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090"))),
        WebhookEventFactory(Clock.fixed(now, ZoneOffset.UTC)), serializer, signer, sender, repository, WebhookRetryDelay())

    @Test
    fun persistsTwoDistinctImmutableEventsAndDeliversTheNewestBeforeTheOlder() {
        val result = subject.execute(endpoint.id, WebhookTestScenario.OUT_OF_ORDER)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
        assertThat(sent.map { it.event.envelope.payload.version }).containsExactly(2, 1)
        assertThat(sent.map { it.event.envelope.id }.toSet()).hasSize(2)
        assertThat(sent.map { it.event.envelope.payload.userId }.toSet()).hasSize(1)
        assertThat(result.events).containsExactlyElementsOf(planned.map { it.envelope })
        assertThat(outOfOrderTarget(result)).isEqualTo(planned[0].envelope)
        sent.forEachIndexed { index, signed -> assertThat(signed.event.bodyBytes()).isEqualTo(planned[index].bodyBytes()) }
        Mockito.clearInvocations(sender)
        subject.get(result.id)
        Mockito.verifyNoInteractions(sender)
    }

    @Test
    fun aFailedResponseStillKeepsTheTwoFixedDeliveriesWithoutAddingRetries() {
        firstStatus = 500
        assertThat(subject.execute(endpoint.id, WebhookTestScenario.OUT_OF_ORDER).status).isEqualTo(WebhookTestRunStatus.FAILED)
        assertThat(sent).hasSize(2)
    }

    @Test
    fun storageFailurePreservesThePlanWithoutPretendingExecutionCompleted() {
        failSecond = true
        assertThatThrownBy { subject.execute(endpoint.id, WebhookTestScenario.OUT_OF_ORDER) }.isInstanceOf(DataAccessResourceFailureException::class.java)
        assertThat(planned).hasSize(2)
        assertThat(sent).hasSize(1)
        assertThat(finished).isNull()
    }
}
