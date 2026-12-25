package com.hookfault.delivery

import com.hookfault.http.WEBHOOK_REQUEST_TIMEOUT
import com.hookfault.http.WebhookRequestFactory
import com.hookfault.signing.SignedWebhookEvent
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
        val request = requests.create(url, event)
        return when (val result = readBoundedResponse(client, request, timeout)) {
            is BoundedHttpResult.Response -> WebhookDeliveryResult.Response(result.status, result.bodyBytes())
            is BoundedHttpResult.Failure -> WebhookDeliveryResult.Failure(result.reason, result.status)
        }
    }
}
