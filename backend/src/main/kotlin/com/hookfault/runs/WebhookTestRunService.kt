package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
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
        var accepted = true
        for (number in 1..scenario.plannedDeliveries) {
            val signed = if (number == 1) firstSigned else signer.sign(event, Instant.now())
            val outbound = if (scenario == WebhookTestScenario.INVALID_SIGNATURE) corruptSignature(signed) else signed
            val attempt = delivery.deliver(endpoint.id, outbound, number)
            if (attempt.outcome != WebhookAttemptOutcome.HTTP_RESPONSE || attempt.httpStatus !in 200..299) accepted = false
        }
        runs.finish(id, if (accepted) WebhookTestRunStatus.HTTP_ACCEPTED else WebhookTestRunStatus.FAILED)
        return get(id)
    }

    private fun corruptSignature(signed: SignedWebhookEvent): SignedWebhookEvent {
        // Keep valid v1/hex formatting so the fault tests HMAC mismatch, not header parsing.
        val last = if (signed.signature.last() == '0') '1' else '0'
        return SignedWebhookEvent(signed.event, signed.timestamp, signed.signature.dropLast(1) + last)
    }

    fun get(id: UUID): WebhookTestRunResponse = runs.findById(id) ?: throw WebhookTestRunNotFoundException()
}
