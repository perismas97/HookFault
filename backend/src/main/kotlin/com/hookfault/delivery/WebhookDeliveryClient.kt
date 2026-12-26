package com.hookfault.delivery

import com.hookfault.http.WEBHOOK_REQUEST_TIMEOUT
import com.hookfault.http.WebhookRequestFactory
import com.hookfault.signing.SignedWebhookEvent
import com.hookfault.execution.RunExecutionBudget
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.net.http.HttpClient
import java.time.Duration

@Component
class WebhookDeliveryClient internal constructor(
    private val client: HttpClient,
    private val requests: WebhookRequestFactory,
    private val timeout: Duration,
) {
    @Autowired
    constructor(client: HttpClient, requests: WebhookRequestFactory) : this(client, requests, WEBHOOK_REQUEST_TIMEOUT)

    init {
        require(!timeout.isNegative && !timeout.isZero) { "Webhook delivery timeout must be positive" }
    }

    @Throws(InterruptedException::class)
    fun deliver(url: String, event: SignedWebhookEvent): WebhookDeliveryResult {
        return exchange(url, event, timeout)
    }

    @Throws(InterruptedException::class)
    fun deliverWithinBudget(url: String, event: SignedWebhookEvent, budget: RunExecutionBudget): WebhookDeliveryResult {
        val request = requests.create(url, event)
        return result(readBoundedResponse(client, request, budget.cap(timeout)))
    }

    private fun exchange(url: String, event: SignedWebhookEvent, timeout: Duration): WebhookDeliveryResult {
        val request = requests.create(url, event)
        return result(readBoundedResponse(client, request, timeout))
    }

    private fun result(result: BoundedHttpResult): WebhookDeliveryResult =
        when (result) {
            is BoundedHttpResult.Response -> WebhookDeliveryResult.Response(result.status, result.bodyBytes())
            is BoundedHttpResult.Failure -> WebhookDeliveryResult.Failure(result.reason, result.status)
        }
}
