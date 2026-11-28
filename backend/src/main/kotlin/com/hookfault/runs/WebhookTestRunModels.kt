package com.hookfault.runs

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.events.WebhookEventEnvelope
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Pattern
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

class WebhookTestRunNotFoundException : RuntimeException("Webhook test run not found")
class InvalidTestRunIdException : IllegalArgumentException("Invalid test run ID")

@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
data class ExecuteWebhookTestRunRequest(
    @field:Pattern(regexp = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    @field:Schema(description = "Registered local endpoint UUID.", format = "uuid")
    val endpointId: String,
) {
    @JsonAnySetter
    @Suppress("UNUSED_PARAMETER")
    fun rejectUnexpectedField(name: String, value: JsonNode?) {
        throw IllegalArgumentException("Unexpected test run field")
    }
}

enum class WebhookTestRunStatus {
    IN_PROGRESS,
    HTTP_ACCEPTED,
    FAILED,
}

data class TestRunAttemptResponse(
    val id: UUID,
    val attemptNumber: Int,
    val outcome: WebhookAttemptOutcome,
    val httpStatus: Int?,
    val failureReason: WebhookAttemptFailure?,
    val durationMs: Long?,
    val startedAt: Instant,
    val completedAt: Instant?,
)

@Schema(description = "One fictional event and its delivery evidence. HTTP_ACCEPTED is not proof of consumer side effects.")
data class WebhookTestRunResponse(
    val id: UUID,
    val endpointId: UUID,
    val scenario: String,
    val status: WebhookTestRunStatus,
    val createdAt: Instant,
    val completedAt: Instant?,
    val event: WebhookEventEnvelope,
    val attempt: TestRunAttemptResponse?,
)
