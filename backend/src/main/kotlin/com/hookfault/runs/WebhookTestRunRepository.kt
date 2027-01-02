package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.events.WebhookEventEnvelope
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

@Repository
class WebhookTestRunRepository(private val jdbc: JdbcTemplate, mapper: ObjectMapper) {
    private val reader = mapper.readerFor(WebhookEventEnvelope::class.java)
    private val rowMapper = RowMapper { row, _ ->
        val id = row.getObject("id", UUID::class.java)
        val event = reader.readValue<WebhookEventEnvelope>(row.getBytes("event_body"))
        check(event.runId == id && event.id == row.getObject("event_id", UUID::class.java)) { "Stored run event metadata does not match" }
        val planned = row.getBytes("planned_event_body")?.let { body ->
            reader.readValue<WebhookEventEnvelope>(body).also {
                check(it.runId == id && it.id == row.getObject("planned_event_id", UUID::class.java)) { "Stored planned event metadata does not match" }
            }
        }
        WebhookTestRunResponse(
            id = id, endpointId = row.getObject("endpoint_id", UUID::class.java),
            scenario = row.getString("scenario"), status = WebhookTestRunStatus.valueOf(row.getString("status")),
            createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            completedAt = row.getObject("completed_at", OffsetDateTime::class.java)?.toInstant(),
            event = event,
            attempt = mapAttempt(row),
            plannedDeliveries = row.getInt("planned_deliveries"),
            maxAttempts = row.getInt("max_attempts"),
            executionTimeoutMs = row.getObject("execution_timeout_ms", Long::class.javaObjectType),
            events = if (row.getString("scenario") == "OUT_OF_ORDER") listOfNotNull(planned) else null,
        )
    }

    @Transactional
    fun create(id: UUID, endpointId: UUID, event: SerializedWebhookEvent, scenario: WebhookTestScenario = WebhookTestScenario.HAPPY_PATH,
        executionTimeoutMs: Long? = null, additionalEvents: List<SerializedWebhookEvent> = emptyList()) {
        require(event.envelope.runId == id) { "Event must belong to this run" }
        val planned = listOf(event) + additionalEvents
        require(if (scenario == WebhookTestScenario.OUT_OF_ORDER) validOutOfOrderEvents(id, planned.map { it.envelope }) else additionalEvents.isEmpty()) {
            "Stored events do not match the scenario"
        }
        jdbc.update(
            "insert into webhook_test_runs (id, endpoint_id, event_id, event_body, scenario, planned_deliveries, max_attempts, execution_timeout_ms) values (?, ?, ?, ?, ?, ?, ?, ?)",
            id, endpointId, event.envelope.id, event.bodyBytes(), scenario.name, scenario.plannedDeliveries, scenario.maxAttempts, executionTimeoutMs,
        )
        planned.forEachIndexed { index, item ->
            jdbc.update("insert into webhook_test_run_events (run_id, delivery_position, event_id, event_body) values (?, ?, ?, ?)",
                id, index + 1, item.envelope.id, item.bodyBytes())
        }
    }

    @Transactional
    fun finish(id: UUID, status: WebhookTestRunStatus) {
        require(status != WebhookTestRunStatus.IN_PROGRESS) { "Use a terminal test run status" }
        check(jdbc.update(
            "update webhook_test_runs set status = ?, completed_at = CURRENT_TIMESTAMP where id = ? and status = 'IN_PROGRESS'",
            status.name, id,
        ) == 1) { "Test run is missing or already completed" }
    }

    // One statement gives run, event, and attempt a consistent database snapshot.
    fun findById(id: UUID): WebhookTestRunResponse? {
        val rows = jdbc.query(
            """
            select r.id, r.endpoint_id, r.scenario, r.status, r.created_at, r.completed_at, r.event_id, r.event_body, r.planned_deliveries, r.max_attempts, r.execution_timeout_ms,
                   a.id as attempt_id, a.attempt_number, a.outcome, a.http_status, a.failure_reason, a.duration_ms,
                   a.started_at as attempt_started_at, a.completed_at as attempt_completed_at, a.event_id as attempt_event_id,
                   e.event_body as planned_event_body, e.event_id as planned_event_id
            from webhook_test_runs r
            left join webhook_test_run_events e on e.run_id = r.id and r.scenario = 'OUT_OF_ORDER'
            left join webhook_delivery_attempts a
              on a.run_id = r.id and a.endpoint_id = r.endpoint_id
                 and ((r.scenario = 'OUT_OF_ORDER' and a.event_id = e.event_id and a.attempt_number = e.delivery_position)
                      or (r.scenario <> 'OUT_OF_ORDER' and a.event_id = r.event_id))
                 and a.attempt_number between 1 and r.max_attempts
            where r.id = ?
            order by e.delivery_position, a.attempt_number
            """.trimIndent(), rowMapper, id,
        )
        val first = rows.firstOrNull() ?: return null
        val attempts = rows.mapNotNull { it.attempt }
        return first.copy(attempt = attempts.firstOrNull { it.attemptNumber == 1 }, attempts = attempts,
            events = if (first.scenario == "OUT_OF_ORDER") rows.flatMap { it.events.orEmpty() }.distinctBy { it.id } else null)
    }

    fun findPage(limit: Int, offset: Int): List<WebhookTestRunSummary> = jdbc.query(
        """
        select id, endpoint_id, event_id, scenario, status, created_at, completed_at, planned_deliveries, max_attempts, execution_timeout_ms
        from webhook_test_runs order by created_at desc, id desc limit ? offset ?
        """.trimIndent(),
        RowMapper { row, _ ->
            WebhookTestRunSummary(
                row.getObject("id", UUID::class.java), row.getObject("endpoint_id", UUID::class.java),
                row.getObject("event_id", UUID::class.java), row.getString("scenario"),
                WebhookTestRunStatus.valueOf(row.getString("status")),
                row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                row.getObject("completed_at", OffsetDateTime::class.java)?.toInstant(),
                row.getInt("planned_deliveries"), row.getInt("max_attempts"),
                row.getObject("execution_timeout_ms", Long::class.javaObjectType),
            )
        }, limit, offset,
    )

    fun findAttemptPage(id: UUID, limit: Int, offset: Int): List<TestRunAttemptResponse>? {
        // The parent row distinguishes an unknown run from an empty page in one database snapshot.
        val rows = jdbc.query(
            """
            select r.scenario, a.id as attempt_id, a.attempt_number, a.outcome, a.http_status, a.failure_reason, a.duration_ms,
                   a.started_at as attempt_started_at, a.completed_at as attempt_completed_at, a.event_id as attempt_event_id
            from webhook_test_runs r
            left join lateral (
                select a.* from webhook_delivery_attempts a
                where a.run_id = r.id and a.endpoint_id = r.endpoint_id
                  and ((r.scenario <> 'OUT_OF_ORDER' and a.event_id = r.event_id) or
                       (r.scenario = 'OUT_OF_ORDER' and exists (
                           select 1 from webhook_test_run_events e where e.run_id = r.id and e.event_id = a.event_id
                               and e.delivery_position = a.attempt_number)))
                  and a.attempt_number between 1 and r.max_attempts
                order by a.attempt_number asc limit ? offset ?
            ) a on true
            where r.id = ? order by a.attempt_number asc
            """.trimIndent(), RowMapper { row, _ -> mapAttempt(row) }, limit, offset, id,
        )
        return if (rows.isEmpty()) null else rows.filterNotNull()
    }

    private fun mapAttempt(row: ResultSet): TestRunAttemptResponse? =
        row.getObject("attempt_id", UUID::class.java)?.let { id ->
            TestRunAttemptResponse(
                id, row.getInt("attempt_number"), WebhookAttemptOutcome.valueOf(row.getString("outcome")),
                row.getObject("http_status", Int::class.javaObjectType),
                row.getString("failure_reason")?.let(WebhookAttemptFailure::valueOf),
                row.getObject("duration_ms", Long::class.javaObjectType),
                row.getObject("attempt_started_at", OffsetDateTime::class.java).toInstant(),
                row.getObject("attempt_completed_at", OffsetDateTime::class.java)?.toInstant(),
                if (row.getString("scenario") == "OUT_OF_ORDER") row.getObject("attempt_event_id", UUID::class.java) else null,
            )
        }
}
