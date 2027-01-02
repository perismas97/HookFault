package com.hookfault.runs

import com.hookfault.events.WebhookEventEnvelope
import com.hookfault.events.WebhookEventType
import java.util.UUID

internal fun outOfOrderTarget(run: WebhookTestRunResponse): WebhookEventEnvelope? {
    val events = run.events ?: return null
    return events.firstOrNull()?.takeIf { it == run.event && validOutOfOrderEvents(run.id, events) }
}

internal fun validOutOfOrderEvents(runId: UUID, events: List<WebhookEventEnvelope>): Boolean =
    events.size == 2 && events[0].id != events[1].id &&
        events.all { it.runId == runId && it.type == WebhookEventType.DEMO_USER_PROFILE_UPDATED } &&
        events[0].payload.userId == events[1].payload.userId &&
        events[0].payload.version == 2 && events[1].payload.version == 1
