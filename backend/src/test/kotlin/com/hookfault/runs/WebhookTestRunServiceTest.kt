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
