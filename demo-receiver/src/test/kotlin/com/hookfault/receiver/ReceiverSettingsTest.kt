package com.hookfault.receiver

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.env.MockEnvironment

internal class ReceiverSettingsTest {
    @Test
    fun defaultsToSafeWithoutAnyConfiguration() {
        assertThat(ReceiverSettings(MockEnvironment()).mode).isEqualTo(ReceiverMode.SAFE)
    }

    @ParameterizedTest
    @EnumSource(ReceiverMode::class)
    fun selectsOnlyKnownModesAndFixedTableNames(mode: ReceiverMode) {
        val selected = ReceiverSettings(MockEnvironment().withProperty("hookfault.receiver.mode", mode.name)).mode
        assertThat(selected).isEqualTo(mode)
        val prefix = if (mode == ReceiverMode.SAFE) "" else "broken_"
        assertThat(selected.processedEventsTable).isEqualTo("hookfault_receiver.${prefix}processed_events")
        assertThat(selected.notificationsTable).isEqualTo("hookfault_receiver.${prefix}welcome_notifications")
        assertThat(selected.faultsTable).isEqualTo("hookfault_receiver.${prefix}receiver_faults")
        assertThat(ReceiverMode.SAFE.lockNamespace).isNotEqualTo(ReceiverMode.BROKEN.lockNamespace)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "broken", "safe", "AUTO", " BROKEN ", "BROKEN,SAFE", "private-config-marker"])
    fun rejectsInvalidConfigurationWithoutEchoingItsValue(value: String) {
        assertThatThrownBy { ReceiverSettings(MockEnvironment().withProperty("hookfault.receiver.mode", value)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("Receiver mode must be SAFE or BROKEN.")
    }
}
