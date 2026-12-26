package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryAttempt
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.execution.*
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationProperties
import com.hookfault.signing.DemoSigningKey
import com.hookfault.signing.SignedWebhookEvent
import com.hookfault.signing.WebhookEventSigner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.mockito.Mockito
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.time.Duration
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class BoundedTestRunServiceTest {
    private val clock = AtomicLong()
    private val now = Instant.parse("2026-11-01T10:00:00Z")
    private val endpoint = WebhookEndpoint(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks", now)
    private val limiter = RunExecutionLimiter(RunExecutionProperties(1, Duration.ofMillis(300)), clock::get)
    private var sendCostMs = 0L
    private var endpointCostMs = 0L
    private var createCostMs = 0L
    private var throwOnSend = false
    private var throwOnFinish = false
    private var interruptOnSend = false
    private var statusCode = 204
    private var finished: WebhookTestRunStatus? = null
    private var savedLimit: Long? = null
    private lateinit var stored: SerializedWebhookEvent
    private var scenario = WebhookTestScenario.HAPPY_PATH
    private val recorded = mutableListOf<TestRunAttemptResponse>()
    private val waits = mutableListOf<Duration>()
    private val storageError = DataAccessResourceFailureException("Private storage marker")
    private val endpoints = Mockito.mock(WebhookEndpointService::class.java) {
        clock.addAndGet(Duration.ofMillis(endpointCostMs).toNanos()); endpoint
    }
    private val repository = Mockito.mock(WebhookTestRunRepository::class.java) { call ->
        when (call.method.name) {
            "create" -> {
                stored = call.getArgument(2); scenario = call.getArgument(3); savedLimit = call.getArgument(4)
                clock.addAndGet(Duration.ofMillis(createCostMs).toNanos()); null
            }
            "finish" -> {
                assertThat(Thread.currentThread().isInterrupted).isFalse()
                if (throwOnFinish) throw storageError
                finished = call.getArgument(1); null
            }
            "findById" -> WebhookTestRunResponse(stored.envelope.runId, endpoint.id, scenario.name, checkNotNull(finished),
                now, now, stored.envelope, recorded.firstOrNull(), scenario.plannedDeliveries, recorded.toList(), scenario.maxAttempts, savedLimit)
            else -> error("Unexpected repository call")
        }
    }
    private val sender = Mockito.mock(WebhookDeliveryService::class.java) { call ->
        if (throwOnSend) throw storageError
        if (interruptOnSend) { Thread.currentThread().interrupt(); throw InterruptedException("Test cancellation") }
        val signed = call.getArgument<SignedWebhookEvent>(1)
        val number = call.getArgument<Int>(2)
        val budget = call.getArgument<RunExecutionBudget>(3)
        budget.check()
        clock.addAndGet(Duration.ofMillis(sendCostMs).toNanos())
        val attempt = WebhookDeliveryAttempt(UUID.randomUUID(), endpoint.id, signed.event.envelope.runId, signed.event.envelope.id,
            number, now, now, sendCostMs, WebhookAttemptOutcome.HTTP_RESPONSE, statusCode, null)
        recorded.add(TestRunAttemptResponse(attempt.id, number, attempt.outcome, statusCode, null, sendCostMs, now, now))
        attempt
    }
    private val delay = Mockito.mock(WebhookRetryDelay::class.java) { call ->
        val duration = call.getArgument<Duration>(0)
        waits.add(duration); clock.addAndGet(duration.toNanos()); null
    }
    private val realSigner = WebhookEventSigner(DemoSigningKey(MockEnvironment()))
    private val signer = Mockito.mock(WebhookEventSigner::class.java) { call ->
        realSigner.sign(call.getArgument(0), ByteArray(32), Instant.now())
    }
    private val subject = WebhookTestRunService(endpoints,
        WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090"))), WebhookEventFactory(Clock.systemUTC()),
        WebhookEventSerializer(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()),
        signer, sender, repository, delay, limiter)

    @Test
    fun aDeadlineBeforeCreationDoesNotStoreOrSendAnything() {
        endpointCostMs = 300
        assertThatThrownBy { subject.execute(endpoint.id) }.isInstanceOf(RunDeadlineExceededException::class.java)
        Mockito.verifyNoInteractions(repository, signer, sender)
        endpointCostMs = 0
        assertThat(subject.execute(endpoint.id).status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
    }

    @Test
    fun aSlowCreationStillGetsATerminalStateWithoutStartingAnAttempt() {
        createCostMs = 300
        val result = subject.execute(endpoint.id)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.TIMED_OUT)
        assertThat(result.executionTimeoutMs).isEqualTo(300)
        assertThat(result.attempts).isEmpty()
        Mockito.verifyNoInteractions(sender)
    }

    @Test
    fun aLateAcceptedAttemptIsPreservedButDoesNotCompleteTheDuplicateScenario() {
        sendCostMs = 300
        val result = subject.execute(endpoint.id, WebhookTestScenario.DUPLICATE_DELIVERY)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.TIMED_OUT)
        assertThat(result.attempts).hasSize(1)
        assertThat(result.attempts.single().httpStatus).isEqualTo(204)
        assertThat(result.executionTimeoutMs).isEqualTo(300)
    }

    @Test
    fun retryBackoffCannotExtendTheSharedBudgetOrStartAnotherSend() {
        statusCode = 500
        sendCostMs = 50
        val result = subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(waits).containsExactly(Duration.ofMillis(250))
        assertThat(result.attempts).hasSize(1)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.TIMED_OUT)
        assertThat(result.retryOutcome).isEqualTo(TransientRetryOutcome.TIMED_OUT)
    }

    @Test
    fun interruptionIsRecordedWithAClearFlagThenRestoredAndCapacityIsReleased() {
        interruptOnSend = true
        try {
            assertThatThrownBy { subject.execute(endpoint.id) }.isInstanceOf(InterruptedException::class.java)
            assertThat(finished).isEqualTo(WebhookTestRunStatus.INTERRUPTED)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally { Thread.interrupted() }
        interruptOnSend = false
        assertThat(subject.execute(endpoint.id).status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
    }

    @Test
    fun persistenceErrorsDoNotCauseAResendAndReleaseAdmissionCapacity() {
        throwOnSend = true
        assertThatThrownBy { subject.execute(endpoint.id) }.isSameAs(storageError)
        assertThat(finished).isNull()
        throwOnSend = false
        assertThat(subject.execute(endpoint.id).status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
        assertThat(recorded).hasSize(1)
    }

    @Test
    fun failedCancellationPersistenceDoesNotMaskTheOriginalInterrupt() {
        throwOnFinish = true
        interruptOnSend = true
        try {
            assertThatThrownBy { subject.execute(endpoint.id) }.isInstanceOf(InterruptedException::class.java).hasSuppressedException(storageError)
            assertThat(finished).isNull()
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally { Thread.interrupted() }
    }
}
