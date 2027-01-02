package com.hookfault.events

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class WebhookEventFactoryTest {
    private val instant = Instant.parse("2026-11-06T10:00:00.123456789Z")
    private val factory = WebhookEventFactory(Clock.fixed(instant, ZoneOffset.UTC))

    @Test
    fun profileUpdatesHaveDistinctIdentitiesAndExplicitVersionsWithTheSameSubject() {
        val run = UUID.randomUUID()
        val user = UUID.randomUUID()
        val latest = factory.profileUpdated(run, user, 2, "Current demo profile")
        val older = factory.profileUpdated(run, user, 1, "Previous demo profile")
        assertThat(latest.id).isNotEqualTo(older.id)
        assertThat(latest.type).isEqualTo(WebhookEventType.DEMO_USER_PROFILE_UPDATED)
        assertThat(latest.payload.userId).isEqualTo(older.payload.userId)
        assertThat(latest.payload.version).isEqualTo(2)
        assertThat(older.payload.version).isEqualTo(1)
        val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
        val serialized = WebhookEventSerializer(mapper).serialize(latest)
        assertThat(mapper.readValue(serialized.bodyBytes(), WebhookEventEnvelope::class.java)).isEqualTo(latest)
        assertThat(mapper.readTree(serialized.bodyBytes()).path("payload").path("version").asInt()).isEqualTo(2)
        org.assertj.core.api.Assertions.assertThatThrownBy { factory.profileUpdated(run, user, 0, "Invalid demo profile") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun createsFictionalEventsWithExplicitRunAndSubjectIdentity() {
        val runId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val event = factory.userCreated(runId, userId)
        assertThat(event.schemaVersion).isEqualTo(1)
        assertThat(event.id.version()).isEqualTo(4)
        assertThat(event.runId).isEqualTo(runId)
        assertThat(event.occurredAt).isEqualTo(instant)
        assertThat(event.type).isEqualTo(WebhookEventType.DEMO_USER_CREATED)
        assertThat(event.payload).isEqualTo(DemoUserPayload(userId, "Demo user"))
    }

    @Test
    fun aNewFactoryCallCreatesANewEventRatherThanARetry() {
        val runId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val first = factory.userCreated(runId, userId)
        val second = factory.userCreated(runId, userId)
        assertThat(first.id).isNotEqualTo(second.id)
        assertThat(second.runId).isEqualTo(first.runId)
        assertThat(second.payload).isEqualTo(first.payload)
        assertThat(second.occurredAt).isEqualTo(first.occurredAt)
    }

    @Test
    fun registersTheFactoryAndSerializerWithoutDatabaseOrHttpDependencies() {
        ApplicationContextRunner()
            .withUserConfiguration(WebhookEventConfiguration::class.java, WebhookEventSerializer::class.java)
            .withBean(ObjectMapper::class.java, { JsonMapper.builder().addModule(KotlinModule.Builder().build()).build() })
            .run { context ->
                assertThat(context).hasNotFailed()
                val before = Instant.now()
                val event = context.getBean(WebhookEventFactory::class.java).userCreated(UUID.randomUUID(), UUID.randomUUID())
                assertThat(event.occurredAt).isBetween(before, Instant.now())
                assertThat(context.getBean(WebhookEventSerializer::class.java).serialize(event).size).isLessThan(16 * 1024)
            }
    }
}
