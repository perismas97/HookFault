package com.hookfault.runs

import com.fasterxml.jackson.annotation.JsonInclude
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

internal const val MAX_HISTORY_LIMIT = 100

class InvalidTestRunPaginationException : IllegalArgumentException("Invalid test run pagination")

@Schema(description = "Run metadata only. Inspect the run for its event and complete delivery evidence.")
data class WebhookTestRunSummary(
    val id: UUID,
    val endpointId: UUID,
    val eventId: UUID,
    val scenario: String,
    val status: WebhookTestRunStatus,
    val createdAt: Instant,
    val completedAt: Instant?,
    val plannedDeliveries: Int,
    val maxAttempts: Int,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val executionTimeoutMs: Long? = null,
)

data class WebhookTestRunListResponse(
    val items: List<WebhookTestRunSummary>,
    val limit: Int,
    val offset: Int,
    val hasMore: Boolean,
)

@Schema(description = "A page of persisted attempts, not the complete run result. Inspect the run before drawing conclusions from a partial page.")
data class TestRunAttemptListResponse(
    val runId: UUID,
    val items: List<TestRunAttemptResponse>,
    val limit: Int,
    val offset: Int,
    val hasMore: Boolean,
)
