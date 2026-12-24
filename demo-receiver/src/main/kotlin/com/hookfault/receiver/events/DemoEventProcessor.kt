package com.hookfault.receiver.events

import com.hookfault.receiver.ReceiverMode
import com.hookfault.receiver.ReceiverSettings
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.util.UUID

@Component
internal class DemoEventProcessor(
    private val jdbc: JdbcTemplate,
    private val runTransaction: ReceiverRunTransaction,
    private val faults: ReceiverFaultState,
    private val settings: ReceiverSettings,
) {
    fun process(event: DemoUserCreated, profile: ReceiverFaultProfile = ReceiverFaultProfile.NONE): ReceiverFault {
        var fault = ReceiverFault.NONE
        runTransaction.write(event.runId) {
            fault = faults.claim(event.runId, profile)
            if (fault != ReceiverFault.HTTP_500) {
                when (settings.mode) {
                    ReceiverMode.SAFE -> recordEvent(event)
                    ReceiverMode.BROKEN -> recordRepeatedEvent(event)
                }
            }
        }
        return fault
    }

    private fun recordEvent(event: DemoUserCreated) {
        // Only a newly claimed event returns a row to the notification insert.
        jdbc.update(
            """
            WITH claimed AS (
                INSERT INTO hookfault_receiver.processed_events (run_id, event_id)
                VALUES (?, ?)
                ON CONFLICT (run_id, event_id) DO NOTHING
                RETURNING run_id, event_id
            )
            INSERT INTO hookfault_receiver.welcome_notifications (run_id, event_id, user_id)
            SELECT run_id, event_id, ? FROM claimed
            """.trimIndent(),
            event.runId, event.eventId, event.userId,
        )
    }

    private fun recordRepeatedEvent(event: DemoUserCreated) {
        // Deliberate business-logic fault: every authenticated delivery performs the fake action again.
        jdbc.update(
            """
            WITH processed AS (
                INSERT INTO hookfault_receiver.broken_processed_events (run_id, event_id, processing_id)
                VALUES (?, ?, ?)
                RETURNING run_id, event_id, processing_id
            )
            INSERT INTO hookfault_receiver.broken_welcome_notifications (run_id, event_id, processing_id, user_id)
            SELECT run_id, event_id, processing_id, ? FROM processed
            """.trimIndent(),
            event.runId, event.eventId, UUID.randomUUID(), event.userId,
        )
    }
}
