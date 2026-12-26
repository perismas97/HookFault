package com.hookfault.reports

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.util.UUID

@Repository
class ReliabilityReportRepository(private val jdbc: JdbcTemplate, mapper: ObjectMapper) {
    private val reader = mapper.readerFor(ReliabilityReportContent::class.java).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    private val writer = mapper.writerFor(ReliabilityReportContent::class.java)
    private val reportMapper = RowMapper { row, _ ->
        val id = row.getObject("id", UUID::class.java)
        val runId = row.getObject("run_id", UUID::class.java)
        val version = row.getInt("rule_version")
        val verdict = ReportVerdict.valueOf(row.getString("verdict"))
        val content = reader.readValue<ReliabilityReportContent>(row.getString("content"))
        validate(runId, verdict, content)
        check(version in 1..REPORT_RULE_VERSION) { "Unsupported stored report rule version" }
        ReliabilityReport(id, runId, row.getObject("generated_at", OffsetDateTime::class.java).toInstant(), version,
            verdict, content.checks, content.delivery, content.effects)
    }

    @Transactional
    fun create(id: UUID, runId: UUID, verdict: ReportVerdict, content: ReliabilityReportContent): ReliabilityReport {
        validate(runId, verdict, content)
        val json = writer.writeValueAsString(content)
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_REPORT_BYTES) { "Report exceeds the snapshot byte limit" }
        return checkNotNull(jdbc.queryForObject(
            """insert into webhook_reliability_reports (id, run_id, verdict, content, rule_version) values (?, ?, ?, ?::jsonb, ?)
                returning id, run_id, generated_at, rule_version, verdict, content""", reportMapper,
            id, runId, verdict.name, json, REPORT_RULE_VERSION,
        ))
    }

    fun findById(id: UUID): ReliabilityReport? = jdbc.query(
        "select id, run_id, generated_at, rule_version, verdict, content from webhook_reliability_reports where id = ?",
        reportMapper, id,
    ).singleOrNull()

    fun findPage(runId: UUID, limit: Int, offset: Int): List<ReliabilityReportSummary>? {
        val rows = jdbc.query(
            """
            select p.id, p.run_id, p.generated_at, p.rule_version, p.verdict
            from webhook_test_runs r left join lateral (
                select id, run_id, generated_at, rule_version, verdict from webhook_reliability_reports
                where run_id = r.id order by generated_at desc, id desc limit ? offset ?
            ) p on true where r.id = ? order by p.generated_at desc, p.id desc
            """.trimIndent(), RowMapper { row, _ ->
                row.getObject("id", UUID::class.java)?.let { id ->
                    ReliabilityReportSummary(id, row.getObject("run_id", UUID::class.java),
                        row.getObject("generated_at", OffsetDateTime::class.java).toInstant(), row.getInt("rule_version"),
                        ReportVerdict.valueOf(row.getString("verdict")))
                }
            }, limit, offset, runId,
        )
        return if (rows.isEmpty()) null else rows.filterNotNull()
    }

    private fun validate(runId: UUID, verdict: ReportVerdict, content: ReliabilityReportContent) {
        val delivery = content.delivery
        val effects = content.effects
        check(delivery.runId == runId && effects.runId == runId && effects.eventId == delivery.eventId &&
            effects.endpointId == delivery.endpointId && effects.scenario == delivery.scenario && effects.runStatus == delivery.status) {
            "Stored report evidence identity does not match"
        }
        check(content.checks.size == 2 && content.checks.map { it.code }.toSet() == ReportCheckCode.entries.toSet() &&
            reportVerdict(content.checks) == verdict) { "Stored report conclusions do not match" }
        val ids = delivery.attempts.map { it.id }.toSet()
        check(content.checks.all { check -> check.attemptIds.all { it in ids } }) { "Stored report has unrelated attempt references" }
        check(content.checks.single { it.code == ReportCheckCode.RECEIVER_EFFECTS }.observationCheckedAt == effects.checkedAt) {
            "Stored report observation reference does not match"
        }
    }
}
