package com.hookfault.verification

import com.hookfault.runs.WebhookTestRunStatus
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

enum class EffectVerificationStatus { MATCH, MISMATCH, UNVERIFIED }
enum class ObservedReceiverMode { SAFE, BROKEN }
enum class EffectVerificationReason {
    COUNTS_MATCH, UNEXPECTED_COUNTS, RUN_IN_PROGRESS, NO_DELIVERY_EVIDENCE, UNSUPPORTED_SCENARIO,
    DESTINATION_NOT_ALLOWED, UNSUPPORTED_RECEIVER, HTTP_ERROR, INVALID_RESPONSE, TIMEOUT,
    RESPONSE_TOO_LARGE, NETWORK_ERROR,
    EXECUTION_NOT_COMPLETED,
}

data class ExpectedReceiverEffects(val processedEventCount: Long, val welcomeNotificationCount: Long)
data class ObservedReceiverEffects(
    val runId: UUID,
    val mode: ObservedReceiverMode,
    val processedEventCount: Long,
    val welcomeNotificationCount: Long,
)

@Schema(description = "Live receiver-reported effects, not a persisted reliability report or a security verdict. MATCH concerns counters only, independent of HTTP delivery success.")
data class ReceiverEffectVerification(
    val runId: UUID,
    val endpointId: UUID,
    val eventId: UUID,
    val scenario: String,
    val runStatus: WebhookTestRunStatus,
    val checkedAt: Instant,
    val status: EffectVerificationStatus,
    val reason: EffectVerificationReason,
    val expected: ExpectedReceiverEffects?,
    val observed: ObservedReceiverEffects?,
    val inspectionHttpStatus: Int?,
)

sealed interface ReceiverInspectionResult {
    data class Observed(val effects: ObservedReceiverEffects, val httpStatus: Int) : ReceiverInspectionResult
    data class Unavailable(val reason: EffectVerificationReason, val httpStatus: Int? = null) : ReceiverInspectionResult
}
