package com.hookfault.reports

import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.runs.WebhookTestRunRepository
import com.hookfault.verification.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mockito
import java.util.UUID

class OutOfOrderEvidenceTest {
    private var run = outOfOrderReportRun()
    private val endpoint = WebhookEndpoint(run.endpointId, "Demo", "http://localhost:8090/webhooks", reportTime)
    private val runs = Mockito.mock(WebhookTestRunRepository::class.java) { run }
    private val endpoints = Mockito.mock(WebhookEndpointService::class.java) { endpoint }
    private val receiver = Mockito.mock(ReceiverInspectionClient::class.java)
    private val verification = ReceiverEffectVerificationService(runs, endpoints, receiver)
    private val policy = ReliabilityReportPolicy()

    private fun observed(version: Int = 2, mode: ObservedReceiverMode = ObservedReceiverMode.SAFE): ObservedReceiverEffects {
        val event = run.events!!.single { it.payload.version == version }
        return ObservedReceiverEffects(run.id, mode, 2, 0,
            listOf(ReceiverProfileState(event.payload.userId, version, event.payload.displayName, event.id)))
    }

    private fun inspect(actual: ObservedReceiverEffects): ReliabilityReportContent {
        Mockito.`when`(receiver.inspect(endpoint.url, run.id)).thenReturn(ReceiverInspectionResult.Observed(actual, 200))
        return policy.evaluate(run, verification.verify(run.id))
    }

    @ParameterizedTest
    @EnumSource(ObservedReceiverMode::class)
    fun comparesTheLatestProfileStateInsteadOfTheModeLabel(mode: ObservedReceiverMode) {
        val content = inspect(observed(mode = mode))
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.PASS)
        assertThat(content.effects.reason).isEqualTo(EffectVerificationReason.PROFILE_STATE_MATCH)
        assertThat(content.delivery.events!!.map { it.version }).containsExactly(2, 1)
        assertThat(content.delivery.events!!.map { it.eventId }).containsExactlyElementsOf(run.attempts.map { it.eventId })
    }

    @Test
    fun acceptedDeliveriesWithMatchingCountersStillFailIfTheOldProfileWins() {
        val content = inspect(observed(1, ObservedReceiverMode.BROKEN))
        assertThat(content.checks.map { it.verdict }).containsExactly(ReportVerdict.PASS, ReportVerdict.FAIL)
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.FAIL)
        assertThat(content.effects.reason).isEqualTo(EffectVerificationReason.UNEXPECTED_PROFILE_STATE)
        assertThat(content.effects.expected!!.profiles!!.single().version).isEqualTo(2)
        assertThat(content.effects.observed!!.profiles!!.single().version).isEqualTo(1)
    }

    @Test
    fun profileIdentityNameAndEventIdentityMustAllMatch() {
        val actual = observed()
        val profile = actual.profiles!!.single()
        listOf(profile.copy(userId = UUID.randomUUID()), profile.copy(displayName = "Wrong demo profile"),
            profile.copy(eventId = UUID.randomUUID())).forEach {
            assertThat(reportVerdict(inspect(actual.copy(profiles = listOf(it))).checks)).isEqualTo(ReportVerdict.FAIL)
        }
        assertThat(reportVerdict(inspect(actual.copy(profiles = emptyList())).checks)).isEqualTo(ReportVerdict.FAIL)
        assertThat(reportVerdict(inspect(actual.copy(profiles = listOf(profile, profile.copy(userId = UUID.randomUUID())))).checks)).isEqualTo(ReportVerdict.FAIL)
    }

    @Test
    fun aLegacyReceiverWithoutProfileInspectionIsUnverifiedNotInferredToHaveNoState() {
        val content = inspect(observed().copy(profiles = null))
        assertThat(reportVerdict(content.checks)).isEqualTo(ReportVerdict.UNVERIFIED)
        assertThat(content.effects.reason).isEqualTo(EffectVerificationReason.UNSUPPORTED_RECEIVER)
        assertThat(content.effects.observed).isNull()
    }

    @Test
    fun rejectsMissingReorderedOrUnrelatedStoredEventsBeforeAnyInspection() {
        val original = run
        val events = run.events!!
        listOf(run.copy(events = null), run.copy(events = events.reversed()), run.copy(events = listOf(events[0], events[0])),
            run.copy(events = listOf(events[0], events[1].copy(payload = events[1].payload.copy(userId = UUID.randomUUID()))))).forEach {
            run = it
            val effects = verification.verify(run.id)
            assertThat(effects.reason).isEqualTo(EffectVerificationReason.INCONSISTENT_RUN_EVIDENCE)
            assertThat(reportVerdict(policy.evaluate(run, effects).checks)).isEqualTo(ReportVerdict.UNVERIFIED)
        }
        Mockito.verifyNoInteractions(receiver, endpoints)
        run = original
    }

    @Test
    fun twoSuccessfulHttpResponsesNeedTheCorrectEventToAttemptMapping() {
        val effects = inspect(observed()).effects
        val wrong = run.copy(attempts = listOf(run.attempts[0], run.attempts[1].copy(eventId = run.event.id)))
        assertThat(policy.evaluate(wrong, effects).checks.first().verdict).isEqualTo(ReportVerdict.UNVERIFIED)
        assertThat(policy.evaluate(run.copy(attempts = run.attempts.take(1)), effects).checks.first().verdict).isEqualTo(ReportVerdict.UNVERIFIED)
    }
}
