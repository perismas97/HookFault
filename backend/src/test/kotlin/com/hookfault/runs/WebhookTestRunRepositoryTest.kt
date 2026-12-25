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
        assertThat(pending.attempts).isEmpty()
        assertThat(pending.plannedDeliveries).isEqualTo(1)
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
        assertThat(runs.findById(id)?.attempts).isEmpty()
    }

    @Test
    @Transactional
    fun readsAllPlannedAttemptsInNumberOrderWithoutChangingTheFirstAttemptAlias() {
        val id = UUID.randomUUID()
        val endpoint = endpoint()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event, WebhookTestScenario.DUPLICATE_DELIVERY)
        val third = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 3)
        val first = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 1)
        attempts.complete(first.id, 10, 204, null)
        val second = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 2)
        attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 4)
        val result = checkNotNull(runs.findById(id))
        assertThat(result.plannedDeliveries).isEqualTo(3)
        assertThat(result.scenario).isEqualTo("DUPLICATE_DELIVERY")
        assertThat(result.attempts.map { it.id }).containsExactly(first.id, second.id, third.id)
        assertThat(result.attempts.map { it.attemptNumber }).containsExactly(1, 2, 3)
        assertThat(result.attempt).isEqualTo(result.attempts.first())
        assertThat(result.status).isEqualTo(WebhookTestRunStatus.IN_PROGRESS)
    }

    @Test
    @Transactional
    fun doesNotInventAttemptNumberOneWhenOnlyALaterAttemptExists() {
        val id = UUID.randomUUID()
        val endpoint = endpoint()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event, WebhookTestScenario.DUPLICATE_DELIVERY)
        attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 2)
        val result = checkNotNull(runs.findById(id))
        assertThat(result.attempt).isNull()
        assertThat(result.attempts.map { it.attemptNumber }).containsExactly(2)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "status = 'UNKNOWN'", "scenario = 'DUPLICATE'", "completed_at = CURRENT_TIMESTAMP",
        "status = 'HTTP_ACCEPTED'", "event_body = ''::bytea", "event_body = repeat('x', 16385)::bytea",
        "endpoint_id = NULL", "event_id = NULL",
        "planned_deliveries = 0", "planned_deliveries = 3", "planned_deliveries = 999999",
        "scenario = 'DUPLICATE_DELIVERY'", "scenario = 'DUPLICATE_DELIVERY', planned_deliveries = 2",
        "planned_deliveries = NULL",
        "scenario = 'INVALID_SIGNATURE', planned_deliveries = 2",
        "scenario = 'INVALID_SIGNATURE', planned_deliveries = 3",
        "max_attempts = 0", "max_attempts = 4", "max_attempts = NULL",
        "scenario = 'TRANSIENT_FAILURE'", "scenario = 'TRANSIENT_FAILURE', max_attempts = 2",
        "scenario = 'TRANSIENT_FAILURE', planned_deliveries = 3, max_attempts = 3",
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
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(5)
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

    @Test
    fun upgradesV3AndKeepsAnExistingHappyPathRunAndItsEventBytes() {
        val schema = "duplicate_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val endpoint = UUID.randomUUID()
        val id = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("3").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, ?, ?)", endpoint, "Existing", "http://localhost:8090/webhooks")
            jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, event_id, event_body) values (?, ?, ?, ?)",
                id, endpoint, event.envelope.id, event.bodyBytes())
            jdbc.update("update $schema.webhook_test_runs set status = 'HTTP_ACCEPTED', completed_at = CURRENT_TIMESTAMP where id = ?", id)
            val before = jdbc.queryForMap("select id, endpoint_id, scenario, status, created_at, completed_at, event_id from $schema.webhook_test_runs where id = ?", id)
            val upgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(4)
            assertThat(upgrade.validateWithResult().validationSuccessful).isTrue()
            assertThat(jdbc.queryForMap("select id, endpoint_id, scenario, status, created_at, completed_at, event_id from $schema.webhook_test_runs where id = ?", id)).isEqualTo(before)
            assertThat(jdbc.queryForObject("select planned_deliveries from $schema.webhook_test_runs where id = ?", Int::class.java, id)).isEqualTo(1)
            assertThat(jdbc.queryForObject("select event_body from $schema.webhook_test_runs where id = ?", ByteArray::class.java, id)).isEqualTo(event.bodyBytes())
            assertThat(upgrade.migrate().migrationsExecuted).isZero()
        } finally {
            check(schema.matches(Regex("duplicate_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    @Test
    @Transactional
    fun reconstructsTheInvalidSignatureObservationFromPersistedHttpEvidence() {
        val id = UUID.randomUUID()
        val endpoint = endpoint()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event, WebhookTestScenario.INVALID_SIGNATURE)
        assertThat(runs.findById(id)?.signatureReaction).isEqualTo(InvalidSignatureReaction.PENDING)
        val attempt = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 1)
        attempts.complete(attempt.id, 10, 401, null)
        runs.finish(id, WebhookTestRunStatus.FAILED)
        val result = checkNotNull(runs.findById(id))
        assertThat(result.scenario).isEqualTo("INVALID_SIGNATURE")
        assertThat(result.plannedDeliveries).isEqualTo(1)
        assertThat(result.signatureReaction).isEqualTo(InvalidSignatureReaction.REJECTED_WITH_401)
        assertThat(result.attempts).hasSize(1)
        assertThat(result.attempt?.httpStatus).isEqualTo(401)
        assertThat(jdbc.queryForMap("select * from webhook_test_runs where id = ?", id).keys)
            .doesNotContain("signature", "signature_reaction", "signing_key")
    }

    @Test
    fun upgradesV4WithoutChangingExistingHappyOrDuplicateRuns() {
        val schema = "signature_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val endpoint = UUID.randomUUID()
        val fixtures = listOf(WebhookTestScenario.HAPPY_PATH, WebhookTestScenario.DUPLICATE_DELIVERY).associateWith {
            val id = UUID.randomUUID()
            serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        }
        val columns = "id, endpoint_id, scenario, status, created_at, completed_at, event_id, planned_deliveries"
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("4").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, ?, ?)", endpoint, "Existing", "http://localhost:8090/webhooks")
            for ((scenario, event) in fixtures) {
                jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, scenario, event_id, event_body, planned_deliveries) values (?, ?, ?, ?, ?, ?)",
                    event.envelope.runId, endpoint, scenario.name, event.envelope.id, event.bodyBytes(), scenario.plannedDeliveries)
            }
            val before = jdbc.queryForList("select $columns from $schema.webhook_test_runs order by id")
            val upgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(3)
            assertThat(upgrade.validateWithResult().validationSuccessful).isTrue()
            assertThat(jdbc.queryForList("select $columns from $schema.webhook_test_runs order by id")).isEqualTo(before)
            fixtures.values.forEach { event ->
                assertThat(jdbc.queryForObject("select event_body from $schema.webhook_test_runs where id = ?", ByteArray::class.java, event.envelope.runId))
                    .isEqualTo(event.bodyBytes())
            }
            val id = UUID.randomUUID()
            val invalid = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
            jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, scenario, event_id, event_body) values (?, ?, 'INVALID_SIGNATURE', ?, ?)",
                id, endpoint, invalid.envelope.id, invalid.bodyBytes())
            assertThat(jdbc.queryForMap("select scenario, planned_deliveries from $schema.webhook_test_runs where id = ?", id))
                .containsEntry("scenario", "INVALID_SIGNATURE").containsEntry("planned_deliveries", 1)
            assertThat(upgrade.migrate().migrationsExecuted).isZero()
        } finally {
            check(schema.matches(Regex("signature_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    @Test
    @Transactional
    fun readsRetriesBeyondTheInitialDeliveryAndPreservesTheAttemptLimit() {
        val id = UUID.randomUUID()
        val endpoint = endpoint()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event, WebhookTestScenario.TRANSIENT_FAILURE)
        val pending = checkNotNull(runs.findById(id))
        assertThat(pending.plannedDeliveries).isEqualTo(1)
        assertThat(pending.maxAttempts).isEqualTo(3)
        assertThat(pending.retryOutcome).isEqualTo(TransientRetryOutcome.PENDING)
        for (number in 1..3) {
            val attempt = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, number)
            attempts.complete(attempt.id, 10, if (number < 3) 500 else 204, null)
        }
        attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 4)
        assertThat(runs.findById(id)?.retryOutcome).isEqualTo(TransientRetryOutcome.PENDING)
        runs.finish(id, WebhookTestRunStatus.HTTP_ACCEPTED)
        val result = checkNotNull(runs.findById(id))
        assertThat(result.attempts.map { it.attemptNumber }).containsExactly(1, 2, 3)
        assertThat(result.attempt?.httpStatus).isEqualTo(500)
        assertThat(result.retryOutcome).isEqualTo(TransientRetryOutcome.DELIVERED)
        assertThat(result.signatureReaction).isNull()
    }

    @ParameterizedTest
    @ValueSource(ints = [401, 503])
    @Transactional
    fun reconstructsTheTerminalRetryReasonFromPersistedEvidence(status: Int) {
        val id = UUID.randomUUID()
        val endpoint = endpoint()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event, WebhookTestScenario.TRANSIENT_FAILURE)
        repeat(if (status == 503) 3 else 1) { index ->
            val attempt = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, index + 1)
            attempts.complete(attempt.id, 10, status, null)
        }
        runs.finish(id, WebhookTestRunStatus.FAILED)
        assertThat(runs.findById(id)?.retryOutcome)
            .isEqualTo(if (status == 503) TransientRetryOutcome.EXHAUSTED else TransientRetryOutcome.NON_RETRYABLE)
    }

    @Test
    fun upgradesV5AndBackfillsLimitsWithoutChangingExistingRunsOrBytes() {
        val schema = "retry_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val endpoint = UUID.randomUUID()
        val oldScenarios = listOf(WebhookTestScenario.HAPPY_PATH, WebhookTestScenario.DUPLICATE_DELIVERY, WebhookTestScenario.INVALID_SIGNATURE)
        val fixtures = oldScenarios.associateWith {
            val id = UUID.randomUUID()
            serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        }
        val columns = "id, endpoint_id, scenario, status, created_at, completed_at, event_id, planned_deliveries"
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("5").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, ?, ?)", endpoint, "Existing", "http://localhost:8090/webhooks")
            for ((scenario, event) in fixtures) {
                jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, scenario, event_id, event_body, planned_deliveries) values (?, ?, ?, ?, ?, ?)",
                    event.envelope.runId, endpoint, scenario.name, event.envelope.id, event.bodyBytes(), scenario.plannedDeliveries)
            }
            val before = jdbc.queryForList("select $columns from $schema.webhook_test_runs order by id")
            val upgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(2)
            upgrade.validate()
            assertThat(jdbc.queryForList("select $columns from $schema.webhook_test_runs order by id")).isEqualTo(before)
            for ((scenario, event) in fixtures) {
                assertThat(jdbc.queryForObject("select max_attempts from $schema.webhook_test_runs where id = ?", Int::class.java, event.envelope.runId))
                    .isEqualTo(scenario.plannedDeliveries)
                assertThat(jdbc.queryForObject("select event_body from $schema.webhook_test_runs where id = ?", ByteArray::class.java, event.envelope.runId))
                    .isEqualTo(event.bodyBytes())
            }
            assertThat(upgrade.migrate().migrationsExecuted).isZero()
        } finally {
            check(schema.matches(Regex("retry_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    private fun endpoint(): UUID = endpoints.create(UUID.randomUUID(), "Demo", "http://localhost:8090/webhooks").id
}
