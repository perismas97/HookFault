package com.hookfault.verification

import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.runs.WebhookTestRunNotFoundException
import com.hookfault.runs.WebhookTestRunRepository
import com.hookfault.runs.WebhookTestRunResponse
import com.hookfault.runs.WebhookTestRunStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Service
class ReceiverEffectVerificationService(
    private val runs: WebhookTestRunRepository,
    private val endpoints: WebhookEndpointService,
    private val receiver: ReceiverInspectionClient,
) {
    @Transactional(propagation = Propagation.NEVER)
    @Throws(InterruptedException::class)
    fun verify(id: UUID): ReceiverEffectVerification {
        val run = runs.findById(id) ?: throw WebhookTestRunNotFoundException()
        return verify(run)
    }

    @Transactional(propagation = Propagation.NEVER)
    @Throws(InterruptedException::class)
    fun verify(run: WebhookTestRunResponse): ReceiverEffectVerification {
        val expected = expectedReceiverEffects(run)
        fun result(reason: EffectVerificationReason, observed: ObservedReceiverEffects? = null, httpStatus: Int? = null) =
            ReceiverEffectVerification(run.id, run.endpointId, run.event.id, run.scenario, run.status, Instant.now(),
                when (reason) {
                    EffectVerificationReason.COUNTS_MATCH, EffectVerificationReason.PROFILE_STATE_MATCH -> EffectVerificationStatus.MATCH
                    EffectVerificationReason.UNEXPECTED_COUNTS, EffectVerificationReason.UNEXPECTED_PROFILE_STATE -> EffectVerificationStatus.MISMATCH
                    else -> EffectVerificationStatus.UNVERIFIED
                }, reason, expected, observed, httpStatus)
        if (expected == null) return result(if (run.scenario == "OUT_OF_ORDER") EffectVerificationReason.INCONSISTENT_RUN_EVIDENCE else EffectVerificationReason.UNSUPPORTED_SCENARIO)
        if (run.status in setOf(WebhookTestRunStatus.TIMED_OUT, WebhookTestRunStatus.INTERRUPTED)) {
            return result(EffectVerificationReason.EXECUTION_NOT_COMPLETED)
        }
        if (run.status == WebhookTestRunStatus.IN_PROGRESS || run.attempts.any { it.outcome == WebhookAttemptOutcome.IN_PROGRESS }) {
            return result(EffectVerificationReason.RUN_IN_PROGRESS)
        }
        if (run.attempts.isEmpty()) return result(EffectVerificationReason.NO_DELIVERY_EVIDENCE)
        return when (val inspection = receiver.inspect(endpoints.get(run.endpointId).url, run.id)) {
            is ReceiverInspectionResult.Unavailable -> result(inspection.reason, httpStatus = inspection.httpStatus)
            is ReceiverInspectionResult.Observed -> {
                val actual = inspection.effects
                if (expected.profiles != null && actual.profiles == null) return result(EffectVerificationReason.UNSUPPORTED_RECEIVER, httpStatus = inspection.httpStatus)
                val reason = when {
                    actual.processedEventCount != expected.processedEventCount || actual.welcomeNotificationCount != expected.welcomeNotificationCount -> EffectVerificationReason.UNEXPECTED_COUNTS
                    !receiverEffectsMatch(expected, actual) -> EffectVerificationReason.UNEXPECTED_PROFILE_STATE
                    expected.profiles != null -> EffectVerificationReason.PROFILE_STATE_MATCH
                    else -> EffectVerificationReason.COUNTS_MATCH
                }
                result(reason,
                    actual, inspection.httpStatus)
            }
        }
    }
}
