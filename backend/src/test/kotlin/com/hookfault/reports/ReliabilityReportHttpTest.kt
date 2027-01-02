package com.hookfault.reports

import com.hookfault.PostgresTestConfiguration
import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookDeliveryAttemptRepository
import com.hookfault.endpoints.WebhookEndpointRepository
import com.hookfault.events.WebhookEventFactory
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.runs.WebhookTestRunRepository
import com.hookfault.runs.WebhookTestRunStatus
import com.hookfault.runs.WebhookTestScenario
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
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(PostgresTestConfiguration::class)
class ReliabilityReportHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val runs: WebhookTestRunRepository,
    private val endpoints: WebhookEndpointRepository,
    private val attempts: WebhookDeliveryAttemptRepository,
    private val events: WebhookEventFactory,
    private val serializer: WebhookEventSerializer,
    private val service: ReliabilityReportService,
    private val reports: ReliabilityReportRepository,
    private val transactions: TransactionTemplate,
) {
    companion object {
        private val counter = AtomicInteger(1)
        private val httpStatus = AtomicInteger(200)
        private val inspections = AtomicInteger()
        private val deliveries = AtomicInteger()
        private val receiver by lazy {
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { exchange ->
                    exchange.use {
                        if (it.requestMethod != "GET") {
                            deliveries.incrementAndGet()
                            it.sendResponseHeaders(405, -1)
                        } else {
                            inspections.incrementAndGet()
                            val id = UUID.fromString(it.requestURI.path.substringAfter("/demo/runs/"))
                            val bytes = """{"runId":"$id","mode":"SAFE","processedEventCount":${counter.get()},"welcomeNotificationCount":${counter.get()}}""".toByteArray()
                            it.responseHeaders.set("X-HookFault-Receiver", "demo-v1")
                            it.responseHeaders.set("Content-Type", "application/json")
                            it.sendResponseHeaders(httpStatus.get(), bytes.size.toLong())
                            it.responseBody.write(bytes)
                        }
                    }
                }
                start()
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun configure(registry: DynamicPropertyRegistry) {
            registry.add("hookfault.webhooks.allowed-origins") { "http://127.0.0.1:${receiver.address.port}" }
        }

        @JvmStatic
        @AfterAll
        fun stop() { receiver.stop(0) }
    }

    @LocalServerPort
    private var port = 0
    private val endpointIds = mutableListOf<UUID>()
    private val client = HttpClient.newHttpClient()

    @BeforeEach
    fun resetStub() { counter.set(1); httpStatus.set(200); inspections.set(0); deliveries.set(0) }

    @AfterEach
    fun cleanup() {
        try { assertThat(deliveries.get()).describedAs("Reports must not send webhooks").isZero() }
        finally {
            client.close()
            endpointIds.forEach {
                jdbc.update("delete from webhook_reliability_reports where run_id in (select id from webhook_test_runs where endpoint_id = ?)", it)
                jdbc.update("delete from webhook_delivery_attempts where endpoint_id = ?", it)
                jdbc.update("delete from webhook_test_runs where endpoint_id = ?", it)
                jdbc.update("delete from webhook_endpoints where id = ?", it)
            }
        }
    }

    @Test
    fun persistsASelfContainedSnapshotWithoutChangingRunEvidence() {
        val id = seed()
        val before = jdbc.queryForMap("select * from webhook_test_runs where id = ?", id)
        val attemptsBefore = jdbc.queryForList("select * from webhook_delivery_attempts where run_id = ?", id)
        val report = generate(id)
        assertThat(report.path("verdict").asString()).isEqualTo("PASS")
        assertThat(report.path("ruleVersion").asInt()).isEqualTo(3)
        assertThat(report.path("checks").size()).isEqualTo(2)
        assertThat(report.path("delivery").path("attempts").size()).isEqualTo(1)
        assertThat(report.path("effects").path("checkedAt").isString).isTrue()
        assertThat(getReport(report)).isEqualTo(report)
        assertThat(inspections.get()).isEqualTo(1)
        assertThat(jdbc.queryForMap("select * from webhook_test_runs where id = ?", id)).usingRecursiveComparison().isEqualTo(before)
        assertThat(jdbc.queryForList("select * from webhook_delivery_attempts where run_id = ?", id)).isEqualTo(attemptsBefore)
        assertThat(mapper.readValue(report.toString(), ReliabilityReport::class.java)).isEqualTo(service.get(UUID.fromString(report.path("id").asString())))
        val raw = jdbc.queryForObject("select content::text from webhook_reliability_reports where id = ?", String::class.java, UUID.fromString(report.path("id").asString()))
        assertThat(raw).doesNotContain("private-marker", "payload", "displayName", "http://", "X-HookFault", "signing_key")
    }

    @Test
    fun snapshotReadsRemainUnchangedAfterReceiverResetOrUnavailability() {
        val id = seed()
        val original = generate(id)
        counter.set(0)
        val afterReset = generate(id)
        assertThat(afterReset.path("id")).isNotEqualTo(original.path("id"))
        assertThat(afterReset.path("verdict").asString()).isEqualTo("FAIL")
        httpStatus.set(503)
        val unavailable = generate(id)
        assertThat(unavailable.path("verdict").asString()).isEqualTo("UNVERIFIED")
        assertThat(unavailable.path("effects").path("observed").isNull).isTrue()
        assertThat(getReport(original)).isEqualTo(original)
        assertThat(getReport(afterReset)).isEqualTo(afterReset)
        assertThat(getReport(unavailable)).isEqualTo(unavailable)
        assertThat(inspections.get()).isEqualTo(3)
    }

    @Test
    fun acceptsAllThreeVerdictsAsStoredResourcesAndDoesNotAssume200MeansCorrectEffects() {
        val id = seed(WebhookTestScenario.DUPLICATE_DELIVERY)
        counter.set(3)
        val report = generate(id)
        assertThat(report.path("delivery").path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(report.path("verdict").asString()).isEqualTo("FAIL")
        assertThat(report.path("checks").path(0).path("verdict").asString()).isEqualTo("PASS")
        assertThat(report.path("checks").path(1).path("verdict").asString()).isEqualTo("FAIL")
        val invalid = seed(WebhookTestScenario.INVALID_SIGNATURE)
        counter.set(0)
        assertThat(generate(invalid).path("verdict").asString()).isEqualTo("PASS")
        val timeout = seed(failure = WebhookAttemptFailure.TIMEOUT)
        counter.set(1)
        assertThat(generate(timeout).path("verdict").asString()).isEqualTo("UNVERIFIED")
    }

    @Test
    fun pendingRunsProduceUnverifiedReportsWithoutContactingTheReceiver() {
        val report = generate(seed(pending = true))
        assertThat(report.path("verdict").asString()).isEqualTo("UNVERIFIED")
        assertThat(inspections.get()).isZero()
    }

    @Test
    fun reportHistoryIsBoundedRunIsolatedAndDeterministicallyOrdered() {
        val run = seed()
        val otherRun = seed()
        assertThat(page(run).path("items").size()).isZero()
        val ids = (1..3).map { UUID.fromString(generate(run).path("id").asString()) }.sortedDescending()
        generate(otherRun)
        jdbc.update("update webhook_reliability_reports set generated_at = ? where run_id = ?", Timestamp.from(reportTime), run)
        val first = page(run, "?limit=1")
        assertThat(first.size()).isEqualTo(5)
        assertThat(first.path("hasMore").asBoolean()).isTrue()
        assertThat(first.path("items").path(0).size()).isEqualTo(5)
        // PostgreSQL UUID order is unsigned byte order, not Java UUID's signed comparison.
        val expected = ids.sortedByDescending { it.toString() }
        (0..2).forEach { offset ->
            val result = page(run, "?limit=1&offset=$offset")
            assertThat(result.path("items").path(0).path("id").asString()).isEqualTo(expected[offset].toString())
            assertThat(result.path("hasMore").asBoolean()).isEqualTo(offset < 2)
        }
        assertThat(page(run, "?limit=100&offset=2147483647").path("items").size()).isZero()
        assertThat(inspections.get()).isEqualTo(4)
    }

    @ParameterizedTest
    @ValueSource(strings = ["?limit=0", "?limit=101", "?limit=two", "?offset=-1", "?offset=2147483648"])
    fun rejectsInvalidPaginationWithoutInspection(query: String) {
        assertThat(get("/api/v1/test-runs/${seed()}/reports$query").statusCode()).isEqualTo(400)
        assertThat(inspections.get()).isZero()
    }

    @Test
    fun distinguishesMissingIdsFromEmptyHistoryAndProvidesSafeErrors() {
        val missing = UUID.randomUUID()
        listOf(get("/api/v1/test-runs/$missing/reports"), post("/api/v1/test-runs/$missing/reports"),
            get("/api/v1/reliability-reports/$missing")).forEach { assertThat(it.statusCode()).isEqualTo(404) }
        listOf(get("/api/v1/reliability-reports/1-1-1-1-1"), post("/api/v1/test-runs/not-uuid/reports"),
            get("/api/v1/test-runs/not-uuid/reports")).forEach { assertThat(it.statusCode()).isEqualTo(400) }
        assertThat(mapper.readTree(get("/api/v1/reliability-reports/$missing").body()).path("code").asString()).isEqualTo("REPORT_NOT_FOUND")
        assertThat(page(seed()).path("items").size()).isZero()
        assertThat(inspections.get()).isZero()
    }

    @Test
    fun ambientTransactionsAreRejectedBeforeInspectionOrStorage() {
        val id = seed()
        transactions.executeWithoutResult {
            assertThatThrownBy { service.generate(id) }.isInstanceOf(IllegalTransactionStateException::class.java)
        }
        assertThat(page(id).path("items").size()).isZero()
        assertThat(inspections.get()).isZero()
    }

    @Test
    fun corruptedStoredConclusionsAreRejectedWithoutReinspection() {
        val report = generate(seed())
        val id = UUID.fromString(report.path("id").asString())
        jdbc.update("update webhook_reliability_reports set verdict = 'FAIL' where id = ?", id)
        assertThatThrownBy { reports.findById(id) }.isInstanceOf(IllegalStateException::class.java)
        val response = get("/api/v1/reliability-reports/$id")
        assertThat(response.statusCode()).isEqualTo(500)
        assertThat(response.body()).doesNotContain("conclusions", "Exception", "select ", "content")
        assertThat(inspections.get()).isEqualTo(1)
    }

    @Test
    fun documentsReportRoutesAndVerdictsInLiveOpenApi() {
        val doc = mapper.readTree(get("/v3/api-docs").body())
        val paths = doc.path("paths")
        assertThat(paths.path("/api/v1/test-runs/{id}/reports").has("post")).isTrue()
        assertThat(paths.path("/api/v1/test-runs/{id}/reports").has("get")).isTrue()
        assertThat(paths.path("/api/v1/reliability-reports/{id}").has("get")).isTrue()
        assertThat(doc.path("components").path("schemas").path("ReliabilityReport").path("properties").size()).isEqualTo(8)
    }

    @Test
    fun upgradesV7WithoutChangingEventsAndEnforcesReportStorageConstraints() {
        val schema = "report_upgrade_" + UUID.randomUUID().toString().replace("-", "")
        val dataSource = checkNotNull(jdbc.dataSource)
        val endpoint = UUID.randomUUID()
        val run = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(run, UUID.randomUUID()))
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("7").load().migrate()
            jdbc.update("insert into $schema.webhook_endpoints (id, name, url) values (?, 'Existing', 'http://localhost:8090/webhooks')", endpoint)
            jdbc.update("insert into $schema.webhook_test_runs (id, endpoint_id, event_id, event_body) values (?, ?, ?, ?)", run, endpoint, event.envelope.id, event.bodyBytes())
            val before = jdbc.queryForMap("select * from $schema.webhook_test_runs")
            val latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load()
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(3)
            latest.validate()
            assertThat(latest.migrate().migrationsExecuted).isZero()
            assertThat(jdbc.queryForMap("select * from $schema.webhook_test_runs").filterKeys { it in before.keys }).usingRecursiveComparison().isEqualTo(before)
            assertThat(jdbc.queryForObject("select indexdef from pg_indexes where schemaname = ? and indexname = ?", String::class.java,
                schema, "webhook_reliability_reports_run_history_idx")).contains("(run_id, generated_at DESC, id DESC)")
            fun insert(runId: UUID = run, verdict: String = "PASS", content: String = "{}", version: Int = 1) =
                jdbc.update("insert into $schema.webhook_reliability_reports (id, run_id, verdict, content, rule_version) values (?, ?, ?, ?::jsonb, ?)",
                    UUID.randomUUID(), runId, verdict, content, version)
            assertThat(insert()).isEqualTo(1)
            assertThatThrownBy { insert(runId = UUID.randomUUID()) }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThatThrownBy { insert(verdict = "UNKNOWN") }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThatThrownBy { insert(version = 0) }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThatThrownBy { insert(content = "[]") }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThatThrownBy { insert(content = """{"large":"${"x".repeat(65536)}"}""") }.isInstanceOf(DataIntegrityViolationException::class.java)
        } finally {
            check(schema.matches(Regex("report_upgrade_[0-9a-f]{32}")))
            jdbc.execute("drop schema if exists $schema cascade")
        }
    }

    private fun seed(scenario: WebhookTestScenario = WebhookTestScenario.HAPPY_PATH, pending: Boolean = false,
        failure: WebhookAttemptFailure? = null): UUID {
        val endpoint = endpoints.create(UUID.randomUUID(), "Private marker", "http://127.0.0.1:${receiver.address.port}/webhooks?token=private-marker").id
        endpointIds.add(endpoint)
        val id = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event, scenario)
        (1..scenario.plannedDeliveries).forEach { number ->
            val attempt = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, number)
            if (!pending) attempts.complete(attempt.id, 10, if (failure != null) null else if (scenario == WebhookTestScenario.INVALID_SIGNATURE) 401 else 204, failure)
        }
        if (!pending) runs.finish(id, if (failure != null || scenario == WebhookTestScenario.INVALID_SIGNATURE) WebhookTestRunStatus.FAILED else WebhookTestRunStatus.HTTP_ACCEPTED)
        return id
    }

    private fun generate(run: UUID): JsonNode {
        val response = post("/api/v1/test-runs/${run.toString().uppercase()}/reports")
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
        val body = json(response)
        assertThat(response.headers().firstValue("Location")).contains("/api/v1/reliability-reports/${body.path("id").asString()}")
        return body
    }

    private fun page(run: UUID, query: String = "") = json(get("/api/v1/test-runs/$run/reports$query"))
    private fun getReport(report: JsonNode) = json(get("/api/v1/reliability-reports/${report.path("id").asString().uppercase()}"))
    private fun json(response: HttpResponse<String>): JsonNode {
        assertThat(response.statusCode()).isIn(200, 201)
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store")
        assertThat(response.body()).doesNotContain("private-marker", "payload", "X-HookFault", "signing_key", "http://")
        return mapper.readTree(response.body())
    }
    private fun post(path: String) = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    private fun get(path: String) = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
}
