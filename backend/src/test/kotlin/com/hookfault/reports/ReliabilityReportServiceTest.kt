package com.hookfault.reports

import com.hookfault.runs.InvalidTestRunPaginationException
import com.hookfault.runs.WebhookTestRunNotFoundException
import com.hookfault.runs.WebhookTestRunRepository
import com.hookfault.verification.ReceiverEffectVerificationService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import java.util.UUID

class ReliabilityReportServiceTest {
    private val run = reportRun()
    private val effects = reportEffects(run, null)
    private val runs = Mockito.mock(WebhookTestRunRepository::class.java) { run }
    private val verification = Mockito.mock(ReceiverEffectVerificationService::class.java) { effects }
    private var failWrite = false
    private val stored = mutableListOf<ReliabilityReport>()
    private val reports = Mockito.mock(ReliabilityReportRepository::class.java) { call ->
        if (call.method.name == "create") {
            if (failWrite) throw DataAccessResourceFailureException("Private database marker")
            val content = call.getArgument<ReliabilityReportContent>(3)
            ReliabilityReport(call.getArgument(0), call.getArgument(1), reportTime, REPORT_RULE_VERSION,
                call.getArgument(2), content.checks, content.delivery, content.effects).also { stored.add(it) }
        } else null
    }
    private val service = ReliabilityReportService(runs, verification, ReliabilityReportPolicy(), reports)

    @Test
    fun createsSeparateSnapshotsFromOneCapturedRunEachAndPersistsUnavailableEvidence() {
        val first = service.generate(run.id)
        val second = service.generate(run.id)
        assertThat(first.id).isNotEqualTo(second.id)
        assertThat(first.verdict).isEqualTo(ReportVerdict.UNVERIFIED)
        assertThat(first.effects.observed).isNull()
        assertThat(stored).hasSize(2)
        Mockito.verify(runs, Mockito.times(2)).findById(run.id)
        Mockito.verify(verification, Mockito.times(2)).verify(run)
        Mockito.verifyNoMoreInteractions(runs, verification)
    }

    @Test
    fun aStorageFailurePropagatesWithoutAutomaticallyRepeatingTheObservation() {
        failWrite = true
        assertThatThrownBy { service.generate(run.id) }.isInstanceOf(DataAccessResourceFailureException::class.java)
        assertThat(stored).isEmpty()
        Mockito.verify(runs).findById(run.id)
        Mockito.verify(verification).verify(run)
        Mockito.verifyNoMoreInteractions(runs, verification)
    }

    @Test
    fun missingRunsDoNotContactTheReceiverOrWriteReports() {
        Mockito.`when`(runs.findById(run.id)).thenReturn(null)
        assertThatThrownBy { service.generate(run.id) }.isInstanceOf(WebhookTestRunNotFoundException::class.java)
        Mockito.verifyNoInteractions(verification, reports)
    }

    @Test
    fun storedReadsAndBoundedListsNeverInspectOrReloadTheRun() {
        val snapshot = service.generate(run.id)
        Mockito.clearInvocations(runs, verification, reports)
        Mockito.`when`(reports.findById(snapshot.id)).thenReturn(snapshot)
        val summaries = (1..3).map { ReliabilityReportSummary(UUID.randomUUID(), run.id, reportTime, 1, ReportVerdict.PASS) }
        Mockito.`when`(reports.findPage(run.id, 3, 10)).thenReturn(summaries)
        assertThat(service.get(snapshot.id)).isEqualTo(snapshot)
        val page = service.list(run.id, 2, 10)
        assertThat(page.items).containsExactlyElementsOf(summaries.take(2))
        assertThat(page.hasMore).isTrue()
        assertThat(page.offset).isEqualTo(10)
        Mockito.verifyNoInteractions(runs, verification)
    }

    @Test
    fun paginationIsValidatedBeforeAnyReadAndUnknownIsNotEmpty() {
        listOf(0 to 0, 101 to 0, 1 to -1).forEach { (limit, offset) ->
            assertThatThrownBy { service.list(run.id, limit, offset) }.isInstanceOf(InvalidTestRunPaginationException::class.java)
        }
        Mockito.verifyNoInteractions(reports, runs, verification)
        assertThatThrownBy { service.get(UUID.randomUUID()) }.isInstanceOf(ReliabilityReportNotFoundException::class.java)
        assertThatThrownBy { service.list(run.id, 20, 0) }.isInstanceOf(WebhookTestRunNotFoundException::class.java)
        Mockito.`when`(reports.findPage(run.id, 21, 0)).thenReturn(emptyList())
        assertThat(service.list(run.id, 20, 0).items).isEmpty()
    }
}
