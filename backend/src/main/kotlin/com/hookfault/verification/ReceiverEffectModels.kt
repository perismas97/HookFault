package com.hookfault.verification

import com.fasterxml.jackson.annotation.JsonInclude
import com.hookfault.runs.WebhookTestRunResponse
import com.hookfault.runs.outOfOrderTarget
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
    PROFILE_STATE_MATCH, UNEXPECTED_PROFILE_STATE, INCONSISTENT_RUN_EVIDENCE,
}

data class ReceiverProfileState(val userId: UUID, val version: Int, val displayName: String, val eventId: UUID)

data class ExpectedReceiverEffects(val processedEventCount: Long, val welcomeNotificationCount: Long,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val profiles: List<ReceiverProfileState>? = null)
data class ObservedReceiverEffects(
    val runId: UUID,
    val mode: ObservedReceiverMode,
    val processedEventCount: Long,
    val welcomeNotificationCount: Long,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val profiles: List<ReceiverProfileState>? = null,
)

internal fun expectedReceiverEffects(run: WebhookTestRunResponse): ExpectedReceiverEffects? = when (run.scenario) {
    "INVALID_SIGNATURE" -> ExpectedReceiverEffects(0, 0)
    "HAPPY_PATH", "DUPLICATE_DELIVERY", "TRANSIENT_FAILURE" -> ExpectedReceiverEffects(1, 1)
    "OUT_OF_ORDER" -> outOfOrderTarget(run)?.let {
        ExpectedReceiverEffects(2, 0, listOf(ReceiverProfileState(it.payload.userId, 2, it.payload.displayName, it.id)))
    }
    else -> null
}

internal fun receiverEffectsMatch(expected: ExpectedReceiverEffects, actual: ObservedReceiverEffects): Boolean =
    actual.processedEventCount == expected.processedEventCount && actual.welcomeNotificationCount == expected.welcomeNotificationCount &&
        (expected.profiles == null || expected.profiles == actual.profiles)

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
