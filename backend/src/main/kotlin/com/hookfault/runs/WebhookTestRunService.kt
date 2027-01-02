package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.execution.RunDeadlineExceededException
import com.hookfault.execution.RunExecutionBudget
import com.hookfault.execution.RunExecutionLimiter
import com.hookfault.execution.RunExecutionProperties
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.signing.SignedWebhookEvent
import com.hookfault.signing.WebhookEventSigner
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Service
class WebhookTestRunService(
    private val endpoints: WebhookEndpointService,
    private val destinations: WebhookDestinationPolicy,
    private val events: WebhookEventFactory,
    private val serializer: WebhookEventSerializer,
    private val signer: WebhookEventSigner,
    private val delivery: WebhookDeliveryService,
    private val runs: WebhookTestRunRepository,
    private val retryDelay: WebhookRetryDelay,
    private val execution: RunExecutionLimiter = RunExecutionLimiter(RunExecutionProperties()),
) {
    @Transactional(propagation = Propagation.NEVER)
    @Throws(InterruptedException::class)
    fun execute(endpointId: UUID, scenario: WebhookTestScenario = WebhookTestScenario.HAPPY_PATH): WebhookTestRunResponse = execution.execute { budget ->
        budget.check()
        val endpoint = endpoints.get(endpointId)
        budget.check()
        destinations.requireAllowed(endpoint.url)
        val id = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val planned = if (scenario == WebhookTestScenario.OUT_OF_ORDER) {
            val older = serializer.serialize(events.profileUpdated(id, userId, 1, "Previous demo profile"))
            val newer = serializer.serialize(events.profileUpdated(id, userId, 2, "Current demo profile"))
            listOf(newer, older)
        } else listOf(serializer.serialize(events.userCreated(id, userId)))
        val event = planned.first()
        val firstSigned = signer.sign(event, Instant.now())
        budget.check()
        runs.create(id, endpoint.id, event, scenario, budget.timeoutMs, planned.drop(1))
        try {
            val accepted = if (scenario == WebhookTestScenario.TRANSIENT_FAILURE) {
                deliverWithRetries(endpoint.id, event, firstSigned, budget)
            } else {
                deliverPlanned(endpoint.id, planned, firstSigned, scenario, budget)
            }
            budget.check()
            runs.finish(id, if (accepted) WebhookTestRunStatus.HTTP_ACCEPTED else WebhookTestRunStatus.FAILED)
        } catch (_: RunDeadlineExceededException) {
            runs.finish(id, WebhookTestRunStatus.TIMED_OUT)
        } catch (error: InterruptedException) {
            // Record cooperative cancellation with JDBC before restoring the caller's interrupt flag.
            Thread.interrupted()
            try {
                try { runs.finish(id, WebhookTestRunStatus.INTERRUPTED) }
                catch (persistenceError: Exception) { error.addSuppressed(persistenceError) }
            } finally { Thread.currentThread().interrupt() }
            throw error
        }
        get(id)
    }

    private fun deliverPlanned(
        endpointId: UUID, planned: List<SerializedWebhookEvent>, firstSigned: SignedWebhookEvent, scenario: WebhookTestScenario,
        budget: RunExecutionBudget,
    ): Boolean {
        var accepted = true
        for (number in 1..scenario.plannedDeliveries) {
            budget.check()
            val event = if (scenario == WebhookTestScenario.OUT_OF_ORDER) planned[number - 1] else planned.first()
            val signed = if (number == 1) firstSigned else signer.sign(event, Instant.now())
            val outbound = if (scenario == WebhookTestScenario.INVALID_SIGNATURE) corruptSignature(signed) else signed
            val attempt = delivery.deliverWithinBudget(endpointId, outbound, number, budget)
            budget.check()
            if (attempt.outcome != WebhookAttemptOutcome.HTTP_RESPONSE || attempt.httpStatus !in 200..299) accepted = false
        }
        return accepted
    }

    private fun deliverWithRetries(endpointId: UUID, event: SerializedWebhookEvent, firstSigned: SignedWebhookEvent, budget: RunExecutionBudget): Boolean {
        for (number in 1..WebhookRetryPolicy.MAX_ATTEMPTS) {
            budget.check()
            val signed = if (number == 1) firstSigned else signer.sign(event, Instant.now())
            val attempt = delivery.deliverWithinBudget(endpointId, signed, number, budget)
            budget.check()
            if (attempt.outcome == WebhookAttemptOutcome.HTTP_RESPONSE && attempt.httpStatus in 200..299) return true
            if (number == WebhookRetryPolicy.MAX_ATTEMPTS ||
                !WebhookRetryPolicy.isRetryable(attempt.outcome, attempt.httpStatus, attempt.failureReason)) return false
            // Neither the HTTP call nor this bounded wait runs inside a database transaction.
            retryDelay.pause(budget.cap(WebhookRetryPolicy.delayAfter(number)))
        }
        error("Retry limit must be positive")
    }

    private fun corruptSignature(signed: SignedWebhookEvent): SignedWebhookEvent {
        // Keep valid v1/hex formatting so the fault tests HMAC mismatch, not header parsing.
        val last = if (signed.signature.last() == '0') '1' else '0'
        return SignedWebhookEvent(signed.event, signed.timestamp, signed.signature.dropLast(1) + last)
    }

    fun get(id: UUID): WebhookTestRunResponse = runs.findById(id) ?: throw WebhookTestRunNotFoundException()

    @Transactional(readOnly = true)
    fun list(limit: Int, offset: Int): WebhookTestRunListResponse {
        requirePagination(limit, offset)
        val rows = runs.findPage(limit + 1, offset)
        return WebhookTestRunListResponse(rows.take(limit), limit, offset, rows.size > limit)
    }

    @Transactional(readOnly = true)
    fun listAttempts(id: UUID, limit: Int, offset: Int): TestRunAttemptListResponse {
        requirePagination(limit, offset)
        val rows = runs.findAttemptPage(id, limit + 1, offset) ?: throw WebhookTestRunNotFoundException()
        return TestRunAttemptListResponse(id, rows.take(limit), limit, offset, rows.size > limit)
    }

    private fun requirePagination(limit: Int, offset: Int) {
        if (limit !in 1..MAX_HISTORY_LIMIT || offset < 0) throw InvalidTestRunPaginationException()
    }
}
