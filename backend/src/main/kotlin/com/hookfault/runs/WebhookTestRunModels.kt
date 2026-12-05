package com.hookfault.runs

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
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
    @field:Schema(description = "HAPPY_PATH sends once; DUPLICATE_DELIVERY sends three times; INVALID_SIGNATURE sends once with a corrupted HMAC.", defaultValue = "HAPPY_PATH")
    val scenario: WebhookTestScenario = WebhookTestScenario.HAPPY_PATH,
) {
    @JsonAnySetter
    @Suppress("UNUSED_PARAMETER")
    fun rejectUnexpectedField(name: String, value: JsonNode?) {
        throw IllegalArgumentException("Unexpected test run field")
    }
}

enum class WebhookTestScenario(val plannedDeliveries: Int) {
    HAPPY_PATH(1),
    DUPLICATE_DELIVERY(3),
    INVALID_SIGNATURE(1);

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun fromJson(value: JsonNode): WebhookTestScenario {
            require(value.isTextual) { "Scenario must be a supported string" }
            return entries.firstOrNull { it.name == value.asString() }
                ?: throw IllegalArgumentException("Unsupported scenario")
        }
    }
}

enum class WebhookTestRunStatus {
    IN_PROGRESS,
    HTTP_ACCEPTED,
    FAILED,
}

enum class InvalidSignatureReaction {
    PENDING,
    REJECTED_WITH_401,
    ACCEPTED_WITH_2XX,
    OTHER_HTTP_RESPONSE,
    DELIVERY_FAILURE,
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
    @field:Schema(description = "Attempt number one, retained for compatibility. Use attempts for all planned deliveries.")
    val attempt: TestRunAttemptResponse?,
    val plannedDeliveries: Int = 1,
    val attempts: List<TestRunAttemptResponse> = listOfNotNull(attempt),
) {
    @get:Schema(description = "HTTP evidence for INVALID_SIGNATURE only; null for other scenarios. A complete 401 response is not proof of its cause or absence of consumer side effects.")
    val signatureReaction: InvalidSignatureReaction?
        get() {
            if (scenario != WebhookTestScenario.INVALID_SIGNATURE.name) return null
            val first = attempt ?: return InvalidSignatureReaction.PENDING
            return when {
                first.outcome == WebhookAttemptOutcome.IN_PROGRESS -> InvalidSignatureReaction.PENDING
                first.outcome != WebhookAttemptOutcome.HTTP_RESPONSE -> InvalidSignatureReaction.DELIVERY_FAILURE
                first.httpStatus == 401 -> InvalidSignatureReaction.REJECTED_WITH_401
                first.httpStatus in 200..299 -> InvalidSignatureReaction.ACCEPTED_WITH_2XX
                else -> InvalidSignatureReaction.OTHER_HTTP_RESPONSE
            }
        }
}
