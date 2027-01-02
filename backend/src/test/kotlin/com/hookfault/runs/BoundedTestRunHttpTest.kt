package com.hookfault.runs

import com.hookfault.PostgresTestConfiguration
import com.hookfault.endpoints.WebhookEndpointRepository
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.reports.*
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(PostgresTestConfiguration::class)
class BoundedTestRunHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val endpoints: WebhookEndpointRepository,
    private val serializer: WebhookEventSerializer,
) {
    companion object {
        private val keyFile = Files.createTempFile("hookfault-bounded-run", ".key")
        private val effects = ConcurrentHashMap<UUID, AtomicInteger>()
        private val deliveries = AtomicInteger()
        private val inspections = AtomicInteger()
        private val stubMapper = JsonMapper.builder().build()
        private val workers = Executors.newVirtualThreadPerTaskExecutor()
        @Volatile private var entered = CountDownLatch(1)
        @Volatile private var release = CountDownLatch(1)
        private val receiver by lazy {
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                executor = workers
                createContext("/") { exchange ->
                    try {
                        exchange.use {
                            if (it.requestMethod == "GET") {
                                inspections.incrementAndGet()
                                val id = UUID.fromString(it.requestURI.path.substringAfter("/demo/runs/"))
                                val count = effects[id]?.get() ?: 0
                                val bytes = """{"runId":"$id","mode":"SAFE","processedEventCount":$count,"welcomeNotificationCount":$count}""".toByteArray()
                                it.responseHeaders.set("X-HookFault-Receiver", "demo-v1")
                                it.responseHeaders.set("Content-Type", "application/json")
                                it.sendResponseHeaders(200, bytes.size.toLong())
                                it.responseBody.write(bytes)
                            } else {
                                deliveries.incrementAndGet()
                                val event = stubMapper.readTree(it.requestBody.readBytes())
                                val id = UUID.fromString(event.path("runId").asString())
                                if (it.requestURI.path.endsWith("temporary-failure")) {
                                    it.sendResponseHeaders(500, -1)
                                } else {
                                    effects.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet()
                                    if (it.requestURI.path.endsWith("slow")) {
                                        entered.countDown()
                                        check(release.await(10, SECONDS))
                                    }
                                    it.sendResponseHeaders(204, -1)
                                }
                            }
                        }
                    } catch (_: IOException) {
                        // A timed-out sender is allowed to close its HTTP exchange before the receiver finishes.
                    }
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
            registry.add("hookfault.execution.max-concurrent-runs") { "1" }
            registry.add("hookfault.execution.max-run-duration") { "800ms" }
        }

        @JvmStatic
        @AfterAll
        fun stop() { release.countDown(); receiver.stop(0); workers.shutdownNow(); Files.deleteIfExists(keyFile) }
    }

    @LocalServerPort
    private var port = 0
    private val endpointIds = mutableListOf<UUID>()
    private val client = HttpClient.newHttpClient()

    @BeforeEach
    fun resetStub() {
        release.countDown(); entered = CountDownLatch(1); release = CountDownLatch(1)
        effects.clear(); deliveries.set(0); inspections.set(0)
    }

    @AfterEach
    fun cleanup() {
        release.countDown()
        client.close()
        endpointIds.forEach {
            jdbc.update("delete from webhook_reliability_reports where run_id in (select id from webhook_test_runs where endpoint_id = ?)", it)
            jdbc.update("delete from webhook_delivery_attempts where endpoint_id = ?", it)
            jdbc.update("delete from webhook_test_runs where endpoint_id = ?", it)
            jdbc.update("delete from webhook_endpoints where id = ?", it)
        }
    }

    @Test
    fun aSlowRequestUsesTheRunBudgetNotTheFiveSecondHttpTimeout() {
        val endpoint = endpoint("/webhooks/slow")
        val started = System.nanoTime()
        val run = execute(endpoint, "DUPLICATE_DELIVERY")
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4))
        assertThat(run.path("status").asString()).isEqualTo("TIMED_OUT")
        assertThat(run.path("executionTimeoutMs").asLong()).isEqualTo(800)
        assertThat(run.path("completedAt").isString).isTrue()
        assertThat(run.path("attempts").size()).isEqualTo(1)
        assertThat(run.path("attempt").path("failureReason").asString()).isEqualTo("TIMEOUT")
        assertThat(deliveries.get()).isEqualTo(1)
        val id = UUID.fromString(run.path("id").asString())
        assertThat(effects[id]?.get()).isEqualTo(1)
        val report = report(id)
        assertThat(report.path("ruleVersion").asInt()).isEqualTo(3)
        assertThat(report.path("verdict").asString()).isEqualTo("UNVERIFIED")
        assertThat(report.path("delivery").path("executionTimeoutMs").asLong()).isEqualTo(800)
        assertThat(report.path("effects").path("reason").asString()).isEqualTo("EXECUTION_NOT_COMPLETED")
        assertThat(report.path("effects").path("observed").isNull).isTrue()
        assertThat(inspections.get()).isZero()
        assertThat(mapper.readTree(get("/api/v1/test-runs/$id").body())).isEqualTo(run)
        assertThat(deliveries.get()).isEqualTo(1)
    }

    @Test
    fun saturatedAdmissionIs429WithoutRowsOrSendsAndExpiryReleasesTheSlot() {
        val slowEndpoint = endpoint("/webhooks/slow")
        val fastEndpoint = endpoint("/webhooks")
        val first = client.sendAsync(runRequest(slowEndpoint), HttpResponse.BodyHandlers.ofString())
        assertThat(entered.await(5, SECONDS)).isTrue()
        val rowsBefore = jdbc.queryForObject("select count(*) from webhook_test_runs", Long::class.java)
        val response = client.send(runRequest(fastEndpoint), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).isEqualTo(429)
        assertThat(response.headers().firstValue("Retry-After")).contains("1")
        assertThat(mapper.readTree(response.body()).path("code").asString()).isEqualTo("RUN_CAPACITY_EXCEEDED")
        assertThat(jdbc.queryForObject("select count(*) from webhook_test_runs", Long::class.java)).isEqualTo(rowsBefore)
        assertThat(deliveries.get()).isEqualTo(1)
        val completed = first.get(5, SECONDS)
        assertThat(completed.statusCode()).isEqualTo(201)
        assertThat(mapper.readTree(completed.body()).path("status").asString()).isEqualTo("TIMED_OUT")
        assertThat(execute(fastEndpoint).path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(deliveries.get()).isEqualTo(2)
    }

    @Test
    fun aRetryWaitCannotExtendTheDeadlineOrResumeOnInspection() {
        val run = execute(endpoint("/webhooks/temporary-failure"), "TRANSIENT_FAILURE")
        assertThat(run.path("status").asString()).isEqualTo("TIMED_OUT")
        assertThat(run.path("retryOutcome").asString()).isEqualTo("TIMED_OUT")
        assertThat(run.path("attempts").size()).isBetween(1, 2)
        val count = deliveries.get()
        get("/api/v1/test-runs/${run.path("id").asString()}/attempts")
        report(UUID.fromString(run.path("id").asString()))
        Thread.sleep(100)
        assertThat(deliveries.get()).isEqualTo(count)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun legacyReportsRemainReadableAndFrozenAfterResetAndNewReportGeneration(version: Int) {
        val run = execute(endpoint("/webhooks"))
        val runId = UUID.fromString(run.path("id").asString())
        val created = report(runId)
        val reportId = UUID.fromString(created.path("id").asString())
        jdbc.update("""update webhook_reliability_reports set rule_version = ?,
            content = jsonb_set(content, '{delivery}', (content->'delivery') - 'executionTimeoutMs') where id = ?""", version, reportId)
        val original = get("/api/v1/reliability-reports/$reportId").body()
        val originalRow = jdbc.queryForMap("select * from webhook_reliability_reports where id = ?", reportId)
        assertThat(mapper.readTree(original).path("ruleVersion").asInt()).isEqualTo(version)
        assertThat(mapper.readTree(original).path("delivery").has("executionTimeoutMs")).isFalse()
        effects[runId]?.set(0)
        assertThat(report(runId).path("verdict").asString()).isEqualTo("FAIL")
        assertThat(get("/api/v1/reliability-reports/$reportId").body()).isEqualTo(original)
        assertThat(jdbc.queryForMap("select * from webhook_reliability_reports where id = ?", reportId)).isEqualTo(originalRow)
        assertThat(inspections.get()).isEqualTo(2)
    }

    @Test
    fun databaseWaitsHaveTheirOwnFiniteBounds() {
        assertThat(jdbc.queryForObject("show statement_timeout", String::class.java)).isEqualTo("2s")
        assertThat(jdbc.queryForObject("show lock_timeout", String::class.java)).isEqualTo("1500ms")
        val started = System.nanoTime()
        assertThatThrownBy { jdbc.execute("select pg_sleep(3)") }.isInstanceOf(DataAccessException::class.java)
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4))
    }

    @Test
    fun migrationPreservesV8ReportsAndOldRunEvidenceWithoutInventingLegacyLimits() {
        val schema = "execution_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val run = reportRun()
        val content = ReliabilityReportPolicy().evaluate(run, reportEffects(run))
        val reportId = UUID.randomUUID()
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("8").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, 'Existing', 'http://localhost:8090/webhooks')", run.endpointId)
            jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, event_id, event_body) values (?, ?, ?, ?)",
                run.id, run.endpointId, run.event.id, serializer.serialize(run.event).bodyBytes())
            jdbc.update("insert into $schema.webhook_reliability_reports (id, run_id, verdict, content) values (?, ?, 'PASS', ?::jsonb)",
                reportId, run.id, mapper.writeValueAsString(content))
            val beforeRun = jdbc.queryForMap("select * from $schema.webhook_test_runs")
            val beforeReport = jdbc.queryForMap("select * from $schema.webhook_reliability_reports")
            val latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(2)
            latest.validate()
            assertThat(latest.migrate().migrationsExecuted).isZero()
            val upgraded = jdbc.queryForMap("select * from $schema.webhook_test_runs")
            assertThat(upgraded.filterKeys { it in beforeRun.keys }).usingRecursiveComparison().isEqualTo(beforeRun)
            assertThat(upgraded["execution_timeout_ms"]).isNull()
            assertThat(jdbc.queryForMap("select * from $schema.webhook_reliability_reports")).isEqualTo(beforeReport)
            assertThat(beforeReport["rule_version"]).isEqualTo(1)
            assertThatThrownBy { jdbc.update("update $schema.webhook_test_runs set execution_timeout_ms = 60001") }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThatThrownBy { jdbc.update("update $schema.webhook_test_runs set status = 'TIMED_OUT'") }.isInstanceOf(DataIntegrityViolationException::class.java)
            jdbc.update("update $schema.webhook_test_runs set status = 'TIMED_OUT', completed_at = CURRENT_TIMESTAMP, execution_timeout_ms = 800")
            assertThatThrownBy { jdbc.update("update $schema.webhook_reliability_reports set rule_version = 4") }.isInstanceOf(DataIntegrityViolationException::class.java)
        } finally {
            check(schema.matches(Regex("execution_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    private fun endpoint(path: String) = endpoints.create(UUID.randomUUID(), "Bounded demo", "http://127.0.0.1:${receiver.address.port}$path").id.also { endpointIds.add(it) }
    private fun execute(endpoint: UUID, scenario: String = "HAPPY_PATH"): JsonNode {
        val response = client.send(runRequest(endpoint, scenario), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
        return mapper.readTree(response.body())
    }
    private fun runRequest(endpoint: UUID, scenario: String = "HAPPY_PATH") = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/test-runs"))
        .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("""{"endpointId":"$endpoint","scenario":"$scenario"}""")).build()
    private fun report(run: UUID): JsonNode {
        val response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/test-runs/$run/reports"))
            .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
        return mapper.readTree(response.body())
    }
    private fun get(path: String) = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
}
