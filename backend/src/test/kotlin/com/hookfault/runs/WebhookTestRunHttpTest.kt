package com.hookfault.runs

import com.hookfault.PostgresTestConfiguration
import com.hookfault.endpoints.WebhookEndpointRepository
import com.hookfault.http.MAX_WEBHOOK_RESPONSE_BYTES
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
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
import java.io.IOException
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(PostgresTestConfiguration::class)
class WebhookTestRunHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val endpoints: WebhookEndpointRepository,
) {
    companion object {
        private val testKey = ByteArray(32) { it.toByte() }
        private val directory = Files.createTempDirectory("hookfault-run-http-")
        private val keyFile = Files.write(directory.resolve("test-key"), testKey)
        private val handlers = ConcurrentHashMap<String, HttpHandler>()
        private val bodies = ConcurrentHashMap<String, ByteArray>()
        private val requestBodies = ConcurrentHashMap<HttpExchange, ByteArray>()
        private val bodyHistory = ConcurrentHashMap<String, CopyOnWriteArrayList<ByteArray>>()
        private val signatureHeaders = ConcurrentHashMap<String, List<String>>()
        private val timestampHeaders = ConcurrentHashMap<String, List<String>>()
        private val validSignatures = ConcurrentHashMap<String, Boolean>()
        private val unverifiedPaths = ConcurrentHashMap.newKeySet<String>()
        private val closedPort = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        private val counts = ConcurrentHashMap<String, AtomicInteger>()
        private val executor = Executors.newVirtualThreadPerTaskExecutor()
        private val receiver by lazy {
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                this.executor = WebhookTestRunHttpTest.executor
                createContext("/") { exchange ->
                    try {
                        exchange.use {
                            val path = it.requestURI.path
                            val body = it.requestBody.readAllBytes()
                            requestBodies[it] = body
                            bodies[path] = body
                            bodyHistory.computeIfAbsent(path) { CopyOnWriteArrayList() }.add(body)
                            counts.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
                            val mac = Mac.getInstance("HmacSHA256")
                            mac.init(SecretKeySpec(testKey, "HmacSHA256"))
                            mac.update("${it.requestHeaders.getFirst("X-HookFault-Timestamp")}.".toByteArray())
                            val expected = "v1=${HexFormat.of().formatHex(mac.doFinal(body))}"
                            signatureHeaders[path] = it.requestHeaders["X-HookFault-Signature"]?.toList() ?: emptyList()
                            timestampHeaders[path] = it.requestHeaders["X-HookFault-Timestamp"]?.toList() ?: emptyList()
                            val valid = it.requestHeaders.getFirst("X-HookFault-Signature") == expected
                            validSignatures[path] = valid
                            if (!valid && path !in unverifiedPaths) it.sendResponseHeaders(401, -1)
                            else handlers[path]?.handle(it) ?: it.sendResponseHeaders(404, -1)
                        }
                    } catch (_: IOException) {
                        // The bounded client cancels oversized responses and timed-out calls.
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } finally {
                        requestBodies.remove(exchange)
                    }
                }
                start()
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun configure(registry: DynamicPropertyRegistry) {
            registry.add("HOOKFAULT_DEMO_SIGNING_KEY_FILE") { keyFile.toString() }
            registry.add("hookfault.webhooks.allowed-origins") { "http://127.0.0.1:${receiver.address.port},http://127.0.0.1:$closedPort" }
        }

        @JvmStatic
        @AfterAll
        fun stopReceiver() {
            receiver.stop(0)
            executor.shutdownNow()
            check(executor.awaitTermination(5, TimeUnit.SECONDS))
            Files.deleteIfExists(keyFile)
            Files.deleteIfExists(directory)
        }
    }

    @LocalServerPort
    private var port: Int = 0
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val endpointIds = mutableListOf<UUID>()
    private val paths = mutableListOf<String>()

    @AfterEach
    fun cleanup() {
        client.close()
        endpointIds.forEach {
            jdbc.update("delete from webhook_delivery_attempts where endpoint_id = ?", it)
            jdbc.update("delete from webhook_test_runs where endpoint_id = ?", it)
            jdbc.update("delete from webhook_endpoints where id = ?", it)
        }
        paths.forEach { handlers.remove(it); bodies.remove(it); bodyHistory.remove(it); counts.remove(it) }
        paths.forEach { signatureHeaders.remove(it); timestampHeaders.remove(it); validSignatures.remove(it); unverifiedPaths.remove(it) }
    }

    @Test
    fun executesTheWholeFlowAndReadsItBackWithoutAnotherDelivery() {
        val endpoint = register { it.sendResponseHeaders(204, -1) }
        val response = execute(endpoint)
        assertThat(response.statusCode()).isEqualTo(201)
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store")
        val run = mapper.readTree(response.body())
        val id = UUID.fromString(run.path("id").asString())
        assertThat(response.headers().firstValue("Location")).contains("/api/v1/test-runs/$id")
        assertThat(run.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(run.path("scenario").asString()).isEqualTo("HAPPY_PATH")
        assertThat(run.path("event").path("runId").asString()).isEqualTo(id.toString())
        assertThat(run.path("event").path("type").asString()).isEqualTo("demo.user.created")
        assertThat(run.path("attempt").path("httpStatus").asInt()).isEqualTo(204)
        assertThat(run.path("attempt").path("attemptNumber").asInt()).isEqualTo(1)
        assertThat(run.path("plannedDeliveries").asInt()).isEqualTo(1)
        assertThat(run.path("attempts").size()).isEqualTo(1)
        assertThat(run.path("attempts").first()).isEqualTo(run.path("attempt"))
        val path = paths.single()
        assertThat(jdbc.queryForObject("select event_body from webhook_test_runs where id = ?", ByteArray::class.java, id))
            .isEqualTo(bodies[path])
        assertThat(mapper.readTree(bodies[path])).isEqualTo(run.path("event"))
        repeat(3) {
            val read = get("/api/v1/test-runs/$id")
            assertThat(read.statusCode()).isEqualTo(200)
            assertThat(mapper.readTree(read.body())).isEqualTo(run)
        }
        assertThat(counts[path]?.get()).isEqualTo(1)
        assertThat(response.body()).doesNotContain("X-HookFault", "private-query-marker", "event_body", "secret")
    }

    @Test
    fun duplicateScenarioSendsIdenticalSignedBytesAndPersistsThreeDistinctAttempts() {
        val endpoint = register { it.sendResponseHeaders(204, -1) }
        val response = execute(endpoint, WebhookTestScenario.DUPLICATE_DELIVERY)
        assertThat(response.statusCode()).isEqualTo(201)
        val run = mapper.readTree(response.body())
        val id = UUID.fromString(run.path("id").asString())
        assertThat(run.path("scenario").asString()).isEqualTo("DUPLICATE_DELIVERY")
        assertThat(run.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(run.path("plannedDeliveries").asInt()).isEqualTo(3)
        val attempts = run.path("attempts").values().toList()
        assertThat(attempts.map { it.path("attemptNumber").asInt() }).containsExactly(1, 2, 3)
        assertThat(attempts.map { it.path("id").asString() }.toSet()).hasSize(3)
        assertThat(attempts.map { it.path("httpStatus").asInt() }).containsOnly(204)
        assertThat(run.path("attempt")).isEqualTo(attempts.first())
        val stored = jdbc.queryForObject("select event_body from webhook_test_runs where id = ?", ByteArray::class.java, id)!!
        val received = checkNotNull(bodyHistory[paths.single()])
        assertThat(received).hasSize(3)
        received.forEach {
            assertThat(it).isEqualTo(stored)
            assertThat(mapper.readTree(it)).isEqualTo(run.path("event"))
        }
        assertThat(jdbc.queryForObject("select count(*) from webhook_delivery_attempts where run_id = ?", Long::class.java, id)).isEqualTo(3)
        repeat(3) { assertThat(mapper.readTree(get("/api/v1/test-runs/$id").body())).isEqualTo(run) }
        assertThat(counts[paths.single()]?.get()).isEqualTo(3)
    }

    @Test
    fun duplicateScenarioDoesNotHideAFailedMiddleDeliveryOrAddExtraRequests() {
        val endpoint = register {
            it.sendResponseHeaders(if (counts[it.requestURI.path]?.get() == 2) 500 else 204, -1)
        }
        val run = mapper.readTree(execute(endpoint, WebhookTestScenario.DUPLICATE_DELIVERY).body())
        assertThat(run.path("status").asString()).isEqualTo("FAILED")
        assertThat(run.path("attempts").values().map { it.path("httpStatus").asInt() }).containsExactly(204, 500, 204)
        assertThat(run.path("attempts").values().map { it.path("outcome").asString() }).containsOnly("HTTP_RESPONSE")
        assertThat(counts[paths.single()]?.get()).isEqualTo(3)
    }

    @Test
    fun exposesCompletedAndInProgressDuplicatesWithoutPrematureRunSuccess() {
        val receivedSecond = CountDownLatch(1)
        val release = CountDownLatch(1)
        val endpoint = register {
            if (counts[it.requestURI.path]?.get() == 2) {
                receivedSecond.countDown()
                release.await(15, TimeUnit.SECONDS)
            }
            it.sendResponseHeaders(204, -1)
        }
        val future = client.sendAsync(executeRequest(endpoint, WebhookTestScenario.DUPLICATE_DELIVERY), HttpResponse.BodyHandlers.ofString())
        try {
            assertThat(receivedSecond.await(5, TimeUnit.SECONDS)).isTrue()
            val id = jdbc.queryForObject("select id from webhook_test_runs where endpoint_id = ?", UUID::class.java, endpoint)!!
            val pending = mapper.readTree(get("/api/v1/test-runs/$id").body())
            assertThat(pending.path("status").asString()).isEqualTo("IN_PROGRESS")
            assertThat(pending.path("plannedDeliveries").asInt()).isEqualTo(3)
            assertThat(pending.path("attempts").size()).isEqualTo(2)
            assertThat(pending.path("attempts").values().map { it.path("outcome").asString() })
                .containsExactly("HTTP_RESPONSE", "IN_PROGRESS")
            assertThat(pending.path("attempt").path("httpStatus").asInt()).isEqualTo(204)
            release.countDown()
            val completed = mapper.readTree(future.get(10, TimeUnit.SECONDS).body())
            assertThat(completed.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
            assertThat(completed.path("attempts").size()).isEqualTo(3)
        } finally {
            release.countDown()
            future.get(20, TimeUnit.SECONDS)
        }
    }

    @Test
    fun concurrentHappyAndDuplicateRunsKeepTheirOwnEventsAndAttempts() {
        val endpoint = register { it.sendResponseHeaders(204, -1) }
        val happyFuture = client.sendAsync(executeRequest(endpoint), HttpResponse.BodyHandlers.ofString())
        val duplicateFuture = client.sendAsync(executeRequest(endpoint, WebhookTestScenario.DUPLICATE_DELIVERY), HttpResponse.BodyHandlers.ofString())
        val happy = mapper.readTree(happyFuture.get(10, TimeUnit.SECONDS).body())
        val duplicate = mapper.readTree(duplicateFuture.get(10, TimeUnit.SECONDS).body())
        assertThat(happy.path("id")).isNotEqualTo(duplicate.path("id"))
        assertThat(happy.path("event").path("id")).isNotEqualTo(duplicate.path("event").path("id"))
        for ((run, planned) in listOf(happy to 1, duplicate to 3)) {
            assertThat(run.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
            assertThat(run.path("attempts").size()).isEqualTo(planned)
            assertThat(run.path("plannedDeliveries").asInt()).isEqualTo(planned)
            val matching = checkNotNull(bodyHistory[paths.single()]).count {
                mapper.readTree(it).path("runId").asString() == run.path("id").asString()
            }
            assertThat(matching).isEqualTo(planned)
            assertThat(mapper.readTree(get("/api/v1/test-runs/${run.path("id").asString()}").body())).isEqualTo(run)
        }
        assertThat(counts[paths.single()]?.get()).isEqualTo(4)
    }

    @ParameterizedTest
    @ValueSource(ints = [301, 401, 429, 500])
    fun createsFailedRunsForCompleteNonSuccessResponsesWithoutRetrying(status: Int) {
        val endpoint = register {
            it.responseHeaders.add("Location", "http://example.com/webhooks")
            val body = "do-not-expose-receiver-body".toByteArray()
            it.sendResponseHeaders(status, body.size.toLong())
            it.responseBody.write(body)
        }
        val response = execute(endpoint)
        assertThat(response.statusCode()).isEqualTo(201)
        val run = mapper.readTree(response.body())
        assertThat(run.path("status").asString()).isEqualTo("FAILED")
        assertThat(run.path("attempt").path("outcome").asString()).isEqualTo("HTTP_RESPONSE")
        assertThat(run.path("attempt").path("httpStatus").asInt()).isEqualTo(status)
        assertThat(response.body()).doesNotContain("do-not-expose-receiver-body", "example.com")
        assertThat(counts[paths.single()]?.get()).isEqualTo(1)
    }

    @Test
    fun doesNotReportAcceptanceForAnOversized200Response() {
        val endpoint = register { it.sendResponseHeaders(200, 0); it.responseBody.write(ByteArray(MAX_WEBHOOK_RESPONSE_BYTES + 1)) }
        val run = mapper.readTree(execute(endpoint).body())
        assertThat(run.path("status").asString()).isEqualTo("FAILED")
        assertThat(run.path("attempt").path("httpStatus").asInt()).isEqualTo(200)
        assertThat(run.path("attempt").path("failureReason").asString()).isEqualTo("RESPONSE_TOO_LARGE")
    }

    @Test
    fun recordsATimeoutAsAFailedRunNotASuccessfulDelivery() {
        val release = CountDownLatch(1)
        val endpoint = register { release.await(10, TimeUnit.SECONDS) }
        try {
            val response = execute(endpoint)
            assertThat(response.statusCode()).isEqualTo(201)
            val run = mapper.readTree(response.body())
            assertThat(run.path("status").asString()).isEqualTo("FAILED")
            assertThat(run.path("attempt").path("httpStatus").isNull).isTrue()
            assertThat(run.path("attempt").path("failureReason").asString()).isEqualTo("TIMEOUT")
        } finally {
            release.countDown()
        }
    }

    @Test
    fun exposesACommittedInProgressRunWhileTheHttpCallIsWaiting() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val endpoint = register { received.countDown(); release.await(10, TimeUnit.SECONDS); it.sendResponseHeaders(204, -1) }
        val future = client.sendAsync(executeRequest(endpoint), HttpResponse.BodyHandlers.ofString())
        try {
            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue()
            val id = jdbc.queryForObject("select id from webhook_test_runs where endpoint_id = ?", UUID::class.java, endpoint)!!
            val pending = mapper.readTree(get("/api/v1/test-runs/$id").body())
            assertThat(pending.path("status").asString()).isEqualTo("IN_PROGRESS")
            assertThat(pending.path("completedAt").isNull).isTrue()
            assertThat(pending.path("attempt").path("outcome").asString()).isEqualTo("IN_PROGRESS")
            release.countDown()
            assertThat(mapper.readTree(future.get(5, TimeUnit.SECONDS).body()).path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        } finally {
            release.countDown()
            future.get(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun concurrentPostsProduceIndependentRunsAndEvents() {
        val endpoint = register { it.sendResponseHeaders(204, -1) }
        val futures = (1..4).map { client.sendAsync(executeRequest(endpoint), HttpResponse.BodyHandlers.ofString()) }
        val runs = futures.map { mapper.readTree(it.get(10, TimeUnit.SECONDS).body()) }
        assertThat(runs.map { it.path("id").asString() }.toSet()).hasSize(4)
        assertThat(runs.map { it.path("event").path("id").asString() }.toSet()).hasSize(4)
        assertThat(runs.map { it.path("event").path("payload").path("userId").asString() }.toSet()).hasSize(4)
        assertThat(runs.map { it.path("status").asString() }).containsOnly("HTTP_ACCEPTED")
        assertThat(counts[paths.single()]?.get()).isEqualTo(4)
    }

    @Test
    fun missingAndDisallowedEndpointsDoNotCreateRunsOrAttempts() {
        val before = jdbc.queryForObject("select count(*) from webhook_test_runs", Long::class.java)
        val missing = execute(UUID.randomUUID())
        assertThat(missing.statusCode()).isEqualTo(404)
        val blocked = endpoints.create(UUID.randomUUID(), "Old", "http://example.com/webhooks").also { endpointIds.add(it.id) }
        val rejected = execute(blocked.id)
        assertThat(rejected.statusCode()).isEqualTo(400)
        assertThat(mapper.readTree(rejected.body()).path("code").asString()).isEqualTo("DESTINATION_NOT_ALLOWED")
        assertThat(jdbc.queryForObject("select count(*) from webhook_test_runs", Long::class.java)).isEqualTo(before)
    }

    @Test
    fun invalidSignatureIsReallyDifferentWhileTheBodyAndTimestampRemainValid() {
        val endpoint = register { it.sendResponseHeaders(204, -1) }
        val response = execute(endpoint, WebhookTestScenario.INVALID_SIGNATURE)
        assertThat(response.statusCode()).isEqualTo(201)
        val run = mapper.readTree(response.body())
        val id = UUID.fromString(run.path("id").asString())
        assertThat(run.path("status").asString()).isEqualTo("FAILED")
        assertThat(run.path("signatureReaction").asString()).isEqualTo("REJECTED_WITH_401")
        assertThat(run.path("plannedDeliveries").asInt()).isEqualTo(1)
        assertThat(run.path("attempts").size()).isEqualTo(1)
        assertThat(run.path("attempt").path("outcome").asString()).isEqualTo("HTTP_RESPONSE")
        assertThat(run.path("attempt").path("httpStatus").asInt()).isEqualTo(401)
        assertThat(run.path("attempt").path("failureReason").isNull).isTrue()
        assertFaultHeaders(paths.single())
        assertThat(jdbc.queryForObject("select event_body from webhook_test_runs where id = ?", ByteArray::class.java, id))
            .isEqualTo(bodies[paths.single()])
        assertThat(mapper.readTree(bodies[paths.single()])).isEqualTo(run.path("event"))
        repeat(2) { assertThat(mapper.readTree(get("/api/v1/test-runs/$id").body())).isEqualTo(run) }
        assertThat(counts[paths.single()]?.get()).isEqualTo(1)
        assertThat(response.body()).doesNotContain(signatureHeaders[paths.single()]!!.single(), "X-HookFault-Signature", "private-query-marker")
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 204, 299, 403, 404, 429, 500, 503])
    fun recordsAcceptanceAndOtherResponsesWithoutClaimingSignatureValidation(status: Int) {
        val endpoint = register(verifySignature = false) { it.sendResponseHeaders(status, -1) }
        val response = execute(endpoint, WebhookTestScenario.INVALID_SIGNATURE)
        assertThat(response.statusCode()).isEqualTo(201)
        val run = mapper.readTree(response.body())
        assertThat(run.path("signatureReaction").asString()).isEqualTo(if (status in 200..299) "ACCEPTED_WITH_2XX" else "OTHER_HTTP_RESPONSE")
        assertThat(run.path("status").asString()).isEqualTo(if (status in 200..299) "HTTP_ACCEPTED" else "FAILED")
        assertThat(run.path("attempt").path("httpStatus").asInt()).isEqualTo(status)
        assertThat(run.path("attempt").path("outcome").asString()).isEqualTo("HTTP_RESPONSE")
        assertFaultHeaders(paths.single())
        assertThat(counts[paths.single()]?.get()).isEqualTo(1)
    }

    @Test
    fun anInvalidSignatureTimeoutIsNotRecordedAsAnExplicitRejection() {
        val release = CountDownLatch(1)
        val endpoint = register(verifySignature = false) { release.await(10, TimeUnit.SECONDS) }
        try {
            val run = mapper.readTree(execute(endpoint, WebhookTestScenario.INVALID_SIGNATURE).body())
            assertThat(run.path("signatureReaction").asString()).isEqualTo("DELIVERY_FAILURE")
            assertThat(run.path("attempt").path("httpStatus").isNull).isTrue()
            assertThat(run.path("attempt").path("failureReason").asString()).isEqualTo("TIMEOUT")
            assertThat(run.path("status").asString()).isEqualTo("FAILED")
            assertFaultHeaders(paths.single())
            assertThat(counts[paths.single()]?.get()).isEqualTo(1)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun anIncompleteOversized401IsNotConfusedWithACompleteRejection() {
        val endpoint = register(verifySignature = false) {
            it.sendResponseHeaders(401, 0)
            it.responseBody.write(ByteArray(MAX_WEBHOOK_RESPONSE_BYTES + 1))
        }
        val run = mapper.readTree(execute(endpoint, WebhookTestScenario.INVALID_SIGNATURE).body())
        assertThat(run.path("signatureReaction").asString()).isEqualTo("DELIVERY_FAILURE")
        assertThat(run.path("attempt").path("httpStatus").asInt()).isEqualTo(401)
        assertThat(run.path("attempt").path("failureReason").asString()).isEqualTo("RESPONSE_TOO_LARGE")
        assertThat(run.path("status").asString()).isEqualTo("FAILED")
        assertFaultHeaders(paths.single())
    }

    @Test
    fun anUnavailableReceiverHasNoInventedSignatureRejection() {
        val endpoint = endpoints.create(UUID.randomUUID(), "Unavailable", "http://127.0.0.1:$closedPort/webhooks")
            .also { endpointIds.add(it.id) }
        val run = mapper.readTree(execute(endpoint.id, WebhookTestScenario.INVALID_SIGNATURE).body())
        assertThat(run.path("signatureReaction").asString()).isEqualTo("DELIVERY_FAILURE")
        assertThat(run.path("attempt").path("httpStatus").isNull).isTrue()
        assertThat(run.path("attempt").path("failureReason").asString()).isEqualTo("NETWORK_ERROR")
        assertThat(run.path("attempts").size()).isEqualTo(1)
    }

    @Test
    fun anUnfinishedInvalidSignatureRunHasOnlyPendingEvidence() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val endpoint = register(verifySignature = false) {
            received.countDown()
            release.await(10, TimeUnit.SECONDS)
            it.sendResponseHeaders(401, -1)
        }
        val future = client.sendAsync(executeRequest(endpoint, WebhookTestScenario.INVALID_SIGNATURE), HttpResponse.BodyHandlers.ofString())
        try {
            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue()
            val id = jdbc.queryForObject("select id from webhook_test_runs where endpoint_id = ?", UUID::class.java, endpoint)!!
            val pending = mapper.readTree(get("/api/v1/test-runs/$id").body())
            assertThat(pending.path("status").asString()).isEqualTo("IN_PROGRESS")
            assertThat(pending.path("signatureReaction").asString()).isEqualTo("PENDING")
            release.countDown()
            assertThat(mapper.readTree(future.get(5, TimeUnit.SECONDS).body()).path("signatureReaction").asString()).isEqualTo("REJECTED_WITH_401")
        } finally {
            release.countDown()
            future.get(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun concurrentValidAndInvalidRunsKeepTheirOwnReactions() {
        val endpoint = register { it.sendResponseHeaders(204, -1) }
        val valid = client.sendAsync(executeRequest(endpoint), HttpResponse.BodyHandlers.ofString())
        val invalid = client.sendAsync(executeRequest(endpoint, WebhookTestScenario.INVALID_SIGNATURE), HttpResponse.BodyHandlers.ofString())
        val accepted = mapper.readTree(valid.get(10, TimeUnit.SECONDS).body())
        val rejected = mapper.readTree(invalid.get(10, TimeUnit.SECONDS).body())
        assertThat(accepted.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(accepted.path("signatureReaction").isNull).isTrue()
        assertThat(rejected.path("status").asString()).isEqualTo("FAILED")
        assertThat(rejected.path("signatureReaction").asString()).isEqualTo("REJECTED_WITH_401")
        assertThat(accepted.path("event").path("id")).isNotEqualTo(rejected.path("event").path("id"))
        for (run in listOf(accepted, rejected)) {
            assertThat(mapper.readTree(get("/api/v1/test-runs/${run.path("id").asString()}").body())).isEqualTo(run)
        }
        assertThat(counts[paths.single()]?.get()).isEqualTo(2)
    }

    @Test
    fun retriesTransientResponsesWithBoundedWaitsAndReadsEveryPersistedAttempt() {
        val receivedAt = CopyOnWriteArrayList<Long>()
        val timestamps = CopyOnWriteArrayList<Long>()
        val number = AtomicInteger()
        val endpoint = register {
            receivedAt.add(System.nanoTime())
            timestamps.add(it.requestHeaders.getFirst("X-HookFault-Timestamp").toLong())
            it.sendResponseHeaders(if (number.incrementAndGet() <= 2) 500 else 204, -1)
        }
        val response = execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE)
        assertThat(response.statusCode()).isEqualTo(201)
        val run = mapper.readTree(response.body())
        assertThat(run.path("status").asString()).isEqualTo("HTTP_ACCEPTED")
        assertThat(run.path("retryOutcome").asString()).isEqualTo("DELIVERED")
        assertThat(run.path("signatureReaction").isNull).isTrue()
        assertThat(run.path("plannedDeliveries").asInt()).isEqualTo(1)
        assertThat(run.path("maxAttempts").asInt()).isEqualTo(3)
        assertThat(run.path("attempts").values().map { it.path("httpStatus").asInt() }).containsExactly(500, 500, 204)
        assertThat(run.path("attempt")).isEqualTo(run.path("attempts").first())
        assertThat(receivedAt).hasSize(3)
        assertThat(TimeUnit.NANOSECONDS.toMillis(receivedAt[1] - receivedAt[0])).isGreaterThanOrEqualTo(475)
        assertThat(TimeUnit.NANOSECONDS.toMillis(receivedAt[2] - receivedAt[1])).isGreaterThanOrEqualTo(975)
        assertThat(timestamps.last()).isGreaterThan(timestamps.first())
        val original = bodies[paths.single()]
        bodyHistory[paths.single()]!!.forEach { assertThat(it).isEqualTo(original) }
        val id = UUID.fromString(run.path("id").asString())
        assertThat(jdbc.queryForObject("select event_body from webhook_test_runs where id = ?", ByteArray::class.java, id))
            .isEqualTo(original)
        assertThat(mapper.readTree(get("/api/v1/test-runs/$id").body())).isEqualTo(run)
        assertThat(number.get()).isEqualTo(3)
        assertThat(response.body()).doesNotContain("private-query-marker", "X-HookFault-Signature", "event_body")
    }

    @Test
    fun exhaustingRetriesHasAStoredTerminalOutcomeAndNeverSendsAFourthRequest() {
        val endpoint = register { it.sendResponseHeaders(503, -1) }
        val run = mapper.readTree(execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE).body())
        assertThat(run.path("status").asString()).isEqualTo("FAILED")
        assertThat(run.path("retryOutcome").asString()).isEqualTo("EXHAUSTED")
        assertThat(run.path("completedAt").isNull).isFalse()
        assertThat(run.path("attempts").size()).isEqualTo(3)
        assertThat(run.path("attempts").values().map { it.path("attemptNumber").asInt() }).containsExactly(1, 2, 3)
        assertThat(mapper.readTree(get("/api/v1/test-runs/${run.path("id").asString()}").body())).isEqualTo(run)
        assertThat(counts[paths.single()]?.get()).isEqualTo(3)
    }

    @ParameterizedTest
    @ValueSource(ints = [204, 301, 401, 403, 422, 501])
    fun acceptedResponsesAndPermanentRejectionsNeverAddRetries(status: Int) {
        val endpoint = register { it.sendResponseHeaders(status, -1) }
        val run = mapper.readTree(execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE).body())
        assertThat(run.path("retryOutcome").asString()).isEqualTo(if (status == 204) "DELIVERED" else "NON_RETRYABLE")
        assertThat(run.path("status").asString()).isEqualTo(if (status == 204) "HTTP_ACCEPTED" else "FAILED")
        assertThat(run.path("attempts").size()).isEqualTo(1)
        assertThat(counts[paths.single()]?.get()).isEqualTo(1)
    }

    @Test
    fun anOversized500ResponseIsNotMistakenForARetryableCompleteResponse() {
        val endpoint = register {
            val oversized = ByteArray(MAX_WEBHOOK_RESPONSE_BYTES + 1)
            it.sendResponseHeaders(500, oversized.size.toLong())
            it.responseBody.write(oversized)
        }
        val run = mapper.readTree(execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE).body())
        assertThat(run.path("retryOutcome").asString()).isEqualTo("NON_RETRYABLE")
        assertThat(run.path("attempt").path("failureReason").asString()).isEqualTo("RESPONSE_TOO_LARGE")
        assertThat(run.path("attempt").path("httpStatus").asInt()).isEqualTo(500)
        assertThat(counts[paths.single()]?.get()).isEqualTo(1)
    }

    @Test
    fun aTimedOutFirstResponseCanBeFollowedByAnAcceptedRetry() {
        val number = AtomicInteger()
        val endpoint = register {
            if (number.incrementAndGet() == 1) Thread.sleep(6_000)
            it.sendResponseHeaders(204, -1)
        }
        val run = mapper.readTree(execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE).body())
        assertThat(run.path("retryOutcome").asString()).isEqualTo("DELIVERED")
        assertThat(run.path("attempts").size()).isEqualTo(2)
        assertThat(run.path("attempts")[0].path("failureReason").asString()).isEqualTo("TIMEOUT")
        assertThat(run.path("attempts")[1].path("httpStatus").asInt()).isEqualTo(204)
        assertThat(number.get()).isEqualTo(2)
    }

    @Test
    fun connectionFailuresAreBoundedAndRemainDistinctFromHttpRejections() {
        val endpoint = endpoints.create(UUID.randomUUID(), "Offline", "http://127.0.0.1:$closedPort/webhooks").id
        endpointIds.add(endpoint)
        val run = mapper.readTree(execute(endpoint, WebhookTestScenario.TRANSIENT_FAILURE).body())
        assertThat(run.path("retryOutcome").asString()).isEqualTo("EXHAUSTED")
        assertThat(run.path("attempts").size()).isEqualTo(3)
        run.path("attempts").values().forEach {
            assertThat(it.path("failureReason").asString()).isEqualTo("NETWORK_ERROR")
            assertThat(it.path("httpStatus").isNull).isTrue()
        }
    }

    @Test
    fun inspectionDuringARetryShowsPendingEvidenceAndDoesNotTriggerMoreSends() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val number = AtomicInteger()
        val endpoint = register {
            if (number.incrementAndGet() == 1) it.sendResponseHeaders(500, -1)
            else {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                it.sendResponseHeaders(204, -1)
            }
        }
        val future = client.sendAsync(executeRequest(endpoint, WebhookTestScenario.TRANSIENT_FAILURE), HttpResponse.BodyHandlers.ofString())
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue()
            val id = mapper.readTree(checkNotNull(bodies[paths.single()])).path("runId").asString()
            val pending = mapper.readTree(get("/api/v1/test-runs/$id").body())
            assertThat(pending.path("status").asString()).isEqualTo("IN_PROGRESS")
            assertThat(pending.path("retryOutcome").asString()).isEqualTo("PENDING")
            assertThat(pending.path("attempts").size()).isEqualTo(2)
            assertThat(pending.path("attempts")[0].path("httpStatus").asInt()).isEqualTo(500)
            assertThat(pending.path("attempts")[1].path("outcome").asString()).isEqualTo("IN_PROGRESS")
            val history = mapper.readTree(get("/api/v1/test-runs/$id/attempts?limit=1&offset=1").body())
            assertThat(history.path("items").size()).isEqualTo(1)
            assertThat(history.path("items").first().path("attemptNumber").asInt()).isEqualTo(2)
            assertThat(history.path("items").first().path("outcome").asString()).isEqualTo("IN_PROGRESS")
            assertThat(history.path("hasMore").asBoolean()).isFalse()
            val metadata = mapper.readTree(get("/api/v1/test-runs?limit=1").body()).path("items").first()
            assertThat(metadata.path("id").asString()).isEqualTo(id)
            assertThat(metadata.path("status").asString()).isEqualTo("IN_PROGRESS")
            assertThat(number.get()).isEqualTo(2)
        } finally {
            release.countDown()
        }
        assertThat(mapper.readTree(future.get(10, TimeUnit.SECONDS).body()).path("retryOutcome").asString()).isEqualTo("DELIVERED")
        assertThat(number.get()).isEqualTo(2)
    }

    @Test
    fun concurrentRetryRunsKeepTheirOwnEventIdentityAndAttemptSequences() {
        val perRun = ConcurrentHashMap<String, AtomicInteger>()
        val endpoint = register {
            val runId = mapper.readTree(checkNotNull(requestBodies[it])).path("runId").asString()
            val number = perRun.computeIfAbsent(runId) { AtomicInteger() }.incrementAndGet()
            it.sendResponseHeaders(if (number < 3) 500 else 204, -1)
        }
        val first = client.sendAsync(executeRequest(endpoint, WebhookTestScenario.TRANSIENT_FAILURE), HttpResponse.BodyHandlers.ofString())
        val second = client.sendAsync(executeRequest(endpoint, WebhookTestScenario.TRANSIENT_FAILURE), HttpResponse.BodyHandlers.ofString())
        val results = listOf(first, second).map { mapper.readTree(it.get(15, TimeUnit.SECONDS).body()) }
        assertThat(results.map { it.path("id").asString() }.toSet()).hasSize(2)
        results.forEach { run ->
            assertThat(run.path("retryOutcome").asString()).isEqualTo("DELIVERED")
            assertThat(run.path("attempts").values().map { it.path("attemptNumber").asInt() }).containsExactly(1, 2, 3)
            assertThat(jdbc.queryForObject("select count(*) from webhook_delivery_attempts where run_id = ?",
                Long::class.java, UUID.fromString(run.path("id").asString()))).isEqualTo(3)
        }
        assertThat(counts[paths.single()]?.get()).isEqualTo(6)
    }

    private fun assertFaultHeaders(path: String) {
        assertThat(validSignatures[path]).isFalse()
        assertThat(signatureHeaders[path]).hasSize(1)
        assertThat(signatureHeaders[path]!!.single()).matches("v1=[0-9a-f]{64}")
        assertThat(timestampHeaders[path]).hasSize(1)
        val timestamp = timestampHeaders[path]!!.single().toLong()
        assertThat(timestamp).isBetween(Instant.now().epochSecond - 30, Instant.now().epochSecond + 30)
    }

    @Test
    fun documentsTheLiveRunApiAndItsSafeResponseShape() {
        val doc = mapper.readTree(get("/v3/api-docs").body())
        val paths = doc.path("paths")
        assertThat(paths.size()).isEqualTo(8)
        assertThat(paths.has("/api/v1/test-runs/{id}/verify-effects")).isTrue()
        assertThat(paths.has("/api/v1/test-runs/{id}")).isTrue()
        assertThat(paths.has("/api/v1/test-runs/{id}/attempts")).isTrue()
        assertThat(paths.path("/api/v1/test-runs").has("get")).isTrue()
        val responses = paths.path("/api/v1/test-runs").path("post").path("responses")
        for (code in listOf("201", "400", "404", "413", "415", "500", "503")) assertThat(responses.has(code)).isTrue()
        val schemas = doc.path("components").path("schemas")
        assertThat(schemas.path("WebhookTestRunResponse").path("properties").size()).isEqualTo(15)
        assertThat(schemas.path("WebhookTestRunResponse").path("properties").has("signatureReaction")).isTrue()
        assertThat(schemas.path("WebhookTestRunResponse").path("properties").has("retryOutcome")).isTrue()
        assertThat(schemas.path("WebhookTestRunResponse").path("properties").has("maxAttempts")).isTrue()
        assertThat(schemas.path("TestRunAttemptResponse").path("properties").size()).isEqualTo(9)
        assertThat(schemas.path("WebhookTestRunSummary").path("properties").size()).isEqualTo(10)
        assertThat(schemas.path("WebhookTestRunListResponse").path("properties").size()).isEqualTo(4)
        assertThat(schemas.path("TestRunAttemptListResponse").path("properties").size()).isEqualTo(5)
        assertThat(schemas.path("ExecuteWebhookTestRunRequest").path("properties").path("endpointId").path("format").asString()).isEqualTo("uuid")
        assertThat(schemas.path("ExecuteWebhookTestRunRequest").path("additionalProperties").isBoolean).isTrue()
        assertThat(schemas.path("ExecuteWebhookTestRunRequest").path("additionalProperties").asBoolean()).isFalse()
        val scenarioProperty = schemas.path("ExecuteWebhookTestRunRequest").path("properties").path("scenario")
        val scenarioRef = scenarioProperty.path("\$ref").asString()
        val scenarioSchema = if (scenarioRef.isEmpty()) scenarioProperty else schemas.path(scenarioRef.substringAfterLast('/'))
        assertThat(scenarioSchema.path("enum").values().map { it.asString() }).containsExactly("HAPPY_PATH", "DUPLICATE_DELIVERY", "INVALID_SIGNATURE", "OUT_OF_ORDER", "TRANSIENT_FAILURE")
    }

    private fun register(verifySignature: Boolean = true, handler: HttpHandler): UUID {
        val path = "/receiver-${UUID.randomUUID()}"
        paths.add(path)
        handlers[path] = handler
        if (!verifySignature) unverifiedPaths.add(path)
        val response = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/webhook-endpoints"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(mapOf("name" to "Test receiver",
                "url" to "http://127.0.0.1:${receiver.address.port}$path?token=private-query-marker")))).build(), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).isEqualTo(201)
        return UUID.fromString(mapper.readTree(response.body()).path("id").asString()).also { endpointIds.add(it) }
    }

    private fun executeRequest(endpoint: UUID, scenario: WebhookTestScenario? = null) = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/test-runs"))
        .header("Content-Type", "application/json").timeout(Duration.ofSeconds(25))
        .POST(HttpRequest.BodyPublishers.ofString(if (scenario == null) """{"endpointId":"$endpoint"}"""
            else """{"endpointId":"$endpoint","scenario":"${scenario.name}"}""")).build()

    private fun execute(endpoint: UUID, scenario: WebhookTestScenario? = null): HttpResponse<String> =
        client.send(executeRequest(endpoint, scenario), HttpResponse.BodyHandlers.ofString())

    private fun get(path: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString(),
    )
}
