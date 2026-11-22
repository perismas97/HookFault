package com.hookfault.delivery

import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.DemoUserCreatedPayload
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.events.WebhookEventEnvelope
import com.hookfault.events.WebhookEventType
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationProperties
import com.hookfault.signing.SignedWebhookEvent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID

class WebhookDeliveryServiceTest {
    private val now = Instant.parse("2026-11-22T10:00:00Z")
    private val endpoint = WebhookEndpoint(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks", now)
    private val envelope = WebhookEventEnvelope(
        1, UUID.randomUUID(), WebhookEventType.DEMO_USER_CREATED, now, UUID.randomUUID(),
        DemoUserCreatedPayload(UUID.randomUUID(), "Demo user"),
    )
    private val event = SignedWebhookEvent(SerializedWebhookEvent(envelope, "{}".toByteArray()), now.epochSecond, "v1=test")
    private var pending: WebhookDeliveryAttempt? = null
    private var completed: WebhookDeliveryAttempt? = null
    private var starts = 0
    private var calls = 0
    private var startError: Exception? = null
    private var completionError: Exception? = null
    private var delivery: () -> WebhookDeliveryResult = { WebhookDeliveryResult.Response(204, byteArrayOf()) }

    private val endpoints = Mockito.mock(WebhookEndpointService::class.java) { endpoint }
    private val client = Mockito.mock(WebhookDeliveryClient::class.java) {
        calls++
        delivery()
    }
    private val repository = Mockito.mock(WebhookDeliveryAttemptRepository::class.java) { invocation ->
        when (invocation.method.name) {
            "start" -> {
                starts++
                startError?.let { throw it }
                WebhookDeliveryAttempt(
                    invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2),
                    invocation.getArgument(3), invocation.getArgument(4), now, null, null,
                    WebhookAttemptOutcome.IN_PROGRESS, null, null,
                ).also { pending = it }
            }
            "complete" -> {
                assertThat(Thread.currentThread().isInterrupted).isFalse()
                completionError?.let { throw it }
                val reason = invocation.getArgument<WebhookAttemptFailure?>(3)
                checkNotNull(pending).copy(
                    completedAt = now.plusSeconds(1), durationMs = invocation.getArgument(1),
                    httpStatus = invocation.getArgument(2), failureReason = reason,
                    outcome = if (reason == null) WebhookAttemptOutcome.HTTP_RESPONSE else WebhookAttemptOutcome.FAILED,
                ).also { completed = it }
            }
            else -> error("Unexpected repository call")
        }
    }
    private val service = WebhookDeliveryService(
        endpoints, WebhookDestinationPolicy(WebhookDestinationProperties(listOf("http://localhost:8090"))),
        repository, client,
    )

    @ParameterizedTest
    @EnumSource(WebhookDeliveryFailure::class)
    fun mapsEveryTransportFailureWithoutLosingAnObservedStatus(reason: WebhookDeliveryFailure) {
        delivery = { WebhookDeliveryResult.Failure(reason, 200) }
        val result = service.deliver(endpoint.id, event, 2)
        assertThat(result.outcome).isEqualTo(WebhookAttemptOutcome.FAILED)
        assertThat(result.failureReason?.name).isEqualTo(reason.name)
        assertThat(result.httpStatus).isEqualTo(200)
        assertThat(result.attemptNumber).isEqualTo(2)
        assertThat(result.runId).isEqualTo(envelope.runId)
        assertThat(result.eventId).isEqualTo(envelope.id)
        assertThat(result.durationMs).isNotNegative()
        assertThat(calls).isEqualTo(1)
    }

    @Test
    fun doesNotSendWhenTheInitialDatabaseWriteFails() {
        startError = DataAccessResourceFailureException("test database failure")
        assertThatThrownBy { service.deliver(endpoint.id, event, 1) }.isSameAs(startError)
        assertThat(calls).isZero()
        assertThat(completed).isNull()
    }

    @Test
    fun doesNotReturnFalseSuccessOrResendIfRecordingTheResultFails() {
        completionError = DataAccessResourceFailureException("test database failure")
        assertThatThrownBy { service.deliver(endpoint.id, event, 1) }.isSameAs(completionError)
        assertThat(starts).isEqualTo(1)
        assertThat(calls).isEqualTo(1)
        assertThat(completed).isNull()
        assertThat(pending?.outcome).isEqualTo(WebhookAttemptOutcome.IN_PROGRESS)
    }

    @Test
    fun recordsUnexpectedClientErrorsUsingOnlyAFixedFailureCodeAndRethrows() {
        val error = IllegalStateException("sensitive-test-only-error-message")
        delivery = { throw error }
        assertThatThrownBy { service.deliver(endpoint.id, event, 1) }.isSameAs(error)
        assertThat(completed?.failureReason).isEqualTo(WebhookAttemptFailure.INTERNAL_ERROR)
        assertThat(completed?.httpStatus).isNull()
        assertThat(completed.toString()).doesNotContain(error.message)
    }

    @Test
    fun recordsInterruptionThenRestoresTheFlagAndRethrowsTheOriginalException() {
        val error = InterruptedException("test cancellation")
        delivery = { Thread.currentThread().interrupt(); throw error }
        try {
            assertThatThrownBy { service.deliver(endpoint.id, event, 1) }.isSameAs(error)
            assertThat(completed?.failureReason).isEqualTo(WebhookAttemptFailure.INTERRUPTED)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun preservesInterruptionAndBothErrorsIfFinalPersistenceAlsoFails() {
        val error = InterruptedException("test cancellation")
        completionError = DataAccessResourceFailureException("test database failure")
        delivery = { Thread.currentThread().interrupt(); throw error }
        try {
            assertThatThrownBy { service.deliver(endpoint.id, event, 1) }.isSameAs(error)
            assertThat(error.suppressed).containsExactly(completionError)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
            assertThat(calls).isEqualTo(1)
        } finally {
            Thread.interrupted()
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -1, Int.MIN_VALUE])
    fun rejectsInvalidAttemptNumbersBeforeWritingOrSending(number: Int) {
        assertThatThrownBy { service.deliver(endpoint.id, event, number) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(starts).isZero()
        assertThat(calls).isZero()
        Mockito.verifyNoInteractions(endpoints)
    }
}
