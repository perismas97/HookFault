package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.events.SerializedWebhookEvent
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
) {
    @Transactional(propagation = Propagation.NEVER)
    @Throws(InterruptedException::class)
    fun execute(endpointId: UUID, scenario: WebhookTestScenario = WebhookTestScenario.HAPPY_PATH): WebhookTestRunResponse {
        val endpoint = endpoints.get(endpointId)
        destinations.requireAllowed(endpoint.url)
        val id = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        val firstSigned = signer.sign(event, Instant.now())
        runs.create(id, endpoint.id, event, scenario)
        val accepted = if (scenario == WebhookTestScenario.TRANSIENT_FAILURE) {
            deliverWithRetries(endpoint.id, event, firstSigned)
        } else {
            deliverPlanned(endpoint.id, event, firstSigned, scenario)
        }
        runs.finish(id, if (accepted) WebhookTestRunStatus.HTTP_ACCEPTED else WebhookTestRunStatus.FAILED)
        return get(id)
    }

    private fun deliverPlanned(
        endpointId: UUID, event: SerializedWebhookEvent, firstSigned: SignedWebhookEvent, scenario: WebhookTestScenario,
    ): Boolean {
        var accepted = true
        for (number in 1..scenario.plannedDeliveries) {
            val signed = if (number == 1) firstSigned else signer.sign(event, Instant.now())
            val outbound = if (scenario == WebhookTestScenario.INVALID_SIGNATURE) corruptSignature(signed) else signed
            val attempt = delivery.deliver(endpointId, outbound, number)
            if (attempt.outcome != WebhookAttemptOutcome.HTTP_RESPONSE || attempt.httpStatus !in 200..299) accepted = false
        }
        return accepted
    }

    private fun deliverWithRetries(endpointId: UUID, event: SerializedWebhookEvent, firstSigned: SignedWebhookEvent): Boolean {
        for (number in 1..WebhookRetryPolicy.MAX_ATTEMPTS) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Test run interrupted")
            val signed = if (number == 1) firstSigned else signer.sign(event, Instant.now())
            val attempt = delivery.deliver(endpointId, signed, number)
            if (attempt.outcome == WebhookAttemptOutcome.HTTP_RESPONSE && attempt.httpStatus in 200..299) return true
            if (number == WebhookRetryPolicy.MAX_ATTEMPTS ||
                !WebhookRetryPolicy.isRetryable(attempt.outcome, attempt.httpStatus, attempt.failureReason)) return false
            // Neither the HTTP call nor this bounded wait runs inside a database transaction.
            retryDelay.pause(WebhookRetryPolicy.delayAfter(number))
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
