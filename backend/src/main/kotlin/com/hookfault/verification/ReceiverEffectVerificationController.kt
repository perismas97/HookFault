package com.hookfault.verification

import com.hookfault.api.ApiErrorResponse
import com.hookfault.runs.InvalidTestRunIdException
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@Tag(name = "Receiver effects", description = "Explicit live inspection of a completed run's receiver effects.")
class ReceiverEffectVerificationController(private val service: ReceiverEffectVerificationService) {
    @PostMapping("/api/v1/test-runs/{id}/verify-effects", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Verify live receiver effects", description = "Makes one bounded GET to the registered receiver's demo inspection path. Does not send another webhook, change run/attempt evidence, or save a report. MATCH/MISMATCH concern observed counters only, not a security verdict. Existing history and detail GET routes do not perform this inspection.")
    @ApiResponse(responseCode = "200", description = "Live counters match, differ, or cannot be verified.")
    @ApiResponse(responseCode = "400", description = "Invalid run UUID.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))])
    @ApiResponse(responseCode = "404", description = "Run does not exist.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))])
    @ApiResponse(responseCode = "500", description = "Unexpected server or database failure.", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ApiErrorResponse::class))])
    fun verify(
        @Parameter(description = "Canonical run UUID.", schema = Schema(type = "string", format = "uuid"))
        @PathVariable("id") value: String,
    ): ResponseEntity<ReceiverEffectVerification> {
        val id = if (value.length == 36) runCatching { UUID.fromString(value) }.getOrNull() else null
        if (id == null || !id.toString().equals(value, ignoreCase = true)) throw InvalidTestRunIdException()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.verify(id))
    }
}
