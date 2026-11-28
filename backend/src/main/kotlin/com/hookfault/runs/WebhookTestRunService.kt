package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.delivery.WebhookDeliveryService
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.http.WebhookDestinationPolicy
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
    fun execute(endpointId: UUID): WebhookTestRunResponse {
        val endpoint = endpoints.get(endpointId)
        destinations.requireAllowed(endpoint.url)
        val id = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        val signed = signer.sign(event, Instant.now())
        runs.create(id, endpoint.id, event)
        val attempt = delivery.deliver(endpoint.id, signed, 1)
        val accepted = attempt.outcome == WebhookAttemptOutcome.HTTP_RESPONSE && attempt.httpStatus in 200..299
        runs.finish(id, if (accepted) WebhookTestRunStatus.HTTP_ACCEPTED else WebhookTestRunStatus.FAILED)
        return get(id)
    }

    fun get(id: UUID): WebhookTestRunResponse = runs.findById(id) ?: throw WebhookTestRunNotFoundException()
}
