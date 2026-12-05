package com.hookfault.delivery

import com.hookfault.PostgresTestConfiguration
import com.hookfault.endpoints.WebhookEndpointRepository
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
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@SpringBootTest(webEnvironment = NONE)
@Import(PostgresTestConfiguration::class)
class WebhookDeliveryAttemptRepositoryTest @Autowired constructor(
    private val repository: WebhookDeliveryAttemptRepository,
    private val endpoints: WebhookEndpointRepository,
    private val jdbc: JdbcTemplate,
    private val flyway: Flyway,
) {
    @Test
    @Transactional
    fun roundTripsPendingAndCompletedRecordsWithoutSensitiveColumns() {
        val endpoint = endpoint()
        val started = repository.start(UUID.randomUUID(), endpoint, UUID.randomUUID(), UUID.randomUUID(), 1)
        assertThat(repository.findById(started.id)).isEqualTo(started)
        assertThat(started.outcome).isEqualTo(WebhookAttemptOutcome.IN_PROGRESS)
        assertThat(started.completedAt).isNull()
        assertThat(started.durationMs).isNull()
        assertThat(started.httpStatus).isNull()
        assertThat(started.failureReason).isNull()

        val completed = repository.complete(started.id, 123, 500, null)
        assertThat(completed.outcome).isEqualTo(WebhookAttemptOutcome.HTTP_RESPONSE)
        assertThat(completed.durationMs).isEqualTo(123)
        assertThat(completed.httpStatus).isEqualTo(500)
        assertThat(completed.completedAt).isNotNull()
        assertThat(repository.findById(started.id)).isEqualTo(completed)
        assertThat(jdbc.queryForMap("select * from webhook_delivery_attempts where id = ?", started.id).keys)
            .containsExactlyInAnyOrder(
                "id", "endpoint_id", "run_id", "event_id", "attempt_number", "started_at", "completed_at",
                "duration_ms", "outcome", "http_status", "failure_reason",
            )
        assertThatThrownBy { repository.complete(started.id, 999, 200, null) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(repository.findById(started.id)).isEqualTo(completed)
    }

    @Test
    @Transactional
    fun storesFailuresWithAndWithoutHeadersAndSupportsLargeDurations() {
        val endpoint = endpoint()
        for (status in listOf(null, 200)) {
            val started = repository.start(UUID.randomUUID(), endpoint, UUID.randomUUID(), UUID.randomUUID(), 1)
            val completed = repository.complete(started.id, Int.MAX_VALUE.toLong() + 1, status, WebhookAttemptFailure.TIMEOUT)
            assertThat(completed.outcome).isEqualTo(WebhookAttemptOutcome.FAILED)
            assertThat(completed.httpStatus).isEqualTo(status)
            assertThat(completed.failureReason).isEqualTo(WebhookAttemptFailure.TIMEOUT)
            assertThat(completed.durationMs).isEqualTo(Int.MAX_VALUE.toLong() + 1)
        }
    }

    @Test
    @Transactional
    fun isolatesAttemptNumbersByRunEventAndEndpoint() {
        val endpoint = endpoint()
        val run = UUID.randomUUID()
        val event = UUID.randomUUID()
        repository.start(UUID.randomUUID(), endpoint, run, event, 1)
        repository.start(UUID.randomUUID(), endpoint, run, event, 2)
        repository.start(UUID.randomUUID(), endpoint(), run, event, 1)
        repository.start(UUID.randomUUID(), endpoint, UUID.randomUUID(), event, 1)
        repository.start(UUID.randomUUID(), endpoint, run, UUID.randomUUID(), 1)
        assertThatThrownBy { repository.start(UUID.randomUUID(), endpoint, run, event, 1) }
            .isInstanceOf(DuplicateKeyException::class.java)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -1])
    @Transactional
    fun enforcesPositiveAttemptNumbersInTheDatabase(number: Int) {
        val endpoint = endpoint()
        assertThatThrownBy { repository.start(UUID.randomUUID(), endpoint, UUID.randomUUID(), UUID.randomUUID(), number) }
            .isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    @Transactional
    fun rejectsMissingEndpointReferences() {
        assertThatThrownBy {
            repository.start(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1)
        }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "outcome = 'UNKNOWN'",
        "failure_reason = 'raw exception text'",
        "http_status = 99",
        "http_status = 1000",
        "outcome = 'HTTP_RESPONSE', completed_at = CURRENT_TIMESTAMP, duration_ms = 0",
        "outcome = 'HTTP_RESPONSE', completed_at = CURRENT_TIMESTAMP, http_status = 200",
        "outcome = 'HTTP_RESPONSE', completed_at = CURRENT_TIMESTAMP, duration_ms = -1, http_status = 200",
        "outcome = 'FAILED', completed_at = CURRENT_TIMESTAMP, duration_ms = 0",
        "outcome = 'FAILED', duration_ms = 0, failure_reason = 'TIMEOUT'",
        "outcome = 'HTTP_RESPONSE', completed_at = CURRENT_TIMESTAMP, duration_ms = 0, http_status = 200, failure_reason = 'TIMEOUT'",
        "http_status = 200",
        "duration_ms = 0",
        "completed_at = CURRENT_TIMESTAMP",
    ])
    @Transactional
    fun rejectsInconsistentRecordsEvenWhenBypassingTheRepository(assignment: String) {
        val started = repository.start(UUID.randomUUID(), endpoint(), UUID.randomUUID(), UUID.randomUUID(), 1)
        assertThatThrownBy {
            // Assignments are fixed test fixtures, not user input.
            jdbc.update("update webhook_delivery_attempts set $assignment where id = ?", started.id)
        }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    @Transactional
    fun missingAttemptsAreNotFabricated() {
        val id = UUID.randomUUID()
        assertThat(repository.findById(id)).isNull()
        assertThatThrownBy { repository.complete(id, 0, 200, null) }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun upgradesAnExistingV1SchemaAndPreservesEndpointData() {
        val schema = "attempt_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val id = UUID.randomUUID()
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("1").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, ?, ?)",
                id, "Existing receiver", "http://localhost:8090/webhooks")
            val before = jdbc.queryForMap("select * from $schema.webhook_endpoints where id = ?", id)
            val upgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(4)
            assertThat(upgrade.validateWithResult().validationSuccessful).isTrue()
            assertThat(jdbc.queryForMap("select * from $schema.webhook_endpoints where id = ?", id)).isEqualTo(before)
            assertThat(jdbc.queryForObject("select count(*) from $schema.webhook_delivery_attempts", Long::class.java)).isZero()
            assertThat(upgrade.migrate().migrationsExecuted).isZero()
            assertThat(flyway.validateWithResult().validationSuccessful).isTrue()
        } finally {
            check(schema.matches(Regex("attempt_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    private fun endpoint(): UUID = endpoints.create(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks").id
}
