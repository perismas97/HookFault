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
        val expected = when (run.scenario) {
            "INVALID_SIGNATURE" -> ExpectedReceiverEffects(0, 0)
            "HAPPY_PATH", "DUPLICATE_DELIVERY", "TRANSIENT_FAILURE" -> ExpectedReceiverEffects(1, 1)
            else -> null
        }
        fun result(reason: EffectVerificationReason, observed: ObservedReceiverEffects? = null, httpStatus: Int? = null) =
            ReceiverEffectVerification(run.id, run.endpointId, run.event.id, run.scenario, run.status, Instant.now(),
                when (reason) {
                    EffectVerificationReason.COUNTS_MATCH -> EffectVerificationStatus.MATCH
                    EffectVerificationReason.UNEXPECTED_COUNTS -> EffectVerificationStatus.MISMATCH
                    else -> EffectVerificationStatus.UNVERIFIED
                }, reason, expected, observed, httpStatus)
        if (expected == null) return result(EffectVerificationReason.UNSUPPORTED_SCENARIO)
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
                val matches = actual.processedEventCount == expected.processedEventCount &&
                    actual.welcomeNotificationCount == expected.welcomeNotificationCount
                result(if (matches) EffectVerificationReason.COUNTS_MATCH else EffectVerificationReason.UNEXPECTED_COUNTS,
                    actual, inspection.httpStatus)
            }
        }
    }
}
