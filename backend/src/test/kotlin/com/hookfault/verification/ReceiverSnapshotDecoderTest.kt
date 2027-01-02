package com.hookfault.verification

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

class ReceiverSnapshotDecoderTest {
    private val id = UUID.randomUUID()
    private val decoder = ReceiverSnapshotDecoder(JsonMapper.builder().build())
    private fun body(processed: String = "1", notifications: String = "1", mode: String = "SAFE") =
        """{"runId":"$id","mode":"$mode","processedEventCount":$processed,"welcomeNotificationCount":$notifications}"""

    @ParameterizedTest
    @EnumSource(ObservedReceiverMode::class)
    fun acceptsKnownModesAndExactNonnegativeCounters(mode: ObservedReceiverMode) {
        assertThat(decoder.decode(body("0", Long.MAX_VALUE.toString(), mode.name).toByteArray(), id))
            .isEqualTo(ObservedReceiverEffects(id, mode, 0, Long.MAX_VALUE))
    }

    @ParameterizedTest
    @ValueSource(strings = ["-1", "1.5", "\"1\"", "true", "null", "9223372036854775808"])
    fun rejectsInvalidOrOverflowingCounters(value: String) {
        assertThat(decoder.decode(body(processed = value).toByteArray(), id)).isNull()
        assertThat(decoder.decode(body(notifications = value).toByteArray(), id)).isNull()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "   ", "{}", "[]", "null", "not-json", "{"])
    fun rejectsUnsupportedJsonShapes(value: String) {
        assertThat(decoder.decode(value.toByteArray(), id)).isNull()
    }

    @Test
    fun rejectsOtherRunsUnknownModesDuplicateFieldsTrailingJsonAndExtraFields() {
        val valid = body()
        val invalid = listOf(
            valid.replace(id.toString(), UUID.randomUUID().toString()), body(mode = "UNKNOWN"),
            valid.replace("\"mode\":\"SAFE\",", ""),
            valid.dropLast(1) + ",\"processedEventCount\":1}",
            valid + " {}", valid.dropLast(1) + ",\"extra\":\"private-marker\"}",
        )
        invalid.forEach { assertThat(decoder.decode(it.toByteArray(), id)).isNull() }
    }

    @Test
    fun protocolTwoDistinguishesAnEmptyProfileSetFromUnsupportedInspection() {
        val json = body().dropLast(1) + ",\"profiles\":[]}"
        assertThat(decoder.decode(json.toByteArray(), id, true)?.profiles).isEmpty()
        assertThat(decoder.decode(json.toByteArray(), id)).isNull()
        assertThat(decoder.decode(body().toByteArray(), id, true)).isNull()
        assertThat(decoder.decode(body().toByteArray(), id)?.profiles).isNull()
    }

    @Test
    fun protocolTwoValidatesBoundedProfileStateAndExactIdentities() {
        val user = UUID.randomUUID()
        val event = UUID.randomUUID()
        val profile = """{"userId":"$user","version":2,"displayName":"Current demo profile","eventId":"$event"}"""
        fun snapshot(profiles: String) = (body().dropLast(1) + ",\"profiles\":$profiles}").toByteArray()
        assertThat(decoder.decode(snapshot("[$profile]"), id, true)?.profiles)
            .containsExactly(ReceiverProfileState(user, 2, "Current demo profile", event))
        listOf("null", "{}", "[$profile,$profile]", "[$profile,$profile,$profile]",
            "[${profile.replace("\"version\":2", "\"version\":0")}]",
            "[${profile.replace("\"version\":2", "\"version\":2147483648")}]",
            "[${profile.replace("Current demo profile", "x".repeat(101))}]",
            "[${profile.replace(user.toString(), "1-1-1-1-1")}]",
            "[${profile.dropLast(1)},\"extra\":true}]").forEach {
            assertThat(decoder.decode(snapshot(it), id, true)).describedAs(it).isNull()
        }
    }
}
