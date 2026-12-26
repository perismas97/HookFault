package com.hookfault.reports

import com.hookfault.runs.InvalidTestRunPaginationException
import com.hookfault.runs.WebhookTestRunNotFoundException
import com.hookfault.runs.WebhookTestRunRepository
import com.hookfault.verification.ReceiverEffectVerificationService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class ReliabilityReportService(
    private val runs: WebhookTestRunRepository,
    private val verification: ReceiverEffectVerificationService,
    private val policy: ReliabilityReportPolicy,
    private val reports: ReliabilityReportRepository,
) {
    @Transactional(propagation = Propagation.NEVER)
    @Throws(InterruptedException::class)
    fun generate(runId: UUID): ReliabilityReport {
        val run = runs.findById(runId) ?: throw WebhookTestRunNotFoundException()
        val effects = verification.verify(run)
        val content = policy.evaluate(run, effects)
        return reports.create(UUID.randomUUID(), runId, reportVerdict(content.checks), content)
    }

    @Transactional(readOnly = true)
    fun get(id: UUID): ReliabilityReport = reports.findById(id) ?: throw ReliabilityReportNotFoundException()

    @Transactional(readOnly = true)
    fun list(runId: UUID, limit: Int, offset: Int): ReliabilityReportListResponse {
        if (limit !in 1..100 || offset < 0) throw InvalidTestRunPaginationException()
        val rows = reports.findPage(runId, limit + 1, offset) ?: throw WebhookTestRunNotFoundException()
        return ReliabilityReportListResponse(runId, rows.take(limit), limit, offset, rows.size > limit)
    }
}
