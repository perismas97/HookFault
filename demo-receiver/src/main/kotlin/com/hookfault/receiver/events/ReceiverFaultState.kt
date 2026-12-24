package com.hookfault.receiver.events

import com.hookfault.receiver.ReceiverMode
import com.hookfault.receiver.ReceiverSettings
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Component
import java.util.UUID

internal const val DEMO_RESPONSE_DELAY_MILLIS = 6_000L

internal enum class ReceiverFault {
    NONE, HTTP_500, DELAY_RESPONSE,
}

internal enum class ReceiverFaultProfile(val limit: Int, val fault: ReceiverFault) {
    NONE(0, ReceiverFault.NONE),
    TEMPORARY_FAILURE(2, ReceiverFault.HTTP_500),
    SLOW_RESPONSE(1, ReceiverFault.DELAY_RESPONSE),
}

internal data class ReceiverFaultSnapshot(
    val runId: UUID,
    val temporaryFailuresApplied: Int,
    val responseDelaysApplied: Int,
    val mode: ReceiverMode,
)

@Component
internal class ReceiverFaultState(private val jdbc: JdbcTemplate, private val settings: ReceiverSettings) {
    // Called inside the processing transaction, under the same run lock as reset.
    fun claim(runId: UUID, profile: ReceiverFaultProfile): ReceiverFault {
        if (profile == ReceiverFaultProfile.NONE) return ReceiverFault.NONE
        val claimed = jdbc.query(
            """
            INSERT INTO ${settings.mode.faultsTable} AS faults (run_id, profile, applied_count)
            VALUES (?, ?, 1)
            ON CONFLICT (run_id, profile) DO UPDATE
                SET applied_count = faults.applied_count + 1
                WHERE faults.applied_count < ?
            RETURNING applied_count
            """.trimIndent(),
            RowMapper { row, _ -> row.getInt("applied_count") },
            runId, profile.name, profile.limit,
        )
        return if (claimed.isEmpty()) ReceiverFault.NONE else profile.fault
    }

    fun inspect(runId: UUID): ReceiverFaultSnapshot = checkNotNull(jdbc.queryForObject(
        """
        SELECT
            COALESCE(MAX(applied_count) FILTER (WHERE profile = 'TEMPORARY_FAILURE'), 0) AS failures,
            COALESCE(MAX(applied_count) FILTER (WHERE profile = 'SLOW_RESPONSE'), 0) AS delays
        FROM ${settings.mode.faultsTable} WHERE run_id = ?
        """.trimIndent(),
        RowMapper { row, _ -> ReceiverFaultSnapshot(runId, row.getInt("failures"), row.getInt("delays"), settings.mode) },
        runId,
    ))
}
