package com.hookfault.delivery

import java.time.Instant
import java.util.UUID

enum class WebhookAttemptOutcome {
    IN_PROGRESS,
    HTTP_RESPONSE,
    FAILED,
}

enum class WebhookAttemptFailure {
    TIMEOUT,
    RESPONSE_TOO_LARGE,
    NETWORK_ERROR,
    INTERRUPTED,
    INTERNAL_ERROR,
}

data class WebhookDeliveryAttempt(
    val id: UUID,
    val endpointId: UUID,
    val runId: UUID,
    val eventId: UUID,
    val attemptNumber: Int,
    val startedAt: Instant,
    val completedAt: Instant?,
    val durationMs: Long?,
    val outcome: WebhookAttemptOutcome,
    val httpStatus: Int?,
    val failureReason: WebhookAttemptFailure?,
)
