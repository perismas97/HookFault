package com.hookfault.runs

import com.hookfault.PostgresTestConfiguration
import com.hookfault.delivery.WebhookDeliveryAttemptRepository
import com.hookfault.endpoints.WebhookEndpointRepository
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.NONE
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@SpringBootTest(webEnvironment = NONE)
@Import(PostgresTestConfiguration::class)
class WebhookTestRunRepositoryTest @Autowired constructor(
    private val runs: WebhookTestRunRepository,
    private val endpoints: WebhookEndpointRepository,
    private val attempts: WebhookDeliveryAttemptRepository,
    private val events: WebhookEventFactory,
    private val serializer: WebhookEventSerializer,
    private val jdbc: JdbcTemplate,
) {
    @Test
    @Transactional
    fun storesTheOriginalBytesAndReadsPendingAndFinalAttemptEvidence() {
        val id = UUID.randomUUID()
        val endpoint = endpoint()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event)
        assertThat(jdbc.queryForObject("select event_body from webhook_test_runs where id = ?", ByteArray::class.java, id))
            .isEqualTo(event.bodyBytes())
        val pending = checkNotNull(runs.findById(id))
        assertThat(pending.event).isEqualTo(event.envelope)
        assertThat(pending.status).isEqualTo(WebhookTestRunStatus.IN_PROGRESS)
        assertThat(pending.completedAt).isNull()
        assertThat(pending.attempt).isNull()
        val attempt = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 1)
        assertThat(runs.findById(id)?.attempt?.id).isEqualTo(attempt.id)
        attempts.complete(attempt.id, 10, 204, null)
        runs.finish(id, WebhookTestRunStatus.HTTP_ACCEPTED)
        val result = checkNotNull(runs.findById(id))
        assertThat(result.completedAt).isNotNull()
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.HTTP_ACCEPTED)
        assertThat(result.attempt?.httpStatus).isEqualTo(204)
        assertThatThrownBy { runs.finish(id, WebhookTestRunStatus.FAILED) }.isInstanceOf(IllegalStateException::class.java)
        assertThat(runs.findById(id)).isEqualTo(result)
    }

    @Test
    @Transactional
    fun doesNotMixAttemptsFromAnotherRunEventEndpointOrAttemptNumber() {
        val id = UUID.randomUUID()
        val endpoint = endpoint()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event)
        attempts.start(UUID.randomUUID(), endpoint, UUID.randomUUID(), event.envelope.id, 1)
        attempts.start(UUID.randomUUID(), endpoint, id, UUID.randomUUID(), 1)
        attempts.start(UUID.randomUUID(), endpoint(), id, event.envelope.id, 1)
        attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 2)
        assertThat(runs.findById(id)?.attempt).isNull()
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "status = 'UNKNOWN'", "scenario = 'DUPLICATE'", "completed_at = CURRENT_TIMESTAMP",
        "status = 'HTTP_ACCEPTED'", "event_body = ''::bytea", "event_body = repeat('x', 16385)::bytea",
        "endpoint_id = NULL", "event_id = NULL",
    ])
    @Transactional
    fun databaseRejectsInvalidLifecycleAndEventRecords(assignment: String) {
        val id = UUID.randomUUID()
        runs.create(id, endpoint(), serializer.serialize(events.userCreated(id, UUID.randomUUID())))
        assertThatThrownBy {
            // The assignment is a fixed test fixture, never request input.
            jdbc.update("update webhook_test_runs set $assignment where id = ?", id)
        }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    @Transactional
    fun rejectsMissingEndpointsAndMismatchedRunMetadata() {
        val id = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        assertThatThrownBy { runs.create(UUID.randomUUID(), UUID.randomUUID(), event) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { runs.create(id, UUID.randomUUID(), event) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    @Transactional
    fun detectsCorruptedEventMetadataInsteadOfReturningAnotherRunsEvent() {
        val id = UUID.randomUUID()
        runs.create(id, endpoint(), serializer.serialize(events.userCreated(id, UUID.randomUUID())))
        jdbc.update("update webhook_test_runs set event_id = ? where id = ?", UUID.randomUUID(), id)
        assertThatThrownBy { runs.findById(id) }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun upgradesV2WithoutLosingAnEndpointOrAnEarlierAttempt() {
        val schema = "run_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val endpoint = UUID.randomUUID()
        val attempt = UUID.randomUUID()
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("2").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, ?, ?)", endpoint, "Existing", "http://localhost:8090/webhooks")
            jdbc.update("insert into $schema.webhook_delivery_attempts (id, endpoint_id, run_id, event_id, attempt_number) values (?, ?, ?, ?, 1)",
                attempt, endpoint, UUID.randomUUID(), UUID.randomUUID())
            val before = jdbc.queryForMap("select * from $schema.webhook_delivery_attempts where id = ?", attempt)
            val upgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1)
            assertThat(upgrade.validateWithResult().validationSuccessful).isTrue()
            assertThat(jdbc.queryForMap("select * from $schema.webhook_delivery_attempts where id = ?", attempt)).isEqualTo(before)
            assertThat(jdbc.queryForObject("select count(*) from $schema.webhook_endpoints where id = ?", Long::class.java, endpoint)).isEqualTo(1)
            assertThat(jdbc.queryForObject("select count(*) from $schema.webhook_test_runs", Long::class.java)).isZero()
            assertThat(upgrade.migrate().migrationsExecuted).isZero()
        } finally {
            check(schema.matches(Regex("run_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    private fun endpoint(): UUID = endpoints.create(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks").id
}
