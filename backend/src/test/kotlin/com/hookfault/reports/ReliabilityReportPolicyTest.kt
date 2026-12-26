package com.hookfault.reports

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.runs.WebhookTestRunStatus
import com.hookfault.verification.EffectVerificationStatus
import com.hookfault.verification.ObservedReceiverMode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

class ReliabilityReportPolicyTest {
    private val policy = ReliabilityReportPolicy()

    @ParameterizedTest
    @EnumSource(ObservedReceiverMode::class)
    fun aModeNameAloneDoesNotDetermineTheVerdict(mode: ObservedReceiverMode) {
        val run = reportRun()
        val content = policy.evaluate(run, reportEffects(run, mode = mode))
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.PASS)
        assertThat(content.checks.first().attemptIds).containsExactly(run.attempt!!.id)
        assertThat(content.checks.last().observationCheckedAt).isEqualTo(content.effects.checkedAt)
        assertThat(content.delivery.eventId).isEqualTo(run.event.id)
    }

    @Test
    fun duplicatesPassOnlyWithExactlyOneObservedEffect() {
        val run = reportRun("DUPLICATE_DELIVERY", (1..3).map { reportAttempt(it) })
        assertThat(reportVerdict(policy.evaluate(run, reportEffects(run)).checks)).isEqualTo(ReportVerdict.PASS)
        val broken = policy.evaluate(run, reportEffects(run, 3, ObservedReceiverMode.BROKEN))
        assertThat(broken.checks.map { it.verdict }).containsExactly(ReportVerdict.PASS, ReportVerdict.FAIL)
        assertThat(reportVerdict(broken.checks)).isEqualTo(ReportVerdict.FAIL)
        assertThat(broken.checks.last().reason).isEqualTo(ReportReason.UNEXPECTED_EFFECTS_OBSERVED)
    }

    @ParameterizedTest
    @ValueSource(ints = [301, 400, 404, 429, 500, 599, 600, 999])
    fun completeNonSuccessfulResponsesAreFailureEvidence(code: Int) {
        val run = reportRun(attempts = listOf(reportAttempt(code = code)))
        val content = policy.evaluate(run, reportEffects(run))
        assertThat(content.checks.first().reason).isEqualTo(ReportReason.UNEXPECTED_HTTP_RESPONSE)
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.FAIL)
    }

    @Test
    fun invalidSignatureRequiresBothAComplete401AndNoEffects() {
        val run = reportRun("INVALID_SIGNATURE", listOf(reportAttempt(code = 401)))
        val content = policy.evaluate(run, reportEffects(run))
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.PASS)
        assertThat(content.checks.first().reason).isEqualTo(ReportReason.SIGNATURE_REJECTED_WITH_401)
        assertThat(reportVerdict(policy.evaluate(run, reportEffects(run, 1)).checks)).isEqualTo(ReportVerdict.FAIL)
        assertThat(reportVerdict(policy.evaluate(run, reportEffects(run, null)).checks)).isEqualTo(ReportVerdict.UNVERIFIED)
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 202, 204, 299])
    fun successfulHttpDoesNotPassTheInvalidSignatureScenario(code: Int) {
        val run = reportRun("INVALID_SIGNATURE", listOf(reportAttempt(code = code)))
        val content = policy.evaluate(run, reportEffects(run))
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.FAIL)
        assertThat(content.checks.first().reason).isEqualTo(ReportReason.UNEXPECTED_SIGNATURE_ACCEPTANCE)
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 403, 404, 429, 500, 503])
    fun unrelatedErrorsDoNotProveSignatureRejection(code: Int) {
        val run = reportRun("INVALID_SIGNATURE", listOf(reportAttempt(code = code)))
        assertThat(reportVerdict(policy.evaluate(run, reportEffects(run)).checks)).isEqualTo(ReportVerdict.UNVERIFIED)
    }

    @ParameterizedTest
    @EnumSource(WebhookAttemptFailure::class)
    fun transportFailureDoesNotEstablishDeliveryEvenWithMatchingEffects(failure: WebhookAttemptFailure) {
        val run = reportRun(attempts = listOf(reportAttempt(code = null, failure = failure)))
        val content = policy.evaluate(run, reportEffects(run))
        assertThat(content.checks.map { it.verdict }).containsExactly(ReportVerdict.UNVERIFIED, ReportVerdict.PASS)
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.UNVERIFIED)
    }

    @Test
    fun a401HeaderWithAFailedBodyIsNotAConfirmedRejection() {
        val run = reportRun("INVALID_SIGNATURE", listOf(reportAttempt(code = 401, failure = WebhookAttemptFailure.TIMEOUT)))
        assertThat(reportVerdict(policy.evaluate(run, reportEffects(run)).checks)).isEqualTo(ReportVerdict.UNVERIFIED)
    }

    @Test
    fun aBoundedRetryRecoveryPassesWithMatchingEffects() {
        val run = reportRun("TRANSIENT_FAILURE", listOf(reportAttempt(1, 500), reportAttempt(2, 503), reportAttempt(3)))
        val content = policy.evaluate(run, reportEffects(run))
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.PASS)
        assertThat(content.checks.first().reason).isEqualTo(ReportReason.RETRY_DELIVERY_CONFIRMED)
        assertThat(content.checks.first().attemptIds).containsExactlyElementsOf(run.attempts.map { it.id })
        assertThat(reportVerdict(policy.evaluate(run, reportEffects(run, 2)).checks)).isEqualTo(ReportVerdict.FAIL)
    }

    @Test
    fun exhaustedHttpResponsesFailButAnOfflineReceiverRemainsUnverified() {
        val failed = reportRun("TRANSIENT_FAILURE", (1..3).map { reportAttempt(it, 500) })
        assertThat(reportVerdict(policy.evaluate(failed, reportEffects(failed, null)).checks)).isEqualTo(ReportVerdict.FAIL)
        val offline = reportRun("TRANSIENT_FAILURE", (1..3).map { reportAttempt(it, null, WebhookAttemptFailure.NETWORK_ERROR) })
        assertThat(reportVerdict(policy.evaluate(offline, reportEffects(offline, null)).checks)).isEqualTo(ReportVerdict.UNVERIFIED)
    }

    @Test
    fun partialPendingAndContradictoryEvidenceCannotPass() {
        val base = reportRun()
        val incomplete = listOf(
            base.copy(status = WebhookTestRunStatus.IN_PROGRESS, completedAt = null),
            base.copy(attempts = emptyList()),
            base.copy(attempts = listOf(base.attempt!!.copy(completedAt = null))),
            base.copy(attempts = listOf(base.attempt!!.copy(outcome = WebhookAttemptOutcome.IN_PROGRESS))),
            base.copy(scenario = "DUPLICATE_DELIVERY", plannedDeliveries = 3, maxAttempts = 3),
            base.copy(status = WebhookTestRunStatus.FAILED),
            base.copy(maxAttempts = 2),
            base.copy(attempts = listOf(base.attempt!!.copy(attemptNumber = 2))),
            base.copy(attempts = listOf(base.attempt!!.copy(httpStatus = null))),
            base.copy(attempts = listOf(base.attempt!!.copy(durationMs = -1))),
            base.copy(scenario = "FUTURE_SCENARIO"),
            reportRun("TRANSIENT_FAILURE", listOf(reportAttempt(code = 500))),
            reportRun("TRANSIENT_FAILURE", listOf(reportAttempt(1, 404), reportAttempt(2))),
        )
        incomplete.forEach { run ->
            assertThat(policy.evaluate(run, reportEffects(run)).checks.first().verdict)
                .describedAs("No PASS for incomplete or inconsistent evidence: %s", run).isEqualTo(ReportVerdict.UNVERIFIED)
        }
    }

    @Test
    fun missingOrUnrelatedObservationsCannotPass() {
        val run = reportRun()
        val effects = reportEffects(run)
        val unknown = listOf(reportEffects(run, null), effects.copy(runId = UUID.randomUUID()),
            effects.copy(observed = null), effects.copy(inspectionHttpStatus = 503),
            effects.copy(status = EffectVerificationStatus.MISMATCH),
            effects.copy(expected = effects.expected!!.copy(welcomeNotificationCount = 0)))
        unknown.forEach {
            assertThat(policy.evaluate(run, it).checks.last().verdict).isEqualTo(ReportVerdict.UNVERIFIED)
        }
    }

    @Test
    fun confirmedCounterMismatchIsNotHiddenByUncertainDelivery() {
        val run = reportRun(attempts = listOf(reportAttempt(code = null, failure = WebhookAttemptFailure.TIMEOUT)))
        assertThat(reportVerdict(policy.evaluate(run, reportEffects(run, 2)).checks)).isEqualTo(ReportVerdict.FAIL)
        assertThat(reportVerdict(emptyList())).isEqualTo(ReportVerdict.UNVERIFIED)
    }

    @ParameterizedTest
    @EnumSource(value = WebhookTestRunStatus::class, names = ["TIMED_OUT", "INTERRUPTED"])
    fun incompleteExecutionHasExplicitUnverifiedChecksAndRetainsItsBudget(status: WebhookTestRunStatus) {
        val run = reportRun().copy(status = status, executionTimeoutMs = 800)
        val content = policy.evaluate(run, reportEffects(run, 0))
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.UNVERIFIED)
        assertThat(content.checks.map { it.reason }).containsOnly(ReportReason.EXECUTION_NOT_COMPLETED)
        assertThat(content.delivery.executionTimeoutMs).isEqualTo(800)
        assertThat(content.delivery.attempts).isEqualTo(run.attempts)
    }
}
