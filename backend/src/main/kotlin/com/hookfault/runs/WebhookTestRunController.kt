package com.hookfault.runs

import com.hookfault.api.ApiErrorResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

@RestController
@RequestMapping("/api/v1/test-runs", produces = [MediaType.APPLICATION_JSON_VALUE])
@Tag(name = "Test runs", description = "Execute and inspect bounded webhook scenarios.")
@ApiResponses(
    ApiResponse(responseCode = "400", description = "Invalid input, run ID, pagination, or disallowed stored destination.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ApiResponse(responseCode = "404", description = "Endpoint or run does not exist.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ApiResponse(responseCode = "405", description = "Unsupported method.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ApiResponse(responseCode = "406", description = "Unsupported response format.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ApiResponse(responseCode = "413", description = "Request body exceeds 16,384 bytes.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ApiResponse(responseCode = "500", description = "Unexpected server or persistence failure; no automatic resend.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))]),
)
class WebhookTestRunController(private val service: WebhookTestRunService) {
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Execute a webhook test run", description = "HAPPY_PATH sends once; DUPLICATE_DELIVERY sends the same event three times; INVALID_SIGNATURE sends once with a corrupted HMAC; OUT_OF_ORDER delivers distinct profile updates version 2 then 1 for the same fictional user. Only TRANSIENT_FAILURE retries, up to three total attempts with 500 ms and 1 s waits, for HTTP 408/429/500/502/503/504, TIMEOUT or NETWORK_ERROR. All event bytes are committed before sending. Execution is admission limited per backend process, with one monotonic budget (defaults: 4 active runs, 20 s). Stopped runs retain evidence as TIMED_OUT or INTERRUPTED. HTTP_ACCEPTED describes delivery, not correct consumer effects.")
    @ApiResponse(responseCode = "201", description = "Run created, including runs whose delivery failed.", headers = [Header(name = "Location", description = "Relative URL for this run.", schema = Schema(type = "string"))])
    @ApiResponse(responseCode = "415", description = "Send application/json.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))])
    @ApiResponse(responseCode = "503", description = "No demo signing key configured.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))])
    @ApiResponse(responseCode = "429", description = "All local run slots are busy; no run was created.", headers = [Header(name = "Retry-After", schema = Schema(type = "integer"))], content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))])
    @ApiResponse(responseCode = "408", description = "Execution budget expired before run creation.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))])
    fun execute(@Valid @RequestBody request: ExecuteWebhookTestRunRequest): ResponseEntity<WebhookTestRunResponse> {
        val run = service.execute(UUID.fromString(request.endpointId), request.scenario)
        return ResponseEntity.created(URI("/api/v1/test-runs/${run.id}")).cacheControl(CacheControl.noStore()).body(run)
    }

    @GetMapping
    @Operation(summary = "List test run history", description = "Run metadata, newest first by createdAt descending and ID descending. Does not read event bodies or send webhooks. Offset pagination is not a snapshot across concurrent run creation.")
    @ApiResponse(responseCode = "200", description = "A bounded page, including empty history.")
    fun list(
        @Parameter(description = "Maximum runs per page.", schema = Schema(minimum = "1", maximum = "100", defaultValue = "20"))
        @RequestParam(name = "limit", defaultValue = "20") limit: Int,
        @Parameter(description = "Number of runs to skip.", schema = Schema(minimum = "0", defaultValue = "0"))
        @RequestParam(name = "offset", defaultValue = "0") offset: Int,
    ): ResponseEntity<WebhookTestRunListResponse> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(limit, offset))

    @GetMapping("/{id}/attempts")
    @Operation(summary = "List a run's delivery attempts", description = "Recorded attempts matching this run's event, endpoint, and persisted cap, ordered by attemptNumber ascending. Includes unfinished attempts. A partial page is not the final run result. Never sends or resumes deliveries.")
    @ApiResponse(responseCode = "200", description = "A bounded page; an existing run without attempts returns an empty items array.")
    fun listAttempts(
        @Parameter(description = "Canonical run UUID.", schema = Schema(type = "string", format = "uuid"))
        @PathVariable("id") value: String,
        @Parameter(description = "Maximum attempts per page.", schema = Schema(minimum = "1", maximum = "100", defaultValue = "20"))
        @RequestParam(name = "limit", defaultValue = "20") limit: Int,
        @Parameter(description = "Number of attempts to skip.", schema = Schema(minimum = "0", defaultValue = "0"))
        @RequestParam(name = "offset", defaultValue = "0") offset: Int,
    ): ResponseEntity<TestRunAttemptListResponse> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.listAttempts(parseId(value), limit, offset))

    @GetMapping("/{id}")
    @Operation(summary = "Inspect a test run", description = "Reads the persisted event and delivery evidence without resending it.")
    @ApiResponse(responseCode = "200", description = "Stored run, including an unfinished run.")
    fun get(
        @Parameter(description = "Canonical run UUID.", schema = Schema(type = "string", format = "uuid"))
        @PathVariable("id") value: String,
    ): ResponseEntity<WebhookTestRunResponse> {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(parseId(value)))
    }

    private fun parseId(value: String): UUID {
        val id = if (value.length == 36) runCatching { UUID.fromString(value) }.getOrNull() else null
        if (id == null || !id.toString().equals(value, ignoreCase = true)) throw InvalidTestRunIdException()
        return id
    }
}
