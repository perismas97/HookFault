package com.hookfault.events

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.util.UUID

class WebhookEventFactory(private val clock: Clock) {
    fun userCreated(runId: UUID, userId: UUID): WebhookEventEnvelope = WebhookEventEnvelope(
        schemaVersion = WEBHOOK_EVENT_SCHEMA_VERSION,
        id = UUID.randomUUID(),
        type = WebhookEventType.DEMO_USER_CREATED,
        occurredAt = clock.instant(),
        runId = runId,
        payload = DemoUserPayload(userId, "Demo user"),
    )

    fun profileUpdated(runId: UUID, userId: UUID, version: Int, displayName: String): WebhookEventEnvelope = WebhookEventEnvelope(
        WEBHOOK_EVENT_SCHEMA_VERSION, UUID.randomUUID(), WebhookEventType.DEMO_USER_PROFILE_UPDATED,
        clock.instant(), runId, DemoUserPayload(userId, displayName, version),
    )
}

@Configuration(proxyBeanMethods = false)
class WebhookEventConfiguration {
    @Bean
    fun webhookEventFactory(): WebhookEventFactory = WebhookEventFactory(Clock.systemUTC())
}
