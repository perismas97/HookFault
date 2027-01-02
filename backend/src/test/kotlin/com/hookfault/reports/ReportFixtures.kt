package com.hookfault.reports

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.events.DemoUserPayload
import com.hookfault.events.WebhookEventEnvelope
import com.hookfault.events.WebhookEventType
import com.hookfault.events.WebhookEventFactory
import com.hookfault.runs.TestRunAttemptResponse
import com.hookfault.runs.WebhookTestRunResponse
import com.hookfault.runs.WebhookTestRunStatus
import com.hookfault.verification.*
import java.time.Instant
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

internal val reportTime: Instant = Instant.parse("2026-11-01T10:00:00Z")

internal fun reportAttempt(number: Int = 1, code: Int? = 204, failure: WebhookAttemptFailure? = null) = TestRunAttemptResponse(
    UUID.randomUUID(), number, if (failure == null) WebhookAttemptOutcome.HTTP_RESPONSE else WebhookAttemptOutcome.FAILED,
    code, failure, 10, reportTime, reportTime.plusMillis(10),
)

internal fun reportRun(scenario: String = "HAPPY_PATH", attempts: List<TestRunAttemptResponse> = listOf(reportAttempt())): WebhookTestRunResponse {
    val id = UUID.randomUUID()
    val accepted = if (scenario == "TRANSIENT_FAILURE") attempts.lastOrNull()?.let { it.httpStatus in 200..299 } == true
        else attempts.all { it.outcome == WebhookAttemptOutcome.HTTP_RESPONSE && it.httpStatus in 200..299 }
    val count = if (scenario == "DUPLICATE_DELIVERY") 3 else 1
    return WebhookTestRunResponse(id, UUID.randomUUID(), scenario,
        if (accepted) WebhookTestRunStatus.HTTP_ACCEPTED else WebhookTestRunStatus.FAILED,
        reportTime, reportTime.plusSeconds(1),
        WebhookEventEnvelope(1, UUID.randomUUID(), WebhookEventType.DEMO_USER_CREATED, reportTime, id,
            DemoUserPayload(UUID.randomUUID(), "Private payload marker")), attempts.firstOrNull(), count, attempts,
        if (scenario == "TRANSIENT_FAILURE") 3 else count)
}

internal fun reportEffects(run: WebhookTestRunResponse, count: Long? = if (run.scenario == "INVALID_SIGNATURE") 0 else 1,
    mode: ObservedReceiverMode = ObservedReceiverMode.SAFE): ReceiverEffectVerification {
    val target = if (run.scenario == "INVALID_SIGNATURE") 0L else 1L
    return ReceiverEffectVerification(run.id, run.endpointId, run.event.id, run.scenario, run.status, reportTime.plusSeconds(2),
        when (count) { null -> EffectVerificationStatus.UNVERIFIED; target -> EffectVerificationStatus.MATCH; else -> EffectVerificationStatus.MISMATCH },
        when (count) { null -> EffectVerificationReason.NETWORK_ERROR; target -> EffectVerificationReason.COUNTS_MATCH; else -> EffectVerificationReason.UNEXPECTED_COUNTS },
        ExpectedReceiverEffects(target, target), count?.let { ObservedReceiverEffects(run.id, mode, it, it) }, if (count == null) null else 200)
}

internal fun outOfOrderReportRun(): WebhookTestRunResponse {
    val base = reportRun()
    val factory = WebhookEventFactory(Clock.fixed(reportTime, ZoneOffset.UTC))
    val userId = UUID.randomUUID()
    val events = listOf(factory.profileUpdated(base.id, userId, 2, "Current demo profile"), factory.profileUpdated(base.id, userId, 1, "Previous demo profile"))
    val attempts = events.mapIndexed { index, event -> reportAttempt(index + 1).copy(eventId = event.id) }
    return base.copy(scenario = "OUT_OF_ORDER", event = events[0], events = events, attempt = attempts[0], attempts = attempts,
        plannedDeliveries = 2, maxAttempts = 2, executionTimeoutMs = 20000)
}
