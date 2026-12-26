package com.hookfault.delivery

import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.http.MAX_JSON_REQUEST_BYTES
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.signing.SignedWebhookEvent
import com.hookfault.execution.RunDeadlineExceededException
import com.hookfault.execution.RunExecutionBudget
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import java.util.concurrent.TimeUnit.NANOSECONDS

@Service
class WebhookDeliveryService(
    private val endpoints: WebhookEndpointService,
    private val destinations: WebhookDestinationPolicy,
    private val attempts: WebhookDeliveryAttemptRepository,
    private val client: WebhookDeliveryClient,
) {
    @Transactional(propagation = Propagation.NEVER)
    @Throws(InterruptedException::class)
    fun deliver(endpointId: UUID, event: SignedWebhookEvent, attemptNumber: Int): WebhookDeliveryAttempt {
        return deliverInternal(endpointId, event, attemptNumber, null)
    }

    @Transactional(propagation = Propagation.NEVER)
    @Throws(InterruptedException::class)
    fun deliverWithinBudget(endpointId: UUID, event: SignedWebhookEvent, attemptNumber: Int, budget: RunExecutionBudget): WebhookDeliveryAttempt {
        budget.check()
        return deliverInternal(endpointId, event, attemptNumber, budget)
    }

    private fun deliverInternal(endpointId: UUID, event: SignedWebhookEvent, attemptNumber: Int, budget: RunExecutionBudget?): WebhookDeliveryAttempt {
        require(attemptNumber > 0) { "Attempt number must be positive" }
        require(event.event.size <= MAX_JSON_REQUEST_BYTES) { "Webhook payload must not exceed $MAX_JSON_REQUEST_BYTES bytes" }
        val endpoint = endpoints.get(endpointId)
        destinations.requireAllowed(endpoint.url)
        budget?.check()

        // With no surrounding transaction, this insert commits before any HTTP side effect.
        val envelope = event.event.envelope
        val attempt = attempts.start(UUID.randomUUID(), endpoint.id, envelope.runId, envelope.id, attemptNumber)
        val started = System.nanoTime()
        val result = try {
            if (budget == null) client.deliver(endpoint.url, event) else client.deliverWithinBudget(endpoint.url, event, budget)
        } catch (error: RunDeadlineExceededException) {
            attempts.complete(attempt.id, elapsedMillis(started), null, WebhookAttemptFailure.TIMEOUT)
            throw error
        } catch (error: InterruptedException) {
            recordFailureAndRethrow(attempt.id, started, WebhookAttemptFailure.INTERRUPTED, error)
        } catch (error: Exception) {
            recordFailureAndRethrow(attempt.id, started, WebhookAttemptFailure.INTERNAL_ERROR, error)
        }
        val durationMs = elapsedMillis(started)
        return when (result) {
            is WebhookDeliveryResult.Response -> attempts.complete(attempt.id, durationMs, result.statusCode, null)
            is WebhookDeliveryResult.Failure -> attempts.complete(
                attempt.id, durationMs, result.statusCode,
                when (result.reason) {
                    WebhookDeliveryFailure.TIMEOUT -> WebhookAttemptFailure.TIMEOUT
                    WebhookDeliveryFailure.RESPONSE_TOO_LARGE -> WebhookAttemptFailure.RESPONSE_TOO_LARGE
                    WebhookDeliveryFailure.NETWORK_ERROR -> WebhookAttemptFailure.NETWORK_ERROR
                },
            )
        }
    }

    private fun elapsedMillis(started: Long): Long = NANOSECONDS.toMillis(System.nanoTime() - started)

    private fun recordFailureAndRethrow(
        id: UUID, started: Long, reason: WebhookAttemptFailure, error: Exception,
    ): Nothing {
        val durationMs = elapsedMillis(started)
        // JDBC must be allowed to finish the record before restoring cooperative cancellation.
        val interrupted = Thread.interrupted()
        try {
            try {
                attempts.complete(id, durationMs, null, reason)
            } catch (persistenceError: Exception) {
                error.addSuppressed(persistenceError)
            }
        } finally {
            if (interrupted || error is InterruptedException) Thread.currentThread().interrupt()
        }
        throw error
    }
}
