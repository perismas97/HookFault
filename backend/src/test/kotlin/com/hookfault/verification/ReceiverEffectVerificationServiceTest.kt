package com.hookfault.verification

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.DemoUserCreatedPayload
import com.hookfault.events.WebhookEventEnvelope
import com.hookfault.events.WebhookEventType
import com.hookfault.runs.TestRunAttemptResponse
import com.hookfault.runs.WebhookTestRunNotFoundException
import com.hookfault.runs.WebhookTestRunRepository
import com.hookfault.runs.WebhookTestRunResponse
import com.hookfault.runs.WebhookTestRunStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import java.time.Instant
import java.util.UUID

class ReceiverEffectVerificationServiceTest {
    private val id = UUID.randomUUID()
    private val endpoint = WebhookEndpoint(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks?token=private-marker", Instant.now())
    private val attempt = TestRunAttemptResponse(UUID.randomUUID(), 1, WebhookAttemptOutcome.HTTP_RESPONSE, 204, null, 10, Instant.now(), Instant.now())
    private var run = WebhookTestRunResponse(id, endpoint.id, "HAPPY_PATH", WebhookTestRunStatus.HTTP_ACCEPTED,
        Instant.now(), Instant.now(), WebhookEventEnvelope(1, UUID.randomUUID(), WebhookEventType.DEMO_USER_CREATED, Instant.now(), id,
            DemoUserCreatedPayload(UUID.randomUUID(), "Demo user")), attempt)
    private val runs = Mockito.mock(WebhookTestRunRepository::class.java) { run }
    private val endpoints = Mockito.mock(WebhookEndpointService::class.java) { endpoint }
    private val receiver = Mockito.mock(ReceiverInspectionClient::class.java)
    private val service = ReceiverEffectVerificationService(runs, endpoints, receiver)

    private fun observe(processed: Long, notifications: Long, mode: ObservedReceiverMode = ObservedReceiverMode.SAFE) {
        Mockito.`when`(receiver.inspect(endpoint.url, id)).thenReturn(
            ReceiverInspectionResult.Observed(ObservedReceiverEffects(id, mode, processed, notifications), 200))
    }

    @ParameterizedTest
    @EnumSource(ObservedReceiverMode::class)
    fun judgesCountersInsteadOfAssumingTheModeIsCorrectOrBroken(mode: ObservedReceiverMode) {
        observe(1, 1, mode)
        val result = service.verify(id)
        assertThat(result.status).isEqualTo(EffectVerificationStatus.MATCH)
        assertThat(result.observed?.mode).isEqualTo(mode)
        assertThat(result.expected).isEqualTo(ExpectedReceiverEffects(1, 1))
        assertThat(result.inspectionHttpStatus).isEqualTo(200)
        Mockito.verify(runs).findById(id)
        Mockito.verifyNoMoreInteractions(runs)
    }

    @Test
    fun repeatedEffectsAreAMismatchEvenWhenAllDeliveriesWereAccepted() {
        run = run.copy(scenario = "DUPLICATE_DELIVERY", plannedDeliveries = 3, maxAttempts = 3)
        observe(3, 3, ObservedReceiverMode.BROKEN)
        val result = service.verify(id)
        assertThat(result.runStatus).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
        assertThat(result.status).isEqualTo(EffectVerificationStatus.MISMATCH)
        assertThat(result.reason).isEqualTo(EffectVerificationReason.UNEXPECTED_COUNTS)
    }

    @Test
    fun anObservedEffectCanMatchEvenAfterASenderTimeout() {
        val timedOut = attempt.copy(outcome = WebhookAttemptOutcome.FAILED, httpStatus = null, failureReason = WebhookAttemptFailure.TIMEOUT)
        run = run.copy(status = WebhookTestRunStatus.FAILED, attempt = timedOut, attempts = listOf(timedOut))
        observe(1, 1)
        val result = service.verify(id)
        assertThat(result.status).isEqualTo(EffectVerificationStatus.MATCH)
        assertThat(result.runStatus).isEqualTo(WebhookTestRunStatus.FAILED)
    }

    @Test
    fun invalidSignatureEffectsAreComparedToZeroWithoutClaimingASecurityVerdict() {
        run = run.copy(scenario = "INVALID_SIGNATURE", status = WebhookTestRunStatus.FAILED)
        observe(0, 0)
        assertThat(service.verify(id).status).isEqualTo(EffectVerificationStatus.MATCH)
        observe(1, 1)
        assertThat(service.verify(id).status).isEqualTo(EffectVerificationStatus.MISMATCH)
    }

    @ParameterizedTest
    @ValueSource(longs = [0, 2, Long.MAX_VALUE])
    fun bothCountersMustMatchTheScenarioTarget(count: Long) {
        observe(1, count)
        assertThat(service.verify(id).status).isEqualTo(EffectVerificationStatus.MISMATCH)
        observe(count, 1)
        assertThat(service.verify(id).status).isEqualTo(EffectVerificationStatus.MISMATCH)
    }

    @ParameterizedTest
    @ValueSource(strings = ["TIMEOUT", "NETWORK_ERROR", "RESPONSE_TOO_LARGE", "UNSUPPORTED_RECEIVER", "INVALID_RESPONSE", "HTTP_ERROR", "DESTINATION_NOT_ALLOWED"])
    fun unavailableInspectionIsNeverInferredToBeZeroEffects(reason: String) {
        val value = EffectVerificationReason.valueOf(reason)
        Mockito.`when`(receiver.inspect(endpoint.url, id)).thenReturn(ReceiverInspectionResult.Unavailable(value))
        val result = service.verify(id)
        assertThat(result.status).isEqualTo(EffectVerificationStatus.UNVERIFIED)
        assertThat(result.reason).isEqualTo(value)
        assertThat(result.observed).isNull()
    }

    @Test
    fun unfinishedRunsAndAttemptsAreUnverifiedWithoutContactingTheReceiver() {
        run = run.copy(status = WebhookTestRunStatus.IN_PROGRESS, completedAt = null)
        assertThat(service.verify(id).reason).isEqualTo(EffectVerificationReason.RUN_IN_PROGRESS)
        run = run.copy(status = WebhookTestRunStatus.HTTP_ACCEPTED, attempts = listOf(attempt.copy(outcome = WebhookAttemptOutcome.IN_PROGRESS)))
        assertThat(service.verify(id).reason).isEqualTo(EffectVerificationReason.RUN_IN_PROGRESS)
        Mockito.verifyNoInteractions(endpoints, receiver)
    }

    @Test
    fun missingEvidenceAndUnsupportedScenariosAreUnverifiedWithoutInspection() {
        run = run.copy(attempt = null, attempts = emptyList())
        assertThat(service.verify(id).reason).isEqualTo(EffectVerificationReason.NO_DELIVERY_EVIDENCE)
        run = run.copy(scenario = "UNKNOWN")
        assertThat(service.verify(id).reason).isEqualTo(EffectVerificationReason.UNSUPPORTED_SCENARIO)
        assertThat(service.verify(id).expected).isNull()
        Mockito.verifyNoInteractions(endpoints, receiver)
    }

    @Test
    fun missingRunsAre404CandidatesAndDoNotTriggerNetworkCalls() {
        Mockito.`when`(runs.findById(id)).thenReturn(null)
        assertThatThrownBy { service.verify(id) }.isInstanceOf(WebhookTestRunNotFoundException::class.java)
        Mockito.verifyNoInteractions(endpoints, receiver)
    }

    @ParameterizedTest
    @EnumSource(value = WebhookTestRunStatus::class, names = ["TIMED_OUT", "INTERRUPTED"])
    fun stoppedRunsDoNotTurnMissingOrLateEffectsIntoConsumerFailures(status: WebhookTestRunStatus) {
        run = run.copy(status = status)
        val result = service.verify(id)
        assertThat(result.status).isEqualTo(EffectVerificationStatus.UNVERIFIED)
        assertThat(result.reason).isEqualTo(EffectVerificationReason.EXECUTION_NOT_COMPLETED)
        assertThat(result.observed).isNull()
        Mockito.verifyNoInteractions(endpoints, receiver)
    }
}
