package com.hookfault.reports

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.runs.TestRunAttemptResponse
import com.hookfault.runs.WebhookTestRunResponse
import com.hookfault.runs.WebhookTestRunStatus
import com.hookfault.runs.outOfOrderTarget
import com.hookfault.verification.EffectVerificationStatus
import com.hookfault.verification.ReceiverEffectVerification
import com.hookfault.verification.expectedReceiverEffects
import com.hookfault.verification.receiverEffectsMatch
import org.springframework.stereotype.Component

@Component
class ReliabilityReportPolicy {
    fun evaluate(run: WebhookTestRunResponse, effects: ReceiverEffectVerification): ReliabilityReportContent =
        ReliabilityReportContent(listOf(delivery(run), effects(run, effects)), ReportDeliveryEvidence.from(run), effects)

    private fun delivery(run: WebhookTestRunResponse): ReliabilityCheck {
        val attempts = run.attempts
        fun check(verdict: ReportVerdict, reason: ReportReason, detail: String) = ReliabilityCheck(
            ReportCheckCode.DELIVERY_EXPECTATION, verdict, reason, detail, attempts.map { it.id }, null)
        fun unknown(reason: ReportReason, detail: String) = check(ReportVerdict.UNVERIFIED, reason, detail)
        if (run.status in setOf(WebhookTestRunStatus.TIMED_OUT, WebhookTestRunStatus.INTERRUPTED)) {
            return unknown(ReportReason.EXECUTION_NOT_COMPLETED, "Execution stopped at its time limit or was interrupted; the recorded attempts are partial evidence, not a completed scenario.")
        }
        val count = when (run.scenario) {
            "HAPPY_PATH", "INVALID_SIGNATURE", "TRANSIENT_FAILURE" -> 1
            "DUPLICATE_DELIVERY" -> 3
            "OUT_OF_ORDER" -> 2
            else -> return unknown(ReportReason.UNSUPPORTED_SCENARIO, "This rule version does not define the scenario.")
        }
        val maximum = if (run.scenario == "TRANSIENT_FAILURE") 3 else count
        if (run.scenario == "OUT_OF_ORDER" && (outOfOrderTarget(run) == null || attempts.any {
                it.attemptNumber !in 1..2 || it.eventId != run.events?.getOrNull(it.attemptNumber - 1)?.id
            })) {
            return unknown(ReportReason.INCONSISTENT_RUN_EVIDENCE, "The captured versioned event sequence or attempt-to-event identities do not match the scenario.")
        }
        if (run.plannedDeliveries != count || run.maxAttempts != maximum || attempts.size > maximum ||
            attempts.map { it.id }.toSet().size != attempts.size || attempts.map { it.attemptNumber } != (1..attempts.size).toList()) {
            return unknown(ReportReason.INCONSISTENT_RUN_EVIDENCE, "Stored delivery identity, numbering, or limits are inconsistent.")
        }
        if (run.status == WebhookTestRunStatus.IN_PROGRESS || run.completedAt == null || attempts.isEmpty() ||
            attempts.any { it.outcome == WebhookAttemptOutcome.IN_PROGRESS || it.completedAt == null || it.durationMs == null }) {
            return unknown(ReportReason.INCOMPLETE_DELIVERY_EVIDENCE, "Delivery execution has not recorded complete terminal evidence.")
        }
        if (run.scenario != "TRANSIENT_FAILURE" && attempts.size != count) {
            return unknown(ReportReason.INCOMPLETE_DELIVERY_EVIDENCE, "Not all planned deliveries are recorded.")
        }
        if (attempts.any { it.durationMs!! < 0 || when (it.outcome) {
                WebhookAttemptOutcome.HTTP_RESPONSE -> it.httpStatus !in 100..999 || it.failureReason != null
                WebhookAttemptOutcome.FAILED -> it.failureReason == null
                WebhookAttemptOutcome.IN_PROGRESS -> true
            } }) {
            return unknown(ReportReason.INCONSISTENT_RUN_EVIDENCE, "Terminal delivery fields contradict their recorded outcome.")
        }
        if (run.scenario == "TRANSIENT_FAILURE" && attempts.dropLast(1).any { !retryableV1(it) }) {
            return unknown(ReportReason.INCONSISTENT_RUN_EVIDENCE, "A retry followed an outcome that this rule version does not retry.")
        }
        val accepted = if (run.scenario == "TRANSIENT_FAILURE") accepted(attempts.last()) else attempts.all { accepted(it) }
        if ((run.status == WebhookTestRunStatus.HTTP_ACCEPTED) != accepted) {
            return unknown(ReportReason.INCONSISTENT_RUN_EVIDENCE, "The stored run status contradicts its delivery evidence.")
        }
        if (run.scenario == "INVALID_SIGNATURE") {
            val first = attempts.single()
            return when {
                first.outcome != WebhookAttemptOutcome.HTTP_RESPONSE -> unknown(ReportReason.DELIVERY_NOT_CONFIRMED, "Transport failure does not establish signature rejection.")
                first.httpStatus == 401 -> check(ReportVerdict.PASS, ReportReason.SIGNATURE_REJECTED_WITH_401, "The recorded complete response was the expected HTTP 401.")
                accepted(first) -> check(ReportVerdict.FAIL, ReportReason.UNEXPECTED_SIGNATURE_ACCEPTANCE, "A complete successful HTTP response was recorded instead of the expected rejection.")
                else -> unknown(ReportReason.DELIVERY_NOT_CONFIRMED, "This HTTP response does not establish the expected HTTP 401 rejection.")
            }
        }
        if (run.scenario == "TRANSIENT_FAILURE") {
            val last = attempts.last()
            return when {
                accepted -> check(ReportVerdict.PASS, ReportReason.RETRY_DELIVERY_CONFIRMED, "A bounded delivery sequence ended with a complete successful HTTP response.")
                retryableV1(last) && attempts.size < maximum -> unknown(ReportReason.INCOMPLETE_DELIVERY_EVIDENCE, "The recorded sequence stopped before its retry policy reached a terminal outcome.")
                last.outcome == WebhookAttemptOutcome.HTTP_RESPONSE -> check(ReportVerdict.FAIL, ReportReason.UNEXPECTED_HTTP_RESPONSE, "The sequence ended with a complete non-successful HTTP response.")
                else -> unknown(ReportReason.DELIVERY_NOT_CONFIRMED, "No final accepted HTTP delivery was confirmed.")
            }
        }
        return when {
            attempts.any { it.outcome == WebhookAttemptOutcome.HTTP_RESPONSE && !accepted(it) } ->
                check(ReportVerdict.FAIL, ReportReason.UNEXPECTED_HTTP_RESPONSE, "At least one planned delivery returned a complete non-successful HTTP response.")
            attempts.any { it.outcome != WebhookAttemptOutcome.HTTP_RESPONSE } ->
                unknown(ReportReason.DELIVERY_NOT_CONFIRMED, "Transport evidence does not confirm every planned delivery.")
            else -> check(ReportVerdict.PASS, ReportReason.EXPECTED_HTTP_RESPONSES, "Every planned delivery returned a complete successful HTTP response.")
        }
    }

    private fun effects(run: WebhookTestRunResponse, effects: ReceiverEffectVerification): ReliabilityCheck {
        val target = expectedReceiverEffects(run)
        val actual = effects.observed
        if (run.status in setOf(WebhookTestRunStatus.TIMED_OUT, WebhookTestRunStatus.INTERRUPTED)) {
            return ReliabilityCheck(ReportCheckCode.RECEIVER_EFFECTS, ReportVerdict.UNVERIFIED, ReportReason.EXECUTION_NOT_COMPLETED,
                "A stopped scenario is not checked against complete-scenario effect targets; receiver effects may still occur after the sender stops.", emptyList(), effects.checkedAt)
        }
        val measured = actual != null && target != null && effects.inspectionHttpStatus == 200 && actual.runId == run.id &&
            actual.processedEventCount >= 0 && actual.welcomeNotificationCount >= 0 &&
            effects.expected == target && (target.profiles == null || actual.profiles != null)
        val matches = actual != null && target != null && receiverEffectsMatch(target, actual)
        val conclusionConsistent = when (effects.status) {
            EffectVerificationStatus.MATCH -> measured && matches
            EffectVerificationStatus.MISMATCH -> measured && !matches
            EffectVerificationStatus.UNVERIFIED -> actual == null
        }
        val consistent = effects.runId == run.id && effects.endpointId == run.endpointId && effects.eventId == run.event.id &&
            effects.scenario == run.scenario && effects.runStatus == run.status && conclusionConsistent
        val verdict = if (!consistent) ReportVerdict.UNVERIFIED else when (effects.status) {
            EffectVerificationStatus.MATCH -> ReportVerdict.PASS
            EffectVerificationStatus.MISMATCH -> ReportVerdict.FAIL
            EffectVerificationStatus.UNVERIFIED -> ReportVerdict.UNVERIFIED
        }
        val reason = if (!consistent) ReportReason.INCONSISTENT_RUN_EVIDENCE else when (verdict) {
            ReportVerdict.PASS -> ReportReason.EXPECTED_EFFECTS_OBSERVED
            ReportVerdict.FAIL -> ReportReason.UNEXPECTED_EFFECTS_OBSERVED
            ReportVerdict.UNVERIFIED -> ReportReason.RECEIVER_OBSERVATION_UNAVAILABLE
        }
        val detail = when (verdict) {
            ReportVerdict.PASS -> "Receiver-reported counters and any versioned profile state matched the scenario targets at the observation time."
            ReportVerdict.FAIL -> "Receiver-reported counters or versioned profile state differed from the scenario targets at the observation time."
            ReportVerdict.UNVERIFIED -> "The captured observation does not establish this run's receiver effects."
        }
        return ReliabilityCheck(ReportCheckCode.RECEIVER_EFFECTS, verdict, reason, detail, emptyList(), effects.checkedAt)
    }

    private fun accepted(attempt: TestRunAttemptResponse) = attempt.outcome == WebhookAttemptOutcome.HTTP_RESPONSE && attempt.httpStatus in 200..299

    // Versioned report criteria must not silently change when the runtime retry policy evolves.
    private fun retryableV1(attempt: TestRunAttemptResponse): Boolean = when (attempt.outcome) {
        WebhookAttemptOutcome.HTTP_RESPONSE -> attempt.httpStatus in setOf(408, 429, 500, 502, 503, 504)
        WebhookAttemptOutcome.FAILED -> attempt.failureReason in setOf(WebhookAttemptFailure.TIMEOUT, WebhookAttemptFailure.NETWORK_ERROR)
        WebhookAttemptOutcome.IN_PROGRESS -> false
    }
}
