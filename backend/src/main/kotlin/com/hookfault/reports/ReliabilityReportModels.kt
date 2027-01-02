package com.hookfault.reports

import com.fasterxml.jackson.annotation.JsonInclude
import com.hookfault.runs.TestRunAttemptResponse
import com.hookfault.runs.WebhookTestRunResponse
import com.hookfault.runs.WebhookTestRunStatus
import com.hookfault.verification.ReceiverEffectVerification
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

internal const val REPORT_RULE_VERSION = 3
internal const val MAX_REPORT_BYTES = 64 * 1024
enum class ReportVerdict { PASS, FAIL, UNVERIFIED }
enum class ReportCheckCode { DELIVERY_EXPECTATION, RECEIVER_EFFECTS }
enum class ReportReason {
    EXPECTED_HTTP_RESPONSES, SIGNATURE_REJECTED_WITH_401, RETRY_DELIVERY_CONFIRMED,
    UNEXPECTED_HTTP_RESPONSE, UNEXPECTED_SIGNATURE_ACCEPTANCE, DELIVERY_NOT_CONFIRMED,
    INCOMPLETE_DELIVERY_EVIDENCE, UNSUPPORTED_SCENARIO, INCONSISTENT_RUN_EVIDENCE,
    EXPECTED_EFFECTS_OBSERVED, UNEXPECTED_EFFECTS_OBSERVED, RECEIVER_OBSERVATION_UNAVAILABLE,
    EXECUTION_NOT_COMPLETED,
}

class ReliabilityReportNotFoundException : RuntimeException("Reliability report not found")
class InvalidReportIdException : IllegalArgumentException("Invalid report ID")

data class ReliabilityCheck(
    val code: ReportCheckCode,
    val verdict: ReportVerdict,
    val reason: ReportReason,
    val detail: String,
    val attemptIds: List<UUID>,
    val observationCheckedAt: Instant?,
)

data class ReportDeliveryEvidence(
    val runId: UUID,
    val endpointId: UUID,
    val eventId: UUID,
    val scenario: String,
    val status: WebhookTestRunStatus,
    val createdAt: Instant,
    val completedAt: Instant?,
    val plannedDeliveries: Int,
    val maxAttempts: Int,
    val attempts: List<TestRunAttemptResponse>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val executionTimeoutMs: Long? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val events: List<ReportEventEvidence>? = null,
) {
    companion object {
        fun from(run: WebhookTestRunResponse) = ReportDeliveryEvidence(run.id, run.endpointId, run.event.id,
            run.scenario, run.status, run.createdAt, run.completedAt, run.plannedDeliveries, run.maxAttempts, run.attempts.toList(), run.executionTimeoutMs,
            run.events?.mapIndexed { index, event -> ReportEventEvidence(event.id, event.payload.userId, event.payload.version, index + 1) })
    }
}

data class ReportEventEvidence(val eventId: UUID, val userId: UUID, val version: Int?, val deliveryPosition: Int)

data class ReliabilityReportContent(
    val checks: List<ReliabilityCheck>,
    val delivery: ReportDeliveryEvidence,
    val effects: ReceiverEffectVerification,
)

@Schema(description = "An immutable stored snapshot evaluated by a versioned local-demo policy. Verdicts apply only to the recorded scenario evidence, not a production or cryptographic security guarantee.")
data class ReliabilityReport(
    val id: UUID,
    val runId: UUID,
    val generatedAt: Instant,
    val ruleVersion: Int,
    val verdict: ReportVerdict,
    val checks: List<ReliabilityCheck>,
    val delivery: ReportDeliveryEvidence,
    val effects: ReceiverEffectVerification,
)

data class ReliabilityReportSummary(val id: UUID, val runId: UUID, val generatedAt: Instant, val ruleVersion: Int, val verdict: ReportVerdict)
data class ReliabilityReportListResponse(val runId: UUID, val items: List<ReliabilityReportSummary>, val limit: Int, val offset: Int, val hasMore: Boolean)

internal fun reportVerdict(checks: List<ReliabilityCheck>): ReportVerdict = when {
    checks.any { it.verdict == ReportVerdict.FAIL } -> ReportVerdict.FAIL
    checks.size == 2 && checks.all { it.verdict == ReportVerdict.PASS } -> ReportVerdict.PASS
    else -> ReportVerdict.UNVERIFIED
}
