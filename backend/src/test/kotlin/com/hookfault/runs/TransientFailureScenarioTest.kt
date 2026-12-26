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
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class TransientFailureScenarioTest {
    @TempDir
    lateinit var directory: Path
    private val now = Instant.parse("2026-12-12T10:00:00Z")
    private val endpoint = WebhookEndpoint(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks/temporary-failure", now)
    private val sent = mutableListOf<SignedWebhookEvent>()
    private val attempts = mutableListOf<WebhookDeliveryAttempt>()
    private val waits = mutableListOf<Duration>()
    private var statuses = listOf(204)
    private var failure: WebhookAttemptFailure? = null
    private var throwOnSend = 0
    private var throwOnFinish = false
    private var interruptDuringWait = false
    private var finished: WebhookTestRunStatus? = null
    private lateinit var stored: SerializedWebhookEvent
    private lateinit var subject: WebhookTestRunService
    private val storageError = DataAccessResourceFailureException("test storage failure")
    private val repository = Mockito.mock(WebhookTestRunRepository::class.java) { call ->
        when (call.method.name) {
            "create" -> {
                stored = call.getArgument(2)
                assertThat(call.getArgument<WebhookTestScenario>(3)).isEqualTo(WebhookTestScenario.TRANSIENT_FAILURE)
                null
            }
            "finish" -> {
                if (throwOnFinish) throw storageError
                finished = call.getArgument(1)
                null
            }
            "findById" -> WebhookTestRunResponse(stored.envelope.runId, endpoint.id, "TRANSIENT_FAILURE",
                checkNotNull(finished), now, now, stored.envelope,
                attempts.firstOrNull()?.response(), 1, attempts.map { it.response() }, 3)
            else -> error("Unexpected repository call")
        }
    }
    private val sender = Mockito.mock(WebhookDeliveryService::class.java) { call ->
        val signed = call.getArgument<SignedWebhookEvent>(1)
        val number = call.getArgument<Int>(2)
        sent.add(signed)
        if (number == throwOnSend) throw storageError
        WebhookDeliveryAttempt(UUID.randomUUID(), endpoint.id, signed.event.envelope.runId, signed.event.envelope.id,
            number, now, now, 10,
            if (failure == null) WebhookAttemptOutcome.HTTP_RESPONSE else WebhookAttemptOutcome.FAILED,
            statuses[(number - 1).coerceAtMost(statuses.lastIndex)], failure).also { attempts.add(it) }
    }
    private val delay = Mockito.mock(WebhookRetryDelay::class.java) { call ->
        waits.add(call.getArgument(0))
        if (interruptDuringWait) {
            Thread.currentThread().interrupt()
            throw InterruptedException("test cancellation")
        }
        null
    }

    @BeforeEach
    fun configure() {
        val key = Files.write(directory.resolve("test-key"), ByteArray(32) { it.toByte() })
        val signer = WebhookEventSigner(DemoSigningKey(MockEnvironment().withProperty("HOOKFAULT_DEMO_SIGNING_KEY_FILE", key.toString())))
        val endpoints = Mockito.mock(WebhookEndpointService::class.java) { endpoint }
        subject = WebhookTestRunService(endpoints,
            WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090"))),
            WebhookEventFactory(Clock.fixed(now, ZoneOffset.UTC)),
            WebhookEventSerializer(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()),
            signer, sender, repository, delay)
    }

    @Test
    fun stopsImmediatelyAfterTheFirstAcceptedDelivery() {
        val result = subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(result.retryOutcome).isEqualTo(TransientRetryOutcome.DELIVERED)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
        assertThat(result.plannedDeliveries).isEqualTo(1)
        assertThat(result.maxAttempts).isEqualTo(3)
        assertThat(attempts).hasSize(1)
        assertThat(waits).isEmpty()
    }

    @Test
    fun recoversWithBoundedBackoffAndPreservesTheExactEventForAllAttempts() {
        statuses = listOf(500, 503, 204)
        val result = subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(result.retryOutcome).isEqualTo(TransientRetryOutcome.DELIVERED)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
        assertThat(attempts.map { it.attemptNumber }).containsExactly(1, 2, 3)
        assertThat(waits).containsExactly(Duration.ofMillis(500), Duration.ofSeconds(1))
        assertThat(sent).hasSize(3)
        sent.forEach {
            assertThat(it.event).isSameAs(stored)
            assertThat(it.event.bodyBytes()).isEqualTo(stored.bodyBytes())
            assertThat(it.event.envelope.runId).isEqualTo(result.id)
            assertThat(it.timestamp).isBetween(Instant.now().epochSecond - 30, Instant.now().epochSecond + 30)
            assertThat(it.signature).matches("v1=[0-9a-f]{64}")
        }
        assertThat(sent.map { it.event.envelope.id }.toSet()).hasSize(1)
    }

    @ParameterizedTest
    @ValueSource(ints = [408, 429, 500, 502, 503, 504])
    fun retriesOnlyTheDocumentedHttpFailures(status: Int) {
        statuses = listOf(status, 204)
        assertThat(subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE).retryOutcome)
            .isEqualTo(TransientRetryOutcome.DELIVERED)
        assertThat(attempts).hasSize(2)
        assertThat(waits).containsExactly(Duration.ofMillis(500))
    }

    @ParameterizedTest
    @ValueSource(ints = [301, 302, 307, 308, 400, 401, 403, 404, 409, 413, 422, 501, 505])
    fun neverRetriesPermanentRejectionsRedirectsOrUnsupportedStatuses(status: Int) {
        statuses = listOf(status)
        val result = subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.FAILED)
        assertThat(result.retryOutcome).isEqualTo(TransientRetryOutcome.NON_RETRYABLE)
        assertThat(attempts).hasSize(1)
        assertThat(waits).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(WebhookAttemptFailure::class)
    fun transportDecisionsUseTheFailureReasonNotAnyObservedHttpHeaders(reason: WebhookAttemptFailure) {
        failure = reason
        statuses = listOf(500)
        val retryable = reason in setOf(WebhookAttemptFailure.TIMEOUT, WebhookAttemptFailure.NETWORK_ERROR)
        val result = subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.FAILED)
        assertThat(result.retryOutcome).isEqualTo(if (retryable) TransientRetryOutcome.EXHAUSTED else TransientRetryOutcome.NON_RETRYABLE)
        assertThat(attempts).hasSize(if (retryable) 3 else 1)
        assertThat(waits).hasSize(if (retryable) 2 else 0)
    }

    @Test
    fun neverSendsOrWaitsBeyondTheThirdAttempt() {
        statuses = listOf(503)
        val result = subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(result.retryOutcome).isEqualTo(TransientRetryOutcome.EXHAUSTED)
        assertThat(attempts).hasSize(3)
        assertThat(waits).containsExactly(Duration.ofMillis(500), Duration.ofSeconds(1))
    }

    @ParameterizedTest
    @ValueSource(ints = [2, 3])
    fun stopsOnAPermanentRejectionEvenAfterTransientFailures(number: Int) {
        statuses = List(number - 1) { 500 } + 401
        val result = subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(result.retryOutcome).isEqualTo(TransientRetryOutcome.NON_RETRYABLE)
        assertThat(attempts).hasSize(number)
        assertThat(waits).hasSize(number - 1)
    }

    @Test
    fun storageFailureDuringARetryStopsWithoutAnotherSendOrFalseCompletion() {
        statuses = listOf(500)
        throwOnSend = 2
        assertThatThrownBy { subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE) }.isSameAs(storageError)
        assertThat(sent).hasSize(2)
        assertThat(attempts).hasSize(1)
        assertThat(waits).containsExactly(Duration.ofMillis(500))
        assertThat(finished).isNull()
    }

    @Test
    fun aCompletionWriteFailureDoesNotResendASuccessfulDelivery() {
        throwOnFinish = true
        assertThatThrownBy { subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE) }.isSameAs(storageError)
        assertThat(sent).hasSize(1)
        assertThat(waits).isEmpty()
    }

    @Test
    fun cancellationDuringBackoffStopsWithoutStartingAnotherAttempt() {
        statuses = listOf(500)
        interruptDuringWait = true
        try {
            assertThatThrownBy { subject.execute(endpoint.id, WebhookTestScenario.TRANSIENT_FAILURE) }
                .isInstanceOf(InterruptedException::class.java)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
            assertThat(sent).hasSize(1)
            assertThat(finished).isEqualTo(WebhookTestRunStatus.INTERRUPTED)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun realBackoffPreservesAnInterruptAndDoesNotWaitWhenAlreadyCancelled() {
        try {
            Thread.currentThread().interrupt()
            assertThatThrownBy { WebhookRetryDelay().pause(Duration.ofSeconds(1)) }.isInstanceOf(InterruptedException::class.java)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    private fun WebhookDeliveryAttempt.response() = TestRunAttemptResponse(
        id, attemptNumber, outcome, httpStatus, failureReason, durationMs, startedAt, completedAt,
    )
}
