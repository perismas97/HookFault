package com.hookfault.verification

import com.hookfault.delivery.BoundedHttpResult
import com.hookfault.delivery.readBoundedResponse
import com.hookfault.http.WEBHOOK_REQUEST_TIMEOUT
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationRejectedException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration
import java.util.UUID

internal const val RECEIVER_PROTOCOL_HEADER = "X-HookFault-Receiver"
internal const val RECEIVER_PROTOCOL_VERSION = "demo-v1"
internal const val RECEIVER_PROFILE_PROTOCOL_VERSION = "demo-v2"

@Component
class ReceiverInspectionClient internal constructor(
    private val client: HttpClient,
    private val destinations: WebhookDestinationPolicy,
    private val decoder: ReceiverSnapshotDecoder,
    private val timeout: Duration,
) {
    @Autowired
    constructor(client: HttpClient, destinations: WebhookDestinationPolicy, decoder: ReceiverSnapshotDecoder) :
        this(client, destinations, decoder, WEBHOOK_REQUEST_TIMEOUT)

    init { require(!timeout.isNegative && !timeout.isZero) { "Receiver inspection timeout must be positive" } }

    @Throws(InterruptedException::class)
    fun inspect(destination: String, runId: UUID): ReceiverInspectionResult {
        val uri = try {
            inspectionUri(destinations.requireAllowed(destination), runId).also { destinations.requireAllowed(it.toString()) }
        } catch (_: WebhookDestinationRejectedException) {
            return ReceiverInspectionResult.Unavailable(EffectVerificationReason.DESTINATION_NOT_ALLOWED)
        }
        val request = HttpRequest.newBuilder(uri).timeout(timeout)
            .header("Accept", "application/json").header("Cache-Control", "no-cache").GET().build()
        return when (val result = readBoundedResponse(client, request, timeout)) {
            is BoundedHttpResult.Failure -> ReceiverInspectionResult.Unavailable(
                EffectVerificationReason.valueOf(result.reason.name), result.status,
            )
            is BoundedHttpResult.Response -> {
                when {
                    result.status in setOf(404, 405, 501) -> ReceiverInspectionResult.Unavailable(EffectVerificationReason.UNSUPPORTED_RECEIVER, result.status)
                    result.status != 200 -> ReceiverInspectionResult.Unavailable(EffectVerificationReason.HTTP_ERROR, result.status)
                    result.headers.allValues(RECEIVER_PROTOCOL_HEADER).singleOrNull() !in setOf(RECEIVER_PROTOCOL_VERSION, RECEIVER_PROFILE_PROTOCOL_VERSION) ->
                        ReceiverInspectionResult.Unavailable(EffectVerificationReason.UNSUPPORTED_RECEIVER, result.status)
                    !isJson(result.headers.firstValue("Content-Type").orElse("")) ->
                        ReceiverInspectionResult.Unavailable(EffectVerificationReason.INVALID_RESPONSE, result.status)
                    else -> decoder.decode(result.bodyBytes(), runId,
                        result.headers.allValues(RECEIVER_PROTOCOL_HEADER).single() == RECEIVER_PROFILE_PROTOCOL_VERSION)?.let { ReceiverInspectionResult.Observed(it, result.status) }
                        ?: ReceiverInspectionResult.Unavailable(EffectVerificationReason.INVALID_RESPONSE, result.status)
                }
            }
        }
    }

    private fun isJson(value: String): Boolean = try {
        MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(value))
    } catch (_: IllegalArgumentException) { false }
}

internal fun inspectionUri(destination: URI, runId: UUID): URI =
    URI(destination.scheme, null, destination.host, destination.port, "/demo/runs/$runId", null, null)
