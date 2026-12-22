package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryAttempt
import com.hookfault.delivery.WebhookDeliveryFailure
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationProperties
import com.hookfault.signing.DemoSigningKey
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
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class DuplicateDeliveryScenarioTest {
    @TempDir
    lateinit var directory: Path
    private val now = Instant.parse("2026-11-29T10:00:00Z")
    private val endpoint = WebhookEndpoint(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks", now)
    private val sent = mutableListOf<SignedWebhookEvent>()
    private val numbers = mutableListOf<Int>()
    private var failingNumber = 0
    private var transportFailure: WebhookDeliveryFailure? = null
    private var deliveryError: Exception? = null
    private lateinit var stored: SerializedWebhookEvent
    private lateinit var storedScenario: WebhookTestScenario
    private var finished: WebhookTestRunStatus? = null
    private val endpoints = Mockito.mock(WebhookEndpointService::class.java) { endpoint }
    private val repository = Mockito.mock(WebhookTestRunRepository::class.java) { call ->
        when (call.method.name) {
            "create" -> { stored = call.getArgument(2); storedScenario = call.getArgument(3); null }
            "finish" -> { finished = call.getArgument(1); null }
            "findById" -> WebhookTestRunResponse(stored.envelope.runId, endpoint.id, storedScenario.name,
                checkNotNull(finished), now, now, stored.envelope, null, storedScenario.plannedDeliveries)
            else -> error("Unexpected repository call")
        }
    }
    private val sender = Mockito.mock(WebhookDeliveryService::class.java) { call ->
        val event = call.getArgument<SignedWebhookEvent>(1)
        val number = call.getArgument<Int>(2)
        sent.add(event)
        numbers.add(number)
        if (number == failingNumber) deliveryError?.let { throw it }
        val failure = if (number == failingNumber) transportFailure else null
        WebhookDeliveryAttempt(UUID.randomUUID(), endpoint.id, event.event.envelope.runId, event.event.envelope.id,
            number, now, now, 0, if (failure == null) WebhookAttemptOutcome.HTTP_RESPONSE else WebhookAttemptOutcome.FAILED,
            if (failure != null) null else if (number == failingNumber) 500 else 204,
            failure?.let { WebhookAttemptFailure.valueOf(it.name) })
    }
    private lateinit var subject: WebhookTestRunService

    @BeforeEach
    fun configure() {
        val key = Files.write(directory.resolve("test-key"), ByteArray(32) { it.toByte() })
        val signer = WebhookEventSigner(DemoSigningKey(MockEnvironment().withProperty("HOOKFAULT_DEMO_SIGNING_KEY_FILE", key.toString())))
        val serializer = WebhookEventSerializer(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())
        subject = WebhookTestRunService(endpoints,
            WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090"))),
            WebhookEventFactory(Clock.fixed(now, ZoneOffset.UTC)), serializer, signer, sender, repository, WebhookRetryDelay())
    }

    @ParameterizedTest
    @EnumSource(value = WebhookTestScenario::class, names = ["HAPPY_PATH", "DUPLICATE_DELIVERY"])
    fun createsOneEventAndSignsTheSameBytesForEveryPlannedDelivery(scenario: WebhookTestScenario) {
        val result = subject.execute(endpoint.id, scenario)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
        assertThat(numbers).containsExactlyElementsOf(1..scenario.plannedDeliveries)
        assertThat(storedScenario).isEqualTo(scenario)
        sent.forEach {
            assertThat(it.event).isSameAs(stored)
            assertThat(it.event.bodyBytes()).isEqualTo(stored.bodyBytes())
            assertThat(it.event.envelope.runId).isEqualTo(result.id)
            assertThat(it.signature).startsWith("v1=")
        }
        assertThat(sent.map { it.event.envelope.id }.toSet()).hasSize(1)
        assertThat(sent.map { it.event.envelope.payload.userId }.toSet()).hasSize(1)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2, 3])
    fun aNon2xxResponseCannotBeHiddenByAnotherSuccessfulDelivery(number: Int) {
        failingNumber = number
        assertThat(subject.execute(endpoint.id, WebhookTestScenario.DUPLICATE_DELIVERY).status).isEqualTo(WebhookTestRunStatus.FAILED)
        assertThat(numbers).containsExactly(1, 2, 3)
    }

    @ParameterizedTest
    @EnumSource(WebhookDeliveryFailure::class)
    fun continuesTheFixedScenarioAfterATransportFailureWithoutAddingRetries(failure: WebhookDeliveryFailure) {
        failingNumber = 2
        transportFailure = failure
        assertThat(subject.execute(endpoint.id, WebhookTestScenario.DUPLICATE_DELIVERY).status).isEqualTo(WebhookTestRunStatus.FAILED)
        assertThat(numbers).containsExactly(1, 2, 3)
    }

    @Test
    fun aPersistenceFailureStopsExecutionWithoutPretendingTheRunFinished() {
        failingNumber = 2
        deliveryError = DataAccessResourceFailureException("test storage failure")
        assertThatThrownBy { subject.execute(endpoint.id, WebhookTestScenario.DUPLICATE_DELIVERY) }.isSameAs(deliveryError)
        assertThat(numbers).containsExactly(1, 2)
        assertThat(finished).isNull()
    }
}
