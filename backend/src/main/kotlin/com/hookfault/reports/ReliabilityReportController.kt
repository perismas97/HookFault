package com.hookfault.reports

import com.hookfault.api.ApiErrorResponse
import com.hookfault.runs.InvalidTestRunIdException
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

@RestController
@Tag(name = "Reliability reports", description = "Create versioned evidence snapshots and read them without rerunning checks.")
@ApiResponses(
    ApiResponse(responseCode = "400", description = "Invalid ID or pagination.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ApiResponse(responseCode = "404", description = "Run or report does not exist.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ApiResponse(responseCode = "500", description = "Unexpected server or persistence error.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
)
class ReliabilityReportController(private val service: ReliabilityReportService) {
    @PostMapping("/api/v1/test-runs/{id}/reports", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Generate a reliability report", description = "Captures delivery evidence and, for completed execution, one bounded live receiver inspection. Rule version 3 also compares the final profile version, name, user and event identity for OUT_OF_ORDER. Stores an immutable snapshot without resending. Pending, stopped, unsupported or unavailable evidence stays UNVERIFIED. Existing version 1 and 2 snapshots are read without re-evaluation.")
    @ApiResponse(responseCode = "201", description = "Report stored, including FAIL or UNVERIFIED verdicts.")
    fun generate(@PathVariable("id") value: String): ResponseEntity<ReliabilityReport> {
        val report = service.generate(parse(value, false))
        return ResponseEntity.created(URI("/api/v1/reliability-reports/${report.id}"))
            .cacheControl(CacheControl.noStore()).body(report)
    }

    @GetMapping("/api/v1/reliability-reports/{id}", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Read a stored reliability report", description = "Reads its original snapshot and conclusions without inspecting the receiver, resending deliveries, or applying current policy again.")
    @ApiResponse(responseCode = "200", description = "Immutable stored report.")
    fun get(@PathVariable("id") value: String): ResponseEntity<ReliabilityReport> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(parse(value, true)))

    @GetMapping("/api/v1/test-runs/{id}/reports", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "List a run's stored reports", description = "Metadata only, ordered by generatedAt descending and report ID descending. Offset pages are not a frozen snapshot across concurrent report creation. Never performs receiver inspection.")
    @ApiResponse(responseCode = "200", description = "A bounded page, including empty report history for an existing run.")
    fun list(
        @PathVariable("id") value: String,
        @Parameter(schema = Schema(minimum = "1", maximum = "100", defaultValue = "20"))
        @RequestParam(name = "limit", defaultValue = "20") limit: Int,
        @Parameter(schema = Schema(minimum = "0", defaultValue = "0"))
        @RequestParam(name = "offset", defaultValue = "0") offset: Int,
    ): ResponseEntity<ReliabilityReportListResponse> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(parse(value, false), limit, offset))

    private fun parse(value: String, reportId: Boolean): UUID {
        val id = if (value.length == 36) runCatching { UUID.fromString(value) }.getOrNull() else null
        if (id == null || !id.toString().equals(value, ignoreCase = true)) {
            if (reportId) throw InvalidReportIdException() else throw InvalidTestRunIdException()
        }
        return id
    }
}
