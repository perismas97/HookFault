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
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(PostgresTestConfiguration::class)
class OutOfOrderScenarioHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate, private val mapper: ObjectMapper, private val endpoints: WebhookEndpointRepository,
    private val serializer: WebhookEventSerializer,
) {
    private data class Received(val bytes: ByteArray, val node: JsonNode, val signature: String)
    companion object {
        private val keyFile = Files.createTempFile("hookfault-ordering", ".key")
        private val data = ConcurrentHashMap<UUID, MutableList<Received>>()
        private val brokenRuns = ConcurrentHashMap.newKeySet<UUID>()
        private val stubMapper = JsonMapper.builder().build()
        private val inspections = AtomicInteger()
        private val legacy = AtomicBoolean()
        private val block = AtomicBoolean()
        private val workers = Executors.newVirtualThreadPerTaskExecutor()
        @Volatile private var entered = CountDownLatch(1)
        @Volatile private var release = CountDownLatch(1)
        private val receiver by lazy {
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                executor = workers
                createContext("/") { exchange ->
                    try {
                        exchange.use {
                            if (it.requestMethod == "POST") {
                                val bytes = it.requestBody.readBytes()
                                val node = stubMapper.readTree(bytes)
                                val run = UUID.fromString(node.path("runId").asString())
                                if (it.requestURI.path == "/broken") brokenRuns.add(run)
                                val received = data.computeIfAbsent(run) { mutableListOf() }
                                synchronized(received) { received.add(Received(bytes, node, it.requestHeaders.getFirst("X-HookFault-Signature"))) }
                                if (block.compareAndSet(true, false)) { entered.countDown(); check(release.await(10, SECONDS)) }
                                it.sendResponseHeaders(204, -1)
                            } else {
                                inspections.incrementAndGet()
                                val run = UUID.fromString(it.requestURI.path.substringAfter("/demo/runs/"))
                                val received = data[run]?.let { items -> synchronized(items) { items.toList() } }.orEmpty()
                                val last = if (run in brokenRuns) received.lastOrNull() else received.maxByOrNull { item -> item.node.path("payload").path("version").asInt() }
                                val root = linkedMapOf<String, Any>("runId" to run.toString(), "mode" to if (run in brokenRuns) "BROKEN" else "SAFE",
                                    "processedEventCount" to received.size, "welcomeNotificationCount" to 0)
                                if (!legacy.get()) root["profiles"] = last?.let { item -> listOf(mapOf("userId" to item.node.path("payload").path("userId").asString(),
                                    "version" to item.node.path("payload").path("version").asInt(), "displayName" to item.node.path("payload").path("displayName").asString(),
                                    "eventId" to item.node.path("id").asString())) }.orEmpty()
                                val bytes = stubMapper.writeValueAsBytes(root)
                                it.responseHeaders.set("X-HookFault-Receiver", if (legacy.get()) "demo-v1" else "demo-v2")
                                it.responseHeaders.set("Content-Type", "application/json")
                                it.sendResponseHeaders(200, bytes.size.toLong())
                                it.responseBody.write(bytes)
                            }
                        }
                    } catch (_: IOException) { }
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
        fun stop() { release.countDown(); receiver.stop(0); workers.shutdownNow(); Files.deleteIfExists(keyFile) }
    }
    @LocalServerPort private var port = 0
    private val endpointIds = mutableListOf<UUID>()
    private val client = HttpClient.newHttpClient()
    @BeforeEach fun reset() { data.clear(); brokenRuns.clear(); inspections.set(0); legacy.set(false); block.set(false); entered = CountDownLatch(1); release = CountDownLatch(1) }
    @AfterEach fun cleanup() {
        release.countDown(); client.close()
        endpointIds.forEach {
            jdbc.update("delete from webhook_reliability_reports where run_id in (select id from webhook_test_runs where endpoint_id = ?)", it)
            jdbc.update("delete from webhook_delivery_attempts where endpoint_id = ?", it)
            jdbc.update("delete from webhook_test_runs where endpoint_id = ?", it)
            jdbc.update("delete from webhook_endpoints where id = ?", it)
        }
    }

    @Test
    fun sendsTwoPersistedEventsInReverseVersionOrderAndReportsObservedState() {
        val run = execute(endpoint("/safe"))
        val id = UUID.fromString(run.path("id").asString())
        val received = data[id]!!
        assertThat(run.path("events").values().map { it.path("payload").path("version").asInt() }).containsExactly(2, 1)
        assertThat(received.map { it.node.path("payload").path("version").asInt() }).containsExactly(2, 1)
        assertThat(run.path("events").values().map { it.path("id").asString() }).containsExactlyElementsOf(run.path("attempts").values().map { it.path("eventId").asString() })
        assertThat(run.path("event")).isEqualTo(run.path("events").path(0))
        received.forEachIndexed { index, item ->
            val stored = jdbc.queryForObject("select event_body from webhook_test_run_events where run_id = ? and delivery_position = ?", ByteArray::class.java, id, index + 1)
            assertThat(item.bytes).isEqualTo(stored)
            assertThat(item.signature).matches("v1=[0-9a-f]{64}")
        }
        val report = report(id)
        assertThat(report.path("verdict").asString()).isEqualTo("PASS")
        assertThat(report.path("ruleVersion").asInt()).isEqualTo(3)
        assertThat(report.path("delivery").path("events").size()).isEqualTo(2)
        assertThat(report.path("effects").path("observed").path("profiles").path(0).path("version").asInt()).isEqualTo(2)
        val attempts = mapper.readTree(get("/api/v1/test-runs/$id/attempts?limit=1&offset=1").body())
        assertThat(attempts.path("items").path(0).path("eventId")).isEqualTo(run.path("events").path(1).path("id"))
        assertThat(inspections.get()).isEqualTo(1)
        assertThat(data[id]).hasSize(2)
    }

    @Test
    fun twoSuccessfulResponsesAndTwoProcessedEventsCanStillProduceAFailedReport() {
        val run = execute(endpoint("/broken"))
        val id = UUID.fromString(run.path("id").asString())
        assertThat(run.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        val report = report(id)
        assertThat(report.path("verdict").asString()).isEqualTo("FAIL")
        assertThat(report.path("effects").path("reason").asString()).isEqualTo("UNEXPECTED_PROFILE_STATE")
        assertThat(report.path("effects").path("observed").path("profiles").path(0).path("version").asInt()).isEqualTo(1)
        val saved = get("/api/v1/reliability-reports/${report.path("id").asString()}").body()
        data[id]!!.clear()
        assertThat(get("/api/v1/reliability-reports/${report.path("id").asString()}").body()).isEqualTo(saved)
        assertThat(inspections.get()).isEqualTo(1)
    }

    @Test
    fun legacyCountersCannotEstablishTheFinalProfileState() {
        val run = execute(endpoint("/safe"))
        legacy.set(true)
        val report = report(UUID.fromString(run.path("id").asString()))
        assertThat(report.path("verdict").asString()).isEqualTo("UNVERIFIED")
        assertThat(report.path("effects").path("reason").asString()).isEqualTo("UNSUPPORTED_RECEIVER")
        assertThat(report.path("effects").path("observed").isNull).isTrue()
    }

    @Test
    fun theCompletePlanIsCommittedBeforeTheFirstSendAndPendingReadsDoNotResumeIt() {
        block.set(true)
        val future = client.sendAsync(request(endpoint("/safe")), HttpResponse.BodyHandlers.ofString())
        try {
            assertThat(entered.await(5, SECONDS)).isTrue()
            val id = data.keys.single()
            val pending = mapper.readTree(get("/api/v1/test-runs/$id").body())
            assertThat(pending.path("status").asString()).isEqualTo("IN_PROGRESS")
            assertThat(pending.path("events").size()).isEqualTo(2)
            assertThat(pending.path("attempts").size()).isEqualTo(1)
            assertThat(report(id).path("verdict").asString()).isEqualTo("UNVERIFIED")
            assertThat(inspections.get()).isZero()
            assertThat(data[id]).hasSize(1)
        } finally { release.countDown() }
        assertThat(future.get(5, SECONDS).statusCode()).isEqualTo(201)
    }

    @Test
    fun aPlanWriteFailureRollsBackBothEventsAndNeverSendsOrLeaksCapacity() {
        jdbc.execute("""create function reject_second_planned_event() returns trigger language plpgsql as ${'$'}${'$'}
            begin if NEW.delivery_position = 2 then raise exception 'test planned-event write failure'; end if; return NEW; end; ${'$'}${'$'}""")
        jdbc.execute("create trigger reject_second_planned_event before insert on webhook_test_run_events for each row execute function reject_second_planned_event()")
        val endpoint = endpoint("/safe")
        try {
            val response = client.send(request(endpoint), HttpResponse.BodyHandlers.ofString())
            assertThat(response.statusCode()).isEqualTo(500)
            assertThat(jdbc.queryForObject("select count(*) from webhook_test_runs", Long::class.java)).isZero()
            assertThat(jdbc.queryForObject("select count(*) from webhook_test_run_events", Long::class.java)).isZero()
            assertThat(data).isEmpty()
        } finally {
            jdbc.execute("drop trigger reject_second_planned_event on webhook_test_run_events")
            jdbc.execute("drop function reject_second_planned_event()")
        }
        assertThat(execute(endpoint).path("status").asString()).isEqualTo("HTTP_ACCEPTED")
    }

    @Test
    fun upgradingV9PreservesSingleEventBytesAndVersionTwoReports() {
        val schema = "ordering_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val run = reportRun()
        val content = ReliabilityReportPolicy().evaluate(run, reportEffects(run))
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("9").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, 'Existing', 'http://localhost:8090/webhooks')", run.endpointId)
            jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, event_id, event_body) values (?, ?, ?, ?)", run.id, run.endpointId, run.event.id, serializer.serialize(run.event).bodyBytes())
            jdbc.update("insert into $schema.webhook_reliability_reports (id, run_id, verdict, content) values (?, ?, 'PASS', ?::jsonb)", UUID.randomUUID(), run.id, mapper.writeValueAsString(content))
            val before = jdbc.queryForMap("select * from $schema.webhook_test_runs")
            val reportBefore = jdbc.queryForMap("select * from $schema.webhook_reliability_reports")
            val latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(1)
            latest.validate()
            assertThat(latest.migrate().migrationsExecuted).isZero()
            assertThat(jdbc.queryForMap("select * from $schema.webhook_test_runs")).usingRecursiveComparison().isEqualTo(before)
            assertThat(jdbc.queryForMap("select * from $schema.webhook_reliability_reports")).isEqualTo(reportBefore)
            assertThat(jdbc.queryForObject("select event_body from $schema.webhook_test_run_events where run_id = ?", ByteArray::class.java, run.id)).isEqualTo(serializer.serialize(run.event).bodyBytes())
            assertThat(reportBefore["rule_version"]).isEqualTo(2)
            assertThatThrownBy { jdbc.update("insert into $schema.webhook_test_run_events (run_id, delivery_position, event_id, event_body) values (?, 3, ?, ?)", run.id, UUID.randomUUID(), byteArrayOf(1)) }.isInstanceOf(DataIntegrityViolationException::class.java)
        } finally {
            check(schema.matches(Regex("ordering_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    private fun endpoint(path: String) = endpoints.create(UUID.randomUUID(), "Ordering demo", "http://127.0.0.1:${receiver.address.port}$path?token=private-marker").id.also { endpointIds.add(it) }
    private fun request(endpoint: UUID) = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/test-runs"))
        .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""{"endpointId":"$endpoint","scenario":"OUT_OF_ORDER"}""")).build()
    private fun execute(endpoint: UUID): JsonNode {
        val response = client.send(request(endpoint), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
        return mapper.readTree(response.body())
    }
    private fun report(run: UUID): JsonNode {
        val response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/test-runs/$run/reports"))
            .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
        assertThat(response.body()).doesNotContain("private-marker", "\"payload\"", "X-HookFault", "signing_key")
        return mapper.readTree(response.body())
    }
    private fun get(path: String) = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
}
