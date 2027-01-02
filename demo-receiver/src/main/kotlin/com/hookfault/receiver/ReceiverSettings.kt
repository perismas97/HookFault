package com.hookfault.receiver

import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

// SQL identifiers are fixed by these modes, never taken from request or configuration text.
internal enum class ReceiverMode(prefix: String, val lockNamespace: String) {
    SAFE("", "hookfault-receiver"),
    BROKEN("broken_", "hookfault-broken-receiver");

    val processedEventsTable = "hookfault_receiver.${prefix}processed_events"
    val notificationsTable = "hookfault_receiver.${prefix}welcome_notifications"
    val faultsTable = "hookfault_receiver.${prefix}receiver_faults"
    val profilesTable = "hookfault_receiver.${prefix}user_profiles"
}

@Component
internal class ReceiverSettings(environment: Environment) {
    val mode: ReceiverMode = environment.getProperty("hookfault.receiver.mode")?.let { configured ->
        requireNotNull(ReceiverMode.entries.firstOrNull { it.name == configured }) {
            "Receiver mode must be SAFE or BROKEN."
        }
    } ?: ReceiverMode.SAFE
}
