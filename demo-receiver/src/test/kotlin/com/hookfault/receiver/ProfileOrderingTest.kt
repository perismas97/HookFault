package com.hookfault.receiver

import com.hookfault.receiver.events.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

@SpringBootTest
@Import(ReceiverPostgresTestConfiguration::class)
class ProfileOrderingTest @Autowired internal constructor(private val jdbc: JdbcTemplate, private val transactions: TransactionTemplate) {
    private fun settings(mode: ReceiverMode) = ReceiverSettings(MockEnvironment().withProperty("hookfault.receiver.mode", mode.name))
    private fun processor(mode: ReceiverMode): DemoEventProcessor {
        val settings = settings(mode)
        return DemoEventProcessor(jdbc, ReceiverRunTransaction(jdbc, transactions, settings), ReceiverFaultState(jdbc, settings), settings)
    }
    private fun state(mode: ReceiverMode): ReceiverRunState {
        val settings = settings(mode)
        return ReceiverRunState(jdbc, ReceiverRunTransaction(jdbc, transactions, settings), settings)
    }

    @ParameterizedTest
    @EnumSource(ReceiverMode::class)
    internal fun reverseArrivalDiffersOnlyInBusinessOrderingWhileNormalArrivalConverges(mode: ReceiverMode) {
        val run = UUID.randomUUID()
        val user = UUID.randomUUID()
        val latest = DemoProfileUpdated(run, UUID.randomUUID(), user, 2, "Current demo profile")
        val old = DemoProfileUpdated(run, UUID.randomUUID(), user, 1, "Previous demo profile")
        val processor = processor(mode)
        processor.process(latest)
        processor.process(old)
        val snapshot = state(mode).inspect(run)
        assertThat(snapshot.processedEventCount).isEqualTo(2)
        assertThat(snapshot.welcomeNotificationCount).isZero()
        assertThat(snapshot.profiles.single().version).isEqualTo(if (mode == ReceiverMode.SAFE) 2 else 1)
        val otherRun = UUID.randomUUID()
        processor.process(old.copy(runId = otherRun))
        processor.process(latest.copy(runId = otherRun))
        assertThat(state(mode).inspect(otherRun).profiles.single().version).isEqualTo(2)
        state(mode).reset(run)
        assertThat(state(mode).inspect(run).profiles).isEmpty()
        assertThat(state(mode).inspect(otherRun).profiles.single().version).isEqualTo(2)
    }

    @Test
    fun safeConcurrentDuplicatesAndOldUpdatesCannotRegressTheFinalVersion() {
        val run = UUID.randomUUID()
        val user = UUID.randomUUID()
        val events = (1..10).map { DemoProfileUpdated(run, UUID.randomUUID(), user, it, "Demo profile $it") }
        val processor = processor(ReceiverMode.SAFE)
        Executors.newFixedThreadPool(6).use { pool ->
            val futures = (events.reversed() + events).map { event -> pool.submit { processor.process(event) } }
            futures.forEach { it.get(10, SECONDS) }
        }
        val snapshot = state(ReceiverMode.SAFE).inspect(run)
        assertThat(snapshot.processedEventCount).isEqualTo(10)
        assertThat(snapshot.welcomeNotificationCount).isZero()
        assertThat(snapshot.profiles.single()).isEqualTo(ReceiverProfileSnapshot(user, 10, "Demo profile 10", events.last().eventId))
    }

    @Test
    fun identicalRunAndEventIdentitiesRemainIsolatedBetweenModesIncludingReset() {
        val run = UUID.randomUUID()
        val user = UUID.randomUUID()
        val latest = DemoProfileUpdated(run, UUID.randomUUID(), user, 2, "Current demo profile")
        val old = DemoProfileUpdated(run, UUID.randomUUID(), user, 1, "Previous demo profile")
        ReceiverMode.entries.forEach { mode -> processor(mode).apply { process(latest); process(old) } }
        assertThat(state(ReceiverMode.SAFE).inspect(run).profiles.single().version).isEqualTo(2)
        assertThat(state(ReceiverMode.BROKEN).inspect(run).profiles.single().version).isEqualTo(1)
        state(ReceiverMode.BROKEN).reset(run)
        assertThat(state(ReceiverMode.BROKEN).inspect(run).profiles).isEmpty()
        assertThat(state(ReceiverMode.SAFE).inspect(run).profiles.single().version).isEqualTo(2)
    }

    @Test
    fun equalVersionsDoNotReplaceAnAlreadyAppliedSafeProfileAndInspectionIsBounded() {
        val run = UUID.randomUUID()
        val user = UUID.randomUUID()
        val first = DemoProfileUpdated(run, UUID.randomUUID(), user, 2, "First demo profile")
        val processor = processor(ReceiverMode.SAFE)
        processor.process(first)
        processor.process(first.copy(eventId = UUID.randomUUID(), displayName = "Conflicting demo profile"))
        assertThat(state(ReceiverMode.SAFE).inspect(run).profiles.single().displayName).isEqualTo("First demo profile")
        repeat(3) { processor.process(first.copy(eventId = UUID.randomUUID(), userId = UUID.randomUUID())) }
        val snapshot = state(ReceiverMode.SAFE).inspect(run)
        assertThat(snapshot.profiles).hasSize(2)
        assertThat(snapshot.processedEventCount).isEqualTo(5)
    }
}
