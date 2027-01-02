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
    val profiles: List<ReceiverProfileSnapshot> = emptyList(),
)

internal data class ReceiverProfileSnapshot(val userId: UUID, val version: Int, val displayName: String, val eventId: UUID)

@Component
internal class ReceiverRunState(
    private val jdbc: JdbcTemplate,
    private val runTransaction: ReceiverRunTransaction,
    private val settings: ReceiverSettings,
) {
    fun inspect(runId: UUID): ReceiverRunSnapshot {
        val rows = jdbc.query(
            """
            SELECT
                (SELECT count(*) FROM ${settings.mode.processedEventsTable} WHERE run_id = ?) AS events,
                (SELECT count(*) FROM ${settings.mode.notificationsTable} WHERE run_id = ?) AS notifications,
                p.user_id, p.version, p.display_name, p.event_id
            FROM (VALUES (1)) AS seed(n)
            LEFT JOIN LATERAL (
                SELECT user_id, version, display_name, event_id FROM ${settings.mode.profilesTable}
                WHERE run_id = ? ORDER BY user_id LIMIT 2
            ) p ON true
            """.trimIndent(),
            RowMapper { row, _ ->
                ReceiverRunSnapshot(runId, row.getLong("events"), row.getLong("notifications"), settings.mode) to
                    row.getObject("user_id", UUID::class.java)?.let { userId ->
                        ReceiverProfileSnapshot(userId, row.getInt("version"), row.getString("display_name"), row.getObject("event_id", UUID::class.java))
                    }
            }, runId, runId, runId,
        )
        return rows.first().first.copy(profiles = rows.mapNotNull { it.second })
    }

    fun reset(runId: UUID) = runTransaction.write(runId) {
        jdbc.update("DELETE FROM ${settings.mode.profilesTable} WHERE run_id = ?", runId)
        jdbc.update("DELETE FROM ${settings.mode.notificationsTable} WHERE run_id = ?", runId)
        jdbc.update("DELETE FROM ${settings.mode.processedEventsTable} WHERE run_id = ?", runId)
        jdbc.update("DELETE FROM ${settings.mode.faultsTable} WHERE run_id = ?", runId)
    }
}
