package com.hookfault.delivery

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.util.UUID

@Repository
class WebhookDeliveryAttemptRepository(private val jdbc: JdbcTemplate) {
    private val columns = "id, endpoint_id, run_id, event_id, attempt_number, started_at, completed_at, " +
        "duration_ms, outcome, http_status, failure_reason"
    private val rowMapper = RowMapper { row, _ ->
        WebhookDeliveryAttempt(
            id = row.getObject("id", UUID::class.java),
            endpointId = row.getObject("endpoint_id", UUID::class.java),
            runId = row.getObject("run_id", UUID::class.java),
            eventId = row.getObject("event_id", UUID::class.java),
            attemptNumber = row.getInt("attempt_number"),
            startedAt = row.getObject("started_at", OffsetDateTime::class.java).toInstant(),
            completedAt = row.getObject("completed_at", OffsetDateTime::class.java)?.toInstant(),
            durationMs = row.getObject("duration_ms", Long::class.javaObjectType),
            outcome = WebhookAttemptOutcome.valueOf(row.getString("outcome")),
            httpStatus = row.getObject("http_status", Int::class.javaObjectType),
            failureReason = row.getString("failure_reason")?.let(WebhookAttemptFailure::valueOf),
        )
    }

    @Transactional
    fun start(id: UUID, endpointId: UUID, runId: UUID, eventId: UUID, attemptNumber: Int): WebhookDeliveryAttempt =
        checkNotNull(jdbc.queryForObject(
            """
            insert into webhook_delivery_attempts (id, endpoint_id, run_id, event_id, attempt_number)
            values (?, ?, ?, ?, ?)
            returning $columns
            """.trimIndent(),
            rowMapper, id, endpointId, runId, eventId, attemptNumber,
        )) { "Delivery attempt insert returned no row" }

    @Transactional
    fun complete(
        id: UUID,
        durationMs: Long,
        httpStatus: Int?,
        failureReason: WebhookAttemptFailure?,
    ): WebhookDeliveryAttempt {
        val outcome = if (failureReason == null) WebhookAttemptOutcome.HTTP_RESPONSE else WebhookAttemptOutcome.FAILED
        return jdbc.query(
            """
            update webhook_delivery_attempts
            set completed_at = CURRENT_TIMESTAMP, duration_ms = ?, outcome = ?, http_status = ?, failure_reason = ?
            where id = ? and outcome = 'IN_PROGRESS'
            returning $columns
            """.trimIndent(),
            rowMapper, durationMs, outcome.name, httpStatus, failureReason?.name, id,
        ).singleOrNull() ?: throw IllegalStateException("Delivery attempt is missing or already completed")
    }

    fun findById(id: UUID): WebhookDeliveryAttempt? = jdbc.query(
        "select $columns from webhook_delivery_attempts where id = ?", rowMapper, id,
    ).singleOrNull()
}
