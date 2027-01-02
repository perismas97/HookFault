package com.hookfault.receiver

import com.hookfault.receiver.events.ReceiverFaultState
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

class ReceiverFaultMigrationTest {
    @Test
    fun upgradesV3WithoutChangingEitherModesExistingEffects() {
        PostgreSQLContainer("postgres:16-alpine").use { postgres ->
            postgres.start()
            val dataSource = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            val jdbc = JdbcTemplate(dataSource)
            Flyway.configure().dataSource(dataSource).defaultSchema("hookfault_receiver").target("3").load().migrate()
            val run = UUID.randomUUID()
            val event = UUID.randomUUID()
            val processing = UUID.randomUUID()
            jdbc.update("insert into hookfault_receiver.processed_events (run_id, event_id) values (?, ?)", run, event)
            jdbc.update("insert into hookfault_receiver.broken_processed_events (run_id, event_id, processing_id) values (?, ?, ?)", run, event, processing)
            val safeBefore = jdbc.queryForList("select * from hookfault_receiver.processed_events")
            val brokenBefore = jdbc.queryForList("select * from hookfault_receiver.broken_processed_events")
            val latest = Flyway.configure().dataSource(dataSource).defaultSchema("hookfault_receiver").load()
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(1)
            latest.validate()
            assertThat(jdbc.queryForList("select * from hookfault_receiver.processed_events")).isEqualTo(safeBefore)
            assertThat(jdbc.queryForList("select * from hookfault_receiver.broken_processed_events")).isEqualTo(brokenBefore)
            assertThat(jdbc.queryForObject("select count(*) from hookfault_receiver.user_profiles", Int::class.java)).isZero()
            assertThat(jdbc.queryForObject("select count(*) from hookfault_receiver.broken_user_profiles", Int::class.java)).isZero()
            assertThatThrownBy {
                jdbc.update("insert into hookfault_receiver.user_profiles (run_id, user_id, event_id, version, display_name) values (?, ?, ?, 0, 'Invalid demo')", run, UUID.randomUUID(), event)
            }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThat(latest.migrate().migrationsExecuted).isZero()
        }
    }

    @Test
    fun upgradesV2WithoutChangingSafeRowsOrFaultBudgets() {
        PostgreSQLContainer("postgres:16-alpine").use { postgres ->
            postgres.start()
            val dataSource = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            val jdbc = JdbcTemplate(dataSource)
            Flyway.configure().dataSource(dataSource).defaultSchema("hookfault_receiver").target("2").load().migrate()
            val run = UUID.randomUUID()
            val event = UUID.randomUUID()
            jdbc.update("INSERT INTO hookfault_receiver.processed_events (run_id, event_id) VALUES (?, ?)", run, event)
            jdbc.update("INSERT INTO hookfault_receiver.welcome_notifications (run_id, event_id, user_id) VALUES (?, ?, ?)",
                run, event, UUID.randomUUID())
            jdbc.update("INSERT INTO hookfault_receiver.receiver_faults (run_id, profile, applied_count) VALUES (?, 'TEMPORARY_FAILURE', 2)", run)
            val tables = listOf("processed_events", "welcome_notifications", "receiver_faults")
            val before = tables.associateWith { jdbc.queryForList("SELECT * FROM hookfault_receiver.$it") }
            val latest = Flyway.configure().dataSource(dataSource).defaultSchema("hookfault_receiver").load()
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(2)
            latest.validate()
            tables.forEach { table ->
                assertThat(jdbc.queryForList("SELECT * FROM hookfault_receiver.$table")).isEqualTo(before[table])
                assertThat(jdbc.queryForObject("SELECT count(*) FROM hookfault_receiver.broken_$table", Int::class.java)).isZero()
            }
            repeat(2) {
                val processing = UUID.randomUUID()
                jdbc.update("INSERT INTO hookfault_receiver.broken_processed_events (run_id, event_id, processing_id) VALUES (?, ?, ?)",
                    run, event, processing)
                jdbc.update("INSERT INTO hookfault_receiver.broken_welcome_notifications (run_id, event_id, processing_id, user_id) VALUES (?, ?, ?, ?)",
                    run, event, processing, UUID.randomUUID())
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM hookfault_receiver.broken_welcome_notifications", Int::class.java)).isEqualTo(2)
            assertThatThrownBy {
                jdbc.update("INSERT INTO hookfault_receiver.broken_welcome_notifications (run_id, event_id, processing_id, user_id) VALUES (?, ?, ?, ?)",
                    run, event, UUID.randomUUID(), UUID.randomUUID())
            }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThatThrownBy {
                jdbc.update("INSERT INTO hookfault_receiver.broken_receiver_faults (run_id, profile, applied_count) VALUES (?, 'TEMPORARY_FAILURE', 3)", run)
            }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThat(latest.migrate().migrationsExecuted).isZero()
            tables.forEach { assertThat(jdbc.queryForList("SELECT * FROM hookfault_receiver.$it")).isEqualTo(before[it]) }
        }
    }

    @Test
    fun upgradesV1WithoutChangingEffectsAndKeepsBoundedFaultCountsInPostgres() {
        PostgreSQLContainer("postgres:16-alpine").use { postgres ->
            postgres.start()
            val dataSource = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            val jdbc = JdbcTemplate(dataSource)
            Flyway.configure().dataSource(dataSource).defaultSchema("hookfault_receiver").target("1").load().migrate()
            val run = UUID.randomUUID()
            val event = UUID.randomUUID()
            jdbc.update("INSERT INTO hookfault_receiver.processed_events (run_id, event_id) VALUES (?, ?)", run, event)
            jdbc.update(
                "INSERT INTO hookfault_receiver.welcome_notifications (run_id, event_id, user_id) VALUES (?, ?, ?)",
                run, event, UUID.randomUUID(),
            )

            val latest = Flyway.configure().dataSource(dataSource).defaultSchema("hookfault_receiver").load()
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(3)
            latest.validate()
            assertThat(jdbc.queryForObject("SELECT event_id FROM hookfault_receiver.processed_events", UUID::class.java))
                .isEqualTo(event)
            assertThat(jdbc.queryForObject("SELECT event_id FROM hookfault_receiver.welcome_notifications", UUID::class.java))
                .isEqualTo(event)

            jdbc.update(
                "INSERT INTO hookfault_receiver.receiver_faults (run_id, profile, applied_count) VALUES (?, 'TEMPORARY_FAILURE', 2)", run,
            )
            jdbc.update(
                "INSERT INTO hookfault_receiver.receiver_faults (run_id, profile, applied_count) VALUES (?, 'SLOW_RESPONSE', 1)", run,
            )
            assertThat(latest.migrate().migrationsExecuted).isZero()
            val restored = ReceiverFaultState(JdbcTemplate(dataSource), ReceiverSettings(MockEnvironment())).inspect(run)
            assertThat(restored.temporaryFailuresApplied).isEqualTo(2)
            assertThat(restored.responseDelaysApplied).isEqualTo(1)

            listOf(
                "TEMPORARY_FAILURE" to -1, "TEMPORARY_FAILURE" to 0, "TEMPORARY_FAILURE" to 3,
                "SLOW_RESPONSE" to 0, "SLOW_RESPONSE" to 2, "UNKNOWN" to 1, "NONE" to 1,
            ).forEach { (profile, count) ->
                assertThatThrownBy {
                    jdbc.update(
                        "INSERT INTO hookfault_receiver.receiver_faults (run_id, profile, applied_count) VALUES (?, ?, ?)",
                        UUID.randomUUID(), profile, count,
                    )
                }.isInstanceOf(DataIntegrityViolationException::class.java)
            }
        }
    }
}
