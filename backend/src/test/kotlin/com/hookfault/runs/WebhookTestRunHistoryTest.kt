package com.hookfault.runs

import com.hookfault.PostgresTestConfiguration
import com.hookfault.delivery.WebhookDeliveryAttemptRepository
import com.hookfault.endpoints.WebhookEndpointRepository
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(PostgresTestConfiguration::class)
class WebhookTestRunHistoryTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val runs: WebhookTestRunRepository,
    private val attempts: WebhookDeliveryAttemptRepository,
    private val endpoints: WebhookEndpointRepository,
    private val events: WebhookEventFactory,
    private val serializer: WebhookEventSerializer,
) {
    companion object {
        private val keyFile = Files.createTempFile("hookfault-history-test", ".key")
        private val deliveries = AtomicInteger()
        private val receiver by lazy {
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { exchange ->
                    deliveries.incrementAndGet()
                    exchange.use { it.sendResponseHeaders(204, -1) }
                }
                start()
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun configure(registry: DynamicPropertyRegistry) {
            Files.write(keyFile, ByteArray(32) { it.toByte() })
            registry.add("HOOKFAULT_DEMO_SIGNING_KEY_FILE") { keyFile.toString() }
            registry.add("hookfault.webhooks.allowed-origins") { "http://127.0.0.1:${receiver.address.port}" }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            receiver.stop(0)
            Files.deleteIfExists(keyFile)
        }
    }

    @LocalServerPort
    private var port = 0
    private val path = "/api/v1/test-runs"
    private val createdEndpoints = mutableListOf<UUID>()
    private val client = HttpClient.newHttpClient()
    private val time = Instant.parse("2026-11-01T10:00:00Z")

    @AfterEach
    fun cleanup() {
        try {
            assertThat(deliveries.get()).describedAs("History requests must never send a webhook").isZero()
        } finally {
            client.close()
            createdEndpoints.forEach {
                jdbc.update("delete from webhook_delivery_attempts where endpoint_id = ?", it)
                jdbc.update("delete from webhook_test_runs where endpoint_id = ?", it)
                jdbc.update("delete from webhook_endpoints where id = ?", it)
            }
        }
    }

    @Test
    fun emptyHistoryHasBoundedDefaultsAndNoCache() {
        val page = page(path)
        assertThat(page.size()).isEqualTo(4)
        assertThat(page.path("items").size()).isZero()
        assertThat(page.path("limit").asInt()).isEqualTo(20)
        assertThat(page.path("offset").asInt()).isZero()
        assertThat(page.path("hasMore").asBoolean()).isFalse()
    }

    @Test
    fun ordersRunsNewestFirstAndPaginatesWithoutRepeatingRecords() {
        val endpoint = endpoint()
        val oldest = seed(endpoint = endpoint, createdAt = time)
        val middle = seed(endpoint = endpoint, createdAt = time.plusSeconds(1))
        val newest = seed(endpoint = endpoint, createdAt = time.plusSeconds(2))
        assertThat(ids(page("$path?limit=1"))).containsExactly(newest)
        assertThat(ids(page("$path?limit=1&offset=1"))).containsExactly(middle)
        val last = page("$path?limit=1&offset=2")
        assertThat(ids(last)).containsExactly(oldest)
        assertThat(last.path("hasMore").asBoolean()).isFalse()
        assertThat(page("$path?limit=2").path("hasMore").asBoolean()).isTrue()
        assertThat(ids(page("$path?limit=1"))).containsExactly(newest)
    }

    @Test
    fun uuidDescendingBreaksTimestampTiesDeterministically() {
        val endpoint = endpoint()
        val low = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val middle = UUID.fromString("7fffffff-0000-4000-8000-000000000001")
        val high = UUID.fromString("ffffffff-0000-4000-8000-000000000001")
        listOf(low, high, middle).forEach { seed(id = it, endpoint = endpoint) }
        assertThat(ids(page("$path?limit=2"))).containsExactly(high, middle)
        assertThat(ids(page("$path?limit=2&offset=2"))).containsExactly(low)
    }

    @Test
    fun returnsTwentyByDefaultAndAtMostOneHundredWhenRequested() {
        val endpoint = endpoint()
        repeat(101) { seed(endpoint = endpoint, createdAt = time.plusSeconds(it.toLong())) }
        val default = page(path)
        assertThat(default.path("items").size()).isEqualTo(20)
        assertThat(default.path("hasMore").asBoolean()).isTrue()
        val maximum = page("$path?limit=100")
        assertThat(maximum.path("items").size()).isEqualTo(100)
        assertThat(maximum.path("hasMore").asBoolean()).isTrue()
        val last = page("$path?limit=100&offset=100")
        assertThat(last.path("items").size()).isEqualTo(1)
        assertThat(last.path("hasMore").asBoolean()).isFalse()
        assertThat((ids(maximum) + ids(last)).toSet()).hasSize(101)
        assertThat(page("$path?offset=2147483647").path("items").size()).isZero()
    }

    @Test
    fun summariesExposeMetadataRatherThanPayloadOrEndpointUrls() {
        val id = seed(scenario = WebhookTestScenario.TRANSIENT_FAILURE)
        runs.finish(id, WebhookTestRunStatus.FAILED)
        val item = page(path).path("items").first()
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "endpointId", "eventId", "scenario", "status",
            "createdAt", "completedAt", "plannedDeliveries", "maxAttempts")
        assertThat(item.path("id").asString()).isEqualTo(id.toString())
        assertThat(item.path("status").asString()).isEqualTo("FAILED")
        assertThat(item.path("scenario").asString()).isEqualTo("TRANSIENT_FAILURE")
        assertThat(item.path("maxAttempts").asInt()).isEqualTo(3)
        assertThat(item.path("completedAt").isNull).isFalse()
    }

    @Test
    fun anExistingRunWithoutAttemptsAndAPagePastTheEndAreEmptyNotMissing() {
        val id = seed()
        val empty = page("$path/${id.toString().uppercase()}/attempts")
        assertThat(empty.size()).isEqualTo(5)
        assertThat(empty.path("runId").asString()).isEqualTo(id.toString())
        assertThat(empty.path("items").size()).isZero()
        assertThat(empty.path("hasMore").asBoolean()).isFalse()
        record(id, 1, 204)
        assertThat(page("$path/$id/attempts?offset=1000").path("items").size()).isZero()
    }

    @Test
    fun attemptPagesUseSequenceNumbersRatherThanCreationTimeOrInsertionOrder() {
        val id = seed(scenario = WebhookTestScenario.TRANSIENT_FAILURE)
        record(id, 3, 204)
        record(id, 1, 500)
        record(id, 2, 503)
        runs.finish(id, WebhookTestRunStatus.HTTP_ACCEPTED)
        val first = page("$path/$id/attempts?limit=2")
        assertThat(numbers(first)).containsExactly(1, 2)
        assertThat(first.path("hasMore").asBoolean()).isTrue()
        assertThat(first.path("items").first().size()).isEqualTo(8)
        val last = page("$path/$id/attempts?limit=2&offset=2")
        assertThat(numbers(last)).containsExactly(3)
        assertThat(last.path("hasMore").asBoolean()).isFalse()
        assertThat(last.path("items").first().path("httpStatus").asInt()).isEqualTo(204)
        val detail = mapper.readTree(get("$path/$id").body())
        assertThat(detail.path("retryOutcome").asString()).isEqualTo("DELIVERED")
        assertThat(detail.path("attempts").size()).isEqualTo(3)
    }

    @Test
    fun attemptHistoryExcludesOtherRunsEventsEndpointsAndNumbersOutsideTheCap() {
        val id = seed(scenario = WebhookTestScenario.DUPLICATE_DELIVERY)
        val stored = checkNotNull(runs.findById(id))
        record(id, 1, 204)
        attempts.start(UUID.randomUUID(), stored.endpointId, UUID.randomUUID(), stored.event.id, 2)
        attempts.start(UUID.randomUUID(), stored.endpointId, id, UUID.randomUUID(), 2)
        attempts.start(UUID.randomUUID(), endpoint(), id, stored.event.id, 2)
        attempts.start(UUID.randomUUID(), stored.endpointId, id, stored.event.id, 4)
        assertThat(numbers(page("$path/$id/attempts"))).containsExactly(1)
    }

    @Test
    fun unfinishedAttemptsAreReadableWithoutChangingAnyEvidence() {
        val id = seed(scenario = WebhookTestScenario.TRANSIENT_FAILURE)
        record(id, 1, 500)
        record(id, 2, null)
        val before = jdbc.queryForList("select * from webhook_delivery_attempts order by id")
        val runBefore = jdbc.queryForMap("select status, completed_at from webhook_test_runs where id = ?", id)
        val first = page("$path/$id/attempts?limit=1")
        assertThat(first.path("hasMore").asBoolean()).isTrue()
        val pending = page("$path/$id/attempts?limit=1&offset=1").path("items").first()
        assertThat(pending.path("outcome").asString()).isEqualTo("IN_PROGRESS")
        assertThat(pending.path("httpStatus").isNull).isTrue()
        assertThat(pending.path("completedAt").isNull).isTrue()
        assertThat(pending.path("durationMs").isNull).isTrue()
        assertThat(page(path).path("items").first().path("status").asString()).isEqualTo("IN_PROGRESS")
        assertThat(jdbc.queryForList("select * from webhook_delivery_attempts order by id")).isEqualTo(before)
        assertThat(jdbc.queryForMap("select status, completed_at from webhook_test_runs where id = ?", id)).isEqualTo(runBefore)
    }

    @Test
    fun historyDoesNotDeserializeStoredEventBodiesOrRevalidateDestinations() {
        val endpoint = endpoint("http://example.com/previously-configured?token=private-query-marker")
        val id = seed(endpoint = endpoint)
        record(id, 1, 204)
        jdbc.update("update webhook_test_runs set event_body = ? where id = ?", "private-payload-marker".toByteArray(), id)
        assertThat(ids(page(path))).containsExactly(id)
        assertThat(numbers(page("$path/$id/attempts"))).containsExactly(1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["limit=0", "limit=101", "offset=-1", "limit=private-parameter-marker", "offset=2147483648", "limit=1.5"])
    fun bothHistoryRoutesRejectInvalidQueriesWithoutWrites(query: String) {
        val id = seed()
        listOf(path, "$path/$id/attempts").forEach { route ->
            val response = get("$route?$query")
            assertThat(response.statusCode()).isEqualTo(400)
            assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json")
            assertThat(response.body()).doesNotContain("private-parameter-marker")
        }
        assertThat(jdbc.queryForObject("select count(*) from webhook_test_runs", Int::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("select count(*) from webhook_delivery_attempts", Int::class.java)).isZero()
    }

    @Test
    fun invalidRunIdsAre400AndUnknownCanonicalRunIdsAre404() {
        val invalid = get("$path/1-1-1-1-1/attempts")
        assertThat(invalid.statusCode()).isEqualTo(400)
        assertThat(mapper.readTree(invalid.body()).path("code").asString()).isEqualTo("INVALID_RUN_ID")
        val missing = get("$path/${UUID.randomUUID()}/attempts")
        assertThat(missing.statusCode()).isEqualTo(404)
        assertThat(mapper.readTree(missing.body()).path("code").asString()).isEqualTo("RUN_NOT_FOUND")
    }

    @Test
    fun upgradingV6AddsTheOrderingIndexWithoutChangingRunOrAttemptEvidence() {
        val schema = "history_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val endpoint = UUID.randomUUID()
        val id = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        val columns = "id, endpoint_id, event_id, scenario, status, created_at, completed_at, planned_deliveries, max_attempts"
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("6").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, 'Existing', 'http://localhost:8090/webhooks')", endpoint)
            jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, event_id, event_body) values (?, ?, ?, ?)",
                id, endpoint, event.envelope.id, event.bodyBytes())
            jdbc.update("insert into $schema.webhook_delivery_attempts (id, endpoint_id, run_id, event_id, attempt_number) values (?, ?, ?, ?, 1)",
                UUID.randomUUID(), endpoint, id, event.envelope.id)
            val runBefore = jdbc.queryForMap("select $columns from $schema.webhook_test_runs")
            val attemptBefore = jdbc.queryForMap("select * from $schema.webhook_delivery_attempts")
            val latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(2)
            latest.validate()
            assertThat(jdbc.queryForMap("select $columns from $schema.webhook_test_runs")).isEqualTo(runBefore)
            assertThat(jdbc.queryForMap("select * from $schema.webhook_delivery_attempts")).isEqualTo(attemptBefore)
            assertThat(jdbc.queryForObject("select event_body from $schema.webhook_test_runs where id = ?", ByteArray::class.java, id))
                .isEqualTo(event.bodyBytes())
            assertThat(jdbc.queryForObject("select indexdef from pg_indexes where schemaname = ? and indexname = ?",
                String::class.java, schema, "webhook_test_runs_history_idx")).contains("(created_at DESC, id DESC)")
            assertThat(latest.migrate().migrationsExecuted).isZero()
        } finally {
            check(schema.matches(Regex("history_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    private fun endpoint(url: String = "http://127.0.0.1:${receiver.address.port}/webhooks?token=private-query-marker"): UUID =
        endpoints.create(UUID.randomUUID(), "Private endpoint name", url).id.also { createdEndpoints.add(it) }

    private fun seed(
        id: UUID = UUID.randomUUID(), endpoint: UUID = this.endpoint(), createdAt: Instant = time,
        scenario: WebhookTestScenario = WebhookTestScenario.HAPPY_PATH,
    ): UUID {
        runs.create(id, endpoint, serializer.serialize(events.userCreated(id, UUID.randomUUID())), scenario)
        jdbc.update("update webhook_test_runs set created_at = ? where id = ?", Timestamp.from(createdAt), id)
        return id
    }

    private fun record(id: UUID, number: Int, status: Int?) {
        val run = checkNotNull(runs.findById(id))
        val attempt = attempts.start(UUID.randomUUID(), run.endpointId, id, run.event.id, number)
        if (status != null) attempts.complete(attempt.id, 10, status, null)
    }

    private fun page(route: String): JsonNode {
        val response = get(route)
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store")
        assertThat(response.body()).doesNotContain("private-query-marker", "private-payload-marker", "event_body", "payload", "X-HookFault")
        return mapper.readTree(response.body())
    }

    private fun ids(page: JsonNode): List<UUID> = page.path("items").values().map { UUID.fromString(it.path("id").asString()) }
    private fun numbers(page: JsonNode): List<Int> = page.path("items").values().map { it.path("attemptNumber").asInt() }
    private fun get(route: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$route")).timeout(Duration.ofSeconds(10)).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )
}
