package com.hookfault.receiver.events

import com.hookfault.receiver.ReceiverMode
import com.hookfault.receiver.ReceiverSettings
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Component
import java.util.UUID

internal data class ReceiverRunSnapshot(
    val runId: UUID,
    val processedEventCount: Long,
    val welcomeNotificationCount: Long,
    val mode: ReceiverMode,
)

@Component
internal class ReceiverRunState(
    private val jdbc: JdbcTemplate,
    private val runTransaction: ReceiverRunTransaction,
    private val settings: ReceiverSettings,
) {
    fun inspect(runId: UUID): ReceiverRunSnapshot = checkNotNull(
        jdbc.queryForObject(
            """
            SELECT
                (SELECT count(*) FROM ${settings.mode.processedEventsTable} WHERE run_id = ?) AS events,
                (SELECT count(*) FROM ${settings.mode.notificationsTable} WHERE run_id = ?) AS notifications
            """.trimIndent(),
            RowMapper { row, _ -> ReceiverRunSnapshot(runId, row.getLong("events"), row.getLong("notifications"), settings.mode) },
            runId, runId,
        ),
    )

    fun reset(runId: UUID) = runTransaction.write(runId) {
        jdbc.update("DELETE FROM ${settings.mode.notificationsTable} WHERE run_id = ?", runId)
        jdbc.update("DELETE FROM ${settings.mode.processedEventsTable} WHERE run_id = ?", runId)
        jdbc.update("DELETE FROM ${settings.mode.faultsTable} WHERE run_id = ?", runId)
    }
}
