package com.hookfault.receiver

import com.hookfault.receiver.events.DemoEventDecoder
import com.hookfault.receiver.events.DemoEventProcessor
import com.hookfault.receiver.events.DEMO_RESPONSE_DELAY_MILLIS
import com.hookfault.receiver.events.ReceiverFault
import com.hookfault.receiver.events.ReceiverFaultProfile
import com.hookfault.receiver.signing.WebhookSignatureVerifier
import com.hookfault.receiver.signing.WebhookVerification
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

internal const val MAX_WEBHOOK_BODY_BYTES = 16 * 1024

@RestController
internal class DemoWebhookController(
    private val verifier: WebhookSignatureVerifier,
    private val decoder: DemoEventDecoder,
    private val processor: DemoEventProcessor,
) {
    @PostMapping("/webhooks", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun receive(request: HttpServletRequest): ResponseEntity<ProblemDetail> =
        receive(request, ReceiverFaultProfile.NONE)

    @PostMapping("/webhooks/temporary-failure", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun temporaryFailure(request: HttpServletRequest): ResponseEntity<ProblemDetail> =
        receive(request, ReceiverFaultProfile.TEMPORARY_FAILURE)

    @PostMapping("/webhooks/slow-response", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun slowResponse(request: HttpServletRequest): ResponseEntity<ProblemDetail> =
        receive(request, ReceiverFaultProfile.SLOW_RESPONSE)

    private fun receive(request: HttpServletRequest, profile: ReceiverFaultProfile): ResponseEntity<ProblemDetail> {
        if (request.contentLengthLong > MAX_WEBHOOK_BODY_BYTES) {
            return tooLarge()
        }

        // Read raw bytes with a cap even when the sender omits Content-Length.
        val body = request.inputStream.readNBytes(MAX_WEBHOOK_BODY_BYTES + 1)
        if (body.size > MAX_WEBHOOK_BODY_BYTES) {
            return tooLarge()
        }

        return when (verifier.verify(
            request.singleHeader("X-HookFault-Timestamp"),
            request.singleHeader("X-HookFault-Signature"),
            body,
        )) {
            WebhookVerification.VERIFIED -> {
                val event = decoder.decode(body)
                    ?: return problem(HttpStatus.BAD_REQUEST, "Invalid or unsupported webhook event.")
                when (processor.process(event, profile)) {
                    ReceiverFault.HTTP_500 ->
                        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Simulated temporary receiver failure.")
                    ReceiverFault.DELAY_RESPONSE -> {
                        // The effect is committed; never hold a transaction or run lock while waiting.
                        try {
                            Thread.sleep(DEMO_RESPONSE_DELAY_MILLIS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return problem(HttpStatus.SERVICE_UNAVAILABLE, "Delayed response interrupted.")
                        }
                    }
                    ReceiverFault.NONE -> Unit
                }
                ResponseEntity.noContent().build()
            }
            WebhookVerification.REJECTED -> problem(HttpStatus.UNAUTHORIZED, "Webhook authentication failed.")
            WebhookVerification.KEY_UNAVAILABLE ->
                problem(HttpStatus.SERVICE_UNAVAILABLE, "Webhook verification is unavailable.")
        }
    }

    private fun HttpServletRequest.singleHeader(name: String): String? =
        getHeaders(name)?.toList()?.singleOrNull()

    private fun tooLarge(): ResponseEntity<ProblemDetail> =
        problem(HttpStatus.valueOf(413), "Webhook body must not exceed $MAX_WEBHOOK_BODY_BYTES bytes.")

    private fun problem(status: HttpStatus, detail: String): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(status)
            .headers { headers ->
                if (status == HttpStatus.UNAUTHORIZED) {
                    headers.set("WWW-Authenticate", "HookFault-HMAC")
                }
            }
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(ProblemDetail.forStatusAndDetail(status, detail))
}
