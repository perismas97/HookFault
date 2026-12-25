package com.hookfault.verification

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
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(PostgresTestConfiguration::class)
class ReceiverEffectVerificationHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val runs: WebhookTestRunRepository,
    private val endpoints: WebhookEndpointRepository,
    private val attempts: WebhookDeliveryAttemptRepository,
    private val events: WebhookEventFactory,
    private val serializer: WebhookEventSerializer,
    private val service: ReceiverEffectVerificationService,
    private val transactions: TransactionTemplate,
) {
    private data class Snapshot(val mode: String = "SAFE", val processed: Long = 1, val notifications: Long = 1)
    companion object {
        private val snapshots = ConcurrentHashMap<UUID, Snapshot>()
        private val inspections = AtomicInteger()
        private val deliveries = AtomicInteger()
        private val protocol = AtomicBoolean(true)
        private val status = AtomicInteger(200)
        private val keyFile = Files.createTempFile("hookfault-effects-test", ".key")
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
                            val state = snapshots[id] ?: Snapshot(processed = 0, notifications = 0)
                            val bytes = """{"runId":"$id","mode":"${state.mode}","processedEventCount":${state.processed},"welcomeNotificationCount":${state.notifications}}""".toByteArray()
                            if (protocol.get()) it.responseHeaders.set("X-HookFault-Receiver", "demo-v1")
                            it.responseHeaders.set("Content-Type", "application/json")
                            it.sendResponseHeaders(status.get(), bytes.size.toLong())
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
            Files.write(keyFile, ByteArray(32) { it.toByte() })
            registry.add("HOOKFAULT_DEMO_SIGNING_KEY_FILE") { keyFile.toString() }
            registry.add("hookfault.webhooks.allowed-origins") { "http://127.0.0.1:${receiver.address.port}" }
        }

        @JvmStatic
        @AfterAll
        fun stop() { receiver.stop(0); Files.deleteIfExists(keyFile) }
    }

    @LocalServerPort
    private var port = 0
    private val endpointIds = mutableListOf<UUID>()
    private val client = HttpClient.newHttpClient()

    @BeforeEach
    fun resetStub() { snapshots.clear(); inspections.set(0); deliveries.set(0); status.set(200); protocol.set(true) }

    @AfterEach
    fun cleanup() {
        try { assertThat(deliveries.get()).isZero() }
        finally {
            client.close()
            endpointIds.forEach {
                jdbc.update("delete from webhook_delivery_attempts where endpoint_id = ?", it)
                jdbc.update("delete from webhook_test_runs where endpoint_id = ?", it)
                jdbc.update("delete from webhook_endpoints where id = ?", it)
            }
        }
    }

    @Test
    fun verifiesCountersWithoutChangingRunEvidenceAndOrdinaryGetsDoNotInspect() {
        val id = seed()
        val before = jdbc.queryForMap("select status, completed_at from webhook_test_runs where id = ?", id)
        val attemptsBefore = jdbc.queryForList("select * from webhook_delivery_attempts")
        get("/api/v1/test-runs/$id")
        get("/api/v1/test-runs")
        get("/api/v1/test-runs/$id/attempts")
        assertThat(inspections.get()).isZero()
        val result = verify(id)
        assertThat(result.size()).isEqualTo(11)
        assertThat(result.path("status").asString()).isEqualTo("MATCH")
        assertThat(result.path("observed").path("mode").asString()).isEqualTo("SAFE")
        assertThat(result.path("expected").path("welcomeNotificationCount").asLong()).isEqualTo(1)
        assertThat(result.path("inspectionHttpStatus").asInt()).isEqualTo(200)
        assertThat(result.path("checkedAt").isString).isTrue()
        assertThat(inspections.get()).isEqualTo(1)
        assertThat(jdbc.queryForMap("select status, completed_at from webhook_test_runs where id = ?", id)).isEqualTo(before)
        assertThat(jdbc.queryForList("select * from webhook_delivery_attempts")).isEqualTo(attemptsBefore)
    }

    @Test
    fun acceptedDuplicateDeliveriesCanHaveMismatchingEffects() {
        val id = seed(scenario = WebhookTestScenario.DUPLICATE_DELIVERY)
        snapshots[id] = Snapshot("BROKEN", 3, 3)
        val result = verify(id)
        assertThat(result.path("runStatus").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(result.path("status").asString()).isEqualTo("MISMATCH")
        assertThat(result.path("observed").path("welcomeNotificationCount").asLong()).isEqualTo(3)
    }

    @Test
    fun timedOutDeliveryCanStillHaveItsExpectedEffect() {
        val id = seed(failure = WebhookAttemptFailure.TIMEOUT)
        val result = verify(id)
        assertThat(result.path("runStatus").asString()).isEqualTo("FAILED")
        assertThat(result.path("status").asString()).isEqualTo("MATCH")
    }

    @Test
    fun invalidSignatureScenarioUsesAZeroEffectTarget() {
        val id = seed(scenario = WebhookTestScenario.INVALID_SIGNATURE)
        snapshots[id] = Snapshot(processed = 0, notifications = 0)
        val result = verify(id)
        assertThat(result.path("status").asString()).isEqualTo("MATCH")
        assertThat(result.path("expected").path("processedEventCount").asLong()).isZero()
        snapshots[id] = Snapshot()
        assertThat(verify(id).path("status").asString()).isEqualTo("MISMATCH")
    }

    @Test
    fun unfinishedRunsDoNotTriggerAnInspection() {
        val id = seed(pending = true)
        val result = verify(id)
        assertThat(result.path("status").asString()).isEqualTo("UNVERIFIED")
        assertThat(result.path("reason").asString()).isEqualTo("RUN_IN_PROGRESS")
        assertThat(result.path("observed").isNull).isTrue()
        assertThat(inspections.get()).isZero()
    }

    @ParameterizedTest
    @ValueSource(ints = [404, 503])
    fun failedInspectionIsUnverifiedInsteadOfInferredZeroEffects(code: Int) {
        val id = seed()
        status.set(code)
        val result = verify(id)
        assertThat(result.path("status").asString()).isEqualTo("UNVERIFIED")
        assertThat(result.path("observed").isNull).isTrue()
        assertThat(result.path("inspectionHttpStatus").asInt()).isEqualTo(code)
    }

    @Test
    fun missingProtocolMarkerIsNotAcceptedAsEvidence() {
        val id = seed()
        protocol.set(false)
        assertThat(verify(id).path("reason").asString()).isEqualTo("UNSUPPORTED_RECEIVER")
    }

    @Test
    fun readingCurrentStateAfterAResetDoesNotRewriteHistoricalDeliveryRecords() {
        val id = seed()
        assertThat(verify(id).path("status").asString()).isEqualTo("MATCH")
        snapshots[id] = Snapshot(processed = 0, notifications = 0)
        assertThat(verify(id).path("status").asString()).isEqualTo("MISMATCH")
        val stored = mapper.readTree(get("/api/v1/test-runs/$id").body())
        assertThat(stored.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(stored.path("attempts").size()).isEqualTo(1)
    }

    @Test
    fun storedBlockedDestinationsAreUnverifiedWithoutAnyNetworkCall() {
        val id = seed()
        val endpoint = checkNotNull(runs.findById(id)).endpointId
        jdbc.update("update webhook_endpoints set url = ? where id = ?", "http://example.com/webhooks?token=private-marker", endpoint)
        assertThat(verify(id).path("reason").asString()).isEqualTo("DESTINATION_NOT_ALLOWED")
        assertThat(inspections.get()).isZero()
    }

    @Test
    fun unknownIdsAndInvalidIdsHaveSafeApiErrors() {
        assertThat(post("/api/v1/test-runs/${UUID.randomUUID()}/verify-effects").statusCode()).isEqualTo(404)
        assertThat(post("/api/v1/test-runs/1-1-1-1-1/verify-effects").statusCode()).isEqualTo(400)
        assertThat(inspections.get()).isZero()
    }

    @Test
    fun networkInspectionCannotRunInsideAnAmbientDatabaseTransaction() {
        val id = seed()
        transactions.executeWithoutResult {
            assertThatThrownBy { service.verify(id) }.isInstanceOf(IllegalTransactionStateException::class.java)
        }
        assertThat(inspections.get()).isZero()
    }

    @Test
    fun documentsTheLiveVerificationContract() {
        val doc = mapper.readTree(get("/v3/api-docs").body())
        assertThat(doc.path("paths").path("/api/v1/test-runs/{id}/verify-effects").has("post")).isTrue()
        assertThat(doc.path("components").path("schemas").path("ReceiverEffectVerification").path("properties").size()).isEqualTo(11)
    }

    private fun seed(
        scenario: WebhookTestScenario = WebhookTestScenario.HAPPY_PATH,
        pending: Boolean = false, failure: WebhookAttemptFailure? = null,
    ): UUID {
        val endpoint = endpoints.create(UUID.randomUUID(), "Demo", "http://127.0.0.1:${receiver.address.port}/webhooks?token=private-marker").id
        endpointIds.add(endpoint)
        val id = UUID.randomUUID()
        val event = serializer.serialize(events.userCreated(id, UUID.randomUUID()))
        runs.create(id, endpoint, event, scenario)
        val attempt = attempts.start(UUID.randomUUID(), endpoint, id, event.envelope.id, 1)
        if (!pending) {
            attempts.complete(attempt.id, 10, if (failure != null) null else if (scenario == WebhookTestScenario.INVALID_SIGNATURE) 401 else 204, failure)
            runs.finish(id, if (failure != null || scenario == WebhookTestScenario.INVALID_SIGNATURE) WebhookTestRunStatus.FAILED else WebhookTestRunStatus.HTTP_ACCEPTED)
        }
        snapshots[id] = Snapshot()
        return id
    }

    private fun verify(id: UUID): JsonNode {
        val response = post("/api/v1/test-runs/${id.toString().uppercase()}/verify-effects")
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store")
        assertThat(response.body()).doesNotContain("private-marker", "X-HookFault", "event_body", "signing_key")
        return mapper.readTree(response.body())
    }

    private fun post(path: String) = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    private fun get(path: String) = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
}
