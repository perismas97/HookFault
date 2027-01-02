package com.hookfault.receiver

import com.hookfault.receiver.events.DemoEventProcessor
import com.hookfault.receiver.events.DemoUserCreated
import com.hookfault.receiver.events.DEMO_RESPONSE_DELAY_MILLIS
import com.hookfault.receiver.events.ReceiverFault
import com.hookfault.receiver.events.ReceiverFaultProfile
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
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
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = ["hookfault.receiver.mode=SAFE"])
@Import(ReceiverPostgresTestConfiguration::class)
class SignedWebhookHttpTest @Autowired internal constructor(
    private val jdbc: JdbcTemplate,
    private val processor: DemoEventProcessor,
    private val transactions: TransactionTemplate,
    private val objectMapper: ObjectMapper,
) {
    companion object {
        private val testKey = ByteArray(32) { it.toByte() }
        private val keyFile = Files.createTempFile("hookfault-receiver-test", ".key")

        @JvmStatic
        @DynamicPropertySource
        fun configureSigningKey(registry: DynamicPropertyRegistry) {
            Files.write(keyFile, testKey)
            registry.add("HOOKFAULT_DEMO_SIGNING_KEY_FILE") { keyFile.toString() }
        }

        @JvmStatic
        @AfterAll
        fun removeKeyFile() {
            Files.deleteIfExists(keyFile)
        }
    }

    @LocalServerPort
    private var port: Int = 0
    private val runId = UUID.randomUUID()
    private val eventId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val body = eventBody()

    @Test
    fun acceptsVerifiedRawBytesAndRecordsExactlyOneWelcomeNotification() {
        val response = send(signedRequest().build())
        assertThat(response.statusCode()).isEqualTo(204)
        assertThat(response.body()).isEmpty()
        assertCounts(1, 1)
        assertThat(jdbc.queryForObject(
            "select user_id from hookfault_receiver.welcome_notifications where run_id = ? and event_id = ?",
            UUID::class.java, runId, eventId,
        )).isEqualTo(userId)
    }

    @Test
    fun retriesWithANewSignatureDoNotRepeatTheAction() {
        val timestamp = Instant.now().minusSeconds(1)
        assertThat(send(signedRequest(sentAt = timestamp).build()).statusCode()).isEqualTo(204)
        assertThat(send(signedRequest(sentAt = timestamp.plusSeconds(1)).build()).statusCode()).isEqualTo(204)
        assertCounts(1, 1)
    }

    @Test
    fun concurrentDeliveriesCreateOnlyOneNotification() {
        val workers = 8
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workers)
        try {
            val futures = (1..workers).map {
                executor.submit<Int> {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    send(signedRequest().build()).statusCode()
                }
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue()
            start.countDown()
            assertThat(futures.map { it.get(15, TimeUnit.SECONDS) }).containsOnly(204)
            assertCounts(1, 1)
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun theSameEventIdInADifferentRunIsIndependent() {
        val otherRun = UUID.randomUUID()
        assertThat(send(signedRequest().build()).statusCode()).isEqualTo(204)
        assertThat(send(signedRequest(bytes = eventBody(run = otherRun)).build()).statusCode()).isEqualTo(204)
        assertCounts(1, 1)
        assertCounts(1, 1, otherRun)
    }

    @Test
    fun inspectsEmptyRunsAndResetIsIdempotent() {
        assertRunSnapshot(runId, 0, 0)
        repeat(2) {
            val response = send(runRequest(runId).DELETE().build())
            assertThat(response.statusCode()).isEqualTo(204)
            assertThat(response.body()).isEmpty()
        }
        assertRunSnapshot(runId, 0, 0)
    }

    @Test
    fun resetsOnlyTheSelectedRunAndAllowsItsEventToBeProcessedAgain() {
        val otherRun = UUID.randomUUID()
        val first = signedRequest().build()
        val second = signedRequest(bytes = eventBody(run = otherRun)).build()
        assertThat(send(first).statusCode()).isEqualTo(204)
        assertThat(send(first).statusCode()).isEqualTo(204)
        assertThat(send(second).statusCode()).isEqualTo(204)
        assertRunSnapshot(runId, 1, 1)
        assertRunSnapshot(otherRun, 1, 1)

        assertThat(send(runRequest(runId).DELETE().build()).statusCode()).isEqualTo(204)
        assertRunSnapshot(runId, 0, 0)
        assertRunSnapshot(otherRun, 1, 1)

        assertThat(send(first).statusCode()).isEqualTo(204)
        assertRunSnapshot(runId, 1, 1)
        assertRunSnapshot(otherRun, 1, 1)
    }

    @Test
    fun resetWaitsForAnInFlightDeliveryForTheSameRun() {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().use { client ->
            lateinit var reset: java.util.concurrent.CompletableFuture<HttpResponse<String>>
            transactions.executeWithoutResult {
                processor.process(DemoUserCreated(runId, eventId, userId))
                reset = client.sendAsync(runRequest(runId).DELETE().build(), HttpResponse.BodyHandlers.ofString())

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var waiting = false
                while (!waiting && !reset.isDone && System.nanoTime() < deadline) {
                    waiting = jdbc.queryForObject(
                        """
                        SELECT EXISTS (
                            SELECT 1 FROM pg_locks
                            WHERE locktype = 'advisory' AND NOT granted
                              AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                        )
                        """.trimIndent(),
                        Boolean::class.java,
                    ) == true
                    if (!waiting) Thread.sleep(25)
                }
                assertThat(waiting).isTrue()
                val otherRun = UUID.randomUUID()
                assertThat(send(signedRequest(bytes = eventBody(run = otherRun)).build()).statusCode()).isEqualTo(204)
                assertRunSnapshot(otherRun, 1, 1)
            }

            assertThat(reset.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(204)
            assertRunSnapshot(runId, 0, 0)
        }
    }

    @Test
    fun rollbackReleasesTheClaimAndTheNextDeliveryCanProcessIt() {
        transactions.executeWithoutResult { transaction ->
            processor.process(DemoUserCreated(runId, eventId, userId))
            assertCounts(1, 1)
            transaction.setRollbackOnly()
        }
        assertCounts(0, 0)
        assertThat(send(signedRequest().build()).statusCode()).isEqualTo(204)
        assertCounts(1, 1)
    }

    @Test
    fun signedInvalidEventsAreRejectedBeforeClaimingTheEvent() {
        val invalid = body.toString(Charsets.UTF_8)
            .replace("demo.user.created", "demo.unknown").toByteArray(Charsets.UTF_8)
        val response = send(signedRequest(bytes = invalid).build())
        assertThat(response.statusCode()).isEqualTo(400)
        assertCounts(0, 0)
        assertThat(send(signedRequest().build()).statusCode()).isEqualTo(204)
        assertCounts(1, 1)
    }

    @Test
    fun rejectsUnsignedRequests() {
        assertRejected(send(request(body).build()))
    }

    @Test
    fun rejectsStaleRequestsEvenWithACorrectSignature() {
        assertRejected(send(signedRequest(sentAt = Instant.now().minusSeconds(600)).build()))
    }

    @Test
    fun rejectsDuplicateAuthenticationHeaders() {
        val duplicateTimestamp = signedRequest().header("X-HookFault-Timestamp", Instant.now().epochSecond.toString())
        val duplicateSignature = signedRequest().header("X-HookFault-Signature", "v1=" + "ab".repeat(32))
        assertRejected(send(duplicateTimestamp.build()))
        assertRejected(send(duplicateSignature.build()))
    }

    @Test
    fun rejectsAChangedBodyWithoutEchoingIt() {
        val response = send(signedRequest().POST(HttpRequest.BodyPublishers.ofString("""{"message":"not-for-echo"}""")).build())
        assertRejected(response)
        assertThat(response.body()).doesNotContain("not-for-echo")
    }

    @Test
    fun temporaryFailuresStopAfterTwoDeliveriesAndDoNotProcessTheFailedEvents() {
        val path = "/webhooks/temporary-failure"
        repeat(2) { index ->
            val response = send(signedRequest(path = path).build())
            assertThat(response.statusCode()).isEqualTo(500)
            assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .startsWith("application/problem+json")
            assertThat(objectMapper.readTree(response.body()).path("detail").asString())
                .isEqualTo("Simulated temporary receiver failure.")
            assertRunSnapshot(runId, 0, 0)
            assertFaultSnapshot(runId, index + 1, 0)
        }
        repeat(3) { assertThat(send(signedRequest(path = path).build()).statusCode()).isEqualTo(204) }
        assertRunSnapshot(runId, 1, 1)
        assertFaultSnapshot(runId, 2, 0)
    }

    @Test
    fun concurrentDeliveriesConsumeExactlyTheFixedFailureBudget() {
        val workers = 8
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(workers).use { executor ->
            val futures = (1..workers).map {
                executor.submit<Int> {
                    check(start.await(10, TimeUnit.SECONDS))
                    send(signedRequest(path = "/webhooks/temporary-failure").build()).statusCode()
                }
            }
            start.countDown()
            val statuses = futures.map { it.get(15, TimeUnit.SECONDS) }
            assertThat(statuses.count { it == 500 }).isEqualTo(2)
            assertThat(statuses.count { it == 204 }).isEqualTo(6)
        }
        assertFaultSnapshot(runId, 2, 0)
        assertRunSnapshot(runId, 1, 1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["/webhooks/temporary-failure", "/webhooks/slow-response"])
    fun faultsNeverBypassAuthenticationValidationOrBodyLimits(path: String) {
        val unsigned = request(body, path).build()
        val stale = signedRequest(sentAt = Instant.now().minusSeconds(600), path = path).build()
        val invalidHmac = signedRequest(path = path)
            .setHeader("X-HookFault-Signature", "v1=" + "00".repeat(32)).build()
        val changedBody = signedRequest(path = path)
            .POST(HttpRequest.BodyPublishers.ofString("not-for-echo")).build()
        val duplicateHeader = signedRequest(path = path).header("X-HookFault-Signature", "another-value").build()
        listOf(unsigned, stale, invalidHmac, changedBody, duplicateHeader).forEach {
            val response = send(it)
            assertThat(response.statusCode()).isEqualTo(401)
            assertThat(response.headers().firstValue("WWW-Authenticate")).contains("HookFault-HMAC")
            assertThat(response.body()).doesNotContain("not-for-echo")
        }
        val invalidEvent = body.toString(Charsets.UTF_8).replace("demo.user.created", "demo.unknown").toByteArray()
        assertThat(send(signedRequest(bytes = invalidEvent, path = path).build()).statusCode()).isEqualTo(400)
        assertThat(send(signedRequest(bytes = "{}".toByteArray(), path = path).build()).statusCode()).isEqualTo(400)
        val oversized = ByteArray(MAX_WEBHOOK_BODY_BYTES + 1)
        assertThat(send(signedRequest(bytes = oversized, path = path).build()).statusCode()).isEqualTo(413)
        assertFaultSnapshot(runId, 0, 0)
        assertRunSnapshot(runId, 0, 0)
    }

    @Test
    fun slowResponseCommitsBeforeWaitingAndDoesNotHoldTheRunLockOrDelayDuplicates() {
        val started = System.nanoTime()
        HttpClient.newHttpClient().use { client ->
            val first = client.sendAsync(
                signedRequest(path = "/webhooks/slow-response").build(), HttpResponse.BodyHandlers.ofString(),
            )
            awaitProcessedEvent()
            assertThat(first.isDone).isFalse()
            assertFaultSnapshot(runId, 0, 1)
            assertRunSnapshot(runId, 1, 1)

            val duplicate = signedRequest(path = "/webhooks/slow-response").timeout(Duration.ofSeconds(2)).build()
            assertThat(send(duplicate).statusCode()).isEqualTo(204)
            val otherRun = UUID.randomUUID()
            assertThat(send(signedRequest(bytes = eventBody(run = otherRun)).build()).statusCode()).isEqualTo(204)
            assertRunSnapshot(otherRun, 1, 1)
            assertFaultSnapshot(otherRun, 0, 0)

            assertThat(first.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(204)
        }
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            .isGreaterThanOrEqualTo(DEMO_RESPONSE_DELAY_MILLIS)
        assertFaultSnapshot(runId, 0, 1)
        assertRunSnapshot(runId, 1, 1)
    }

    @Test
    fun aFiveSecondSenderTimeoutDoesNotUndoTheCommittedEffect() {
        val request = signedRequest(path = "/webhooks/slow-response").timeout(Duration.ofSeconds(5)).build()
        assertThatThrownBy { send(request) }.isInstanceOf(HttpTimeoutException::class.java)
        assertRunSnapshot(runId, 1, 1)
        assertFaultSnapshot(runId, 0, 1)
        assertThat(send(signedRequest(path = "/webhooks/slow-response").build()).statusCode()).isEqualTo(204)
        assertRunSnapshot(runId, 1, 1)
    }

    @Test
    fun normalRoutesAndOtherRunsNeverConsumeEachOthersFaultBudgets() {
        val path = "/webhooks/temporary-failure"
        assertThat(send(signedRequest(path = path).build()).statusCode()).isEqualTo(500)
        assertThat(send(signedRequest().build()).statusCode()).isEqualTo(204)
        assertFaultSnapshot(runId, 1, 0)
        val otherRun = UUID.randomUUID()
        assertThat(send(signedRequest(bytes = eventBody(run = otherRun), path = path).build()).statusCode()).isEqualTo(500)
        assertFaultSnapshot(otherRun, 1, 0)
        assertRunSnapshot(otherRun, 0, 0)
        assertThat(send(signedRequest(path = path).build()).statusCode()).isEqualTo(500)
        assertFaultSnapshot(runId, 2, 0)
        assertFaultSnapshot(otherRun, 1, 0)
        assertThat(send(signedRequest().uri(URI.create("http://127.0.0.1:$port/webhooks/unknown")).build()).statusCode())
            .isEqualTo(404)
    }

    @Test
    fun resetClearsBothProfilesForOnlyTheSelectedRunAndRearmsItsBudget() {
        val event = DemoUserCreated(runId, eventId, userId)
        assertThat(processor.process(event, ReceiverFaultProfile.TEMPORARY_FAILURE)).isEqualTo(ReceiverFault.HTTP_500)
        assertThat(processor.process(event, ReceiverFaultProfile.SLOW_RESPONSE)).isEqualTo(ReceiverFault.DELAY_RESPONSE)
        val otherRun = UUID.randomUUID()
        processor.process(DemoUserCreated(otherRun, eventId, userId), ReceiverFaultProfile.TEMPORARY_FAILURE)
        assertFaultSnapshot(runId, 1, 1)
        assertRunSnapshot(runId, 1, 1)
        assertThat(send(runRequest(runId).DELETE().build()).statusCode()).isEqualTo(204)
        assertFaultSnapshot(runId, 0, 0)
        assertRunSnapshot(runId, 0, 0)
        assertFaultSnapshot(otherRun, 1, 0)
        assertThat(send(signedRequest(path = "/webhooks/temporary-failure").build()).statusCode()).isEqualTo(500)
        assertFaultSnapshot(runId, 1, 0)
    }

    @Test
    fun rollingBackProcessingAlsoRollsBackItsFaultClaim() {
        transactions.executeWithoutResult { transaction ->
            assertThat(processor.process(DemoUserCreated(runId, eventId, userId), ReceiverFaultProfile.SLOW_RESPONSE))
                .isEqualTo(ReceiverFault.DELAY_RESPONSE)
            transaction.setRollbackOnly()
        }
        assertFaultSnapshot(runId, 0, 0)
        assertRunSnapshot(runId, 0, 0)
        assertThat(processor.process(DemoUserCreated(runId, eventId, userId), ReceiverFaultProfile.SLOW_RESPONSE))
            .isEqualTo(ReceiverFault.DELAY_RESPONSE)
        assertFaultSnapshot(runId, 0, 1)
    }

    private fun awaitProcessedEvent() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (jdbc.queryForObject(
                "select count(*) from hookfault_receiver.processed_events where run_id = ?",
                Int::class.java, runId,
            ) == 1) return
            Thread.sleep(20)
        }
        error("Receiver did not commit the event before the response delay elapsed")
    }

    private fun assertFaultSnapshot(run: UUID, failures: Int, delays: Int) {
        val response = send(runRequest(run).uri(URI.create("http://127.0.0.1:$port/demo/runs/$run/faults")).GET().build())
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store")
        val snapshot = objectMapper.readTree(response.body())
        assertThat(snapshot.propertyNames()).containsExactlyInAnyOrder("runId", "temporaryFailuresApplied", "responseDelaysApplied", "mode")
        assertThat(snapshot.path("mode").asString()).isEqualTo("SAFE")
        assertThat(snapshot.path("runId").asString()).isEqualTo(run.toString())
        assertThat(snapshot.path("temporaryFailuresApplied").asInt()).isEqualTo(failures)
        assertThat(snapshot.path("responseDelaysApplied").asInt()).isEqualTo(delays)
    }

    private fun signedRequest(
        sentAt: Instant = Instant.now(), bytes: ByteArray = body, path: String = "/webhooks",
    ): HttpRequest.Builder {
        val timestamp = sentAt.epochSecond.toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(testKey, "HmacSHA256"))
        val digest = mac.doFinal("$timestamp.".toByteArray(Charsets.US_ASCII) + bytes)
        return request(bytes, path)
            .header("X-HookFault-Timestamp", timestamp)
            .header("X-HookFault-Signature", "v1=${HexFormat.of().formatHex(digest)}")
    }

    @Test
    fun authenticatedProfileUpdatesKeepTheLatestVersionWithoutWelcomeNotifications() {
        val newestId = UUID.randomUUID()
        val olderId = UUID.randomUUID()
        fun profile(id: UUID, version: Int, name: String) =
            """{"schemaVersion":1,"id":"$id","type":"demo.user.profile.updated","occurredAt":"2026-11-06T10:00:00Z","runId":"$runId","payload":{"userId":"$userId","displayName":"$name","version":$version}}""".toByteArray()
        val newest = profile(newestId, 2, "Current demo profile")
        val older = profile(olderId, 1, "Previous demo profile")
        assertThat(send(request(newest).build()).statusCode()).isEqualTo(401)
        listOf(newest, older, newest, older).forEach { assertThat(send(signedRequest(bytes = it).build()).statusCode()).isEqualTo(204) }
        val snapshot = objectMapper.readTree(send(runRequest(runId).GET().build()).body())
        assertThat(snapshot.path("processedEventCount").asLong()).isEqualTo(2)
        assertThat(snapshot.path("welcomeNotificationCount").asLong()).isZero()
        assertThat(snapshot.path("profiles").size()).isEqualTo(1)
        assertThat(snapshot.path("profiles").path(0).path("version").asInt()).isEqualTo(2)
        assertThat(snapshot.path("profiles").path(0).path("eventId").asString()).isEqualTo(newestId.toString())
        assertThat(snapshot.path("profiles").path(0).path("displayName").asString()).isEqualTo("Current demo profile")
        assertThat(send(runRequest(runId).DELETE().build()).statusCode()).isEqualTo(204)
        assertThat(objectMapper.readTree(send(runRequest(runId).GET().build()).body()).path("profiles").size()).isZero()
    }

    private fun request(bytes: ByteArray, path: String = "/webhooks"): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))

    private fun runRequest(run: UUID): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/demo/runs/$run"))
            .timeout(Duration.ofSeconds(10))

    private fun assertRunSnapshot(run: UUID, events: Long, notifications: Long) {
        val response = send(runRequest(run).GET().build())
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("X-HookFault-Receiver")).contains("demo-v2")
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store")
        val snapshot = objectMapper.readTree(response.body())
        assertThat(snapshot.propertyNames()).containsExactlyInAnyOrder("runId", "processedEventCount", "welcomeNotificationCount", "mode", "profiles")
        assertThat(snapshot.path("mode").asString()).isEqualTo("SAFE")
        assertThat(snapshot.path("runId").asString()).isEqualTo(run.toString())
        assertThat(snapshot.path("processedEventCount").asLong()).isEqualTo(events)
        assertThat(snapshot.path("welcomeNotificationCount").asLong()).isEqualTo(notifications)
    }

    private fun send(request: HttpRequest): HttpResponse<String> =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
            .use { client -> client.send(request, HttpResponse.BodyHandlers.ofString()) }

    private fun assertRejected(response: HttpResponse<String>) {
        assertThat(response.statusCode()).isEqualTo(401)
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("HookFault-HMAC")
        assertThat(response.body()).contains("Webhook authentication failed.")
        assertCounts(0, 0)
    }

    private fun eventBody(run: UUID = runId): ByteArray =
        ("""{"schemaVersion":1,"id":"$eventId","type":"demo.user.created","occurredAt":"2026-11-06T10:00:00Z","runId":"$run","payload":{"userId":"$userId","displayName":"Demo """ +
            "\u03b1\"}}").toByteArray(Charsets.UTF_8)

    private fun assertCounts(processed: Int, notifications: Int, run: UUID = runId) {
        assertThat(jdbc.queryForObject(
            "select count(*) from hookfault_receiver.processed_events where run_id = ?", Int::class.java, run,
        )).isEqualTo(processed)
        assertThat(jdbc.queryForObject(
            "select count(*) from hookfault_receiver.welcome_notifications where run_id = ?", Int::class.java, run,
        )).isEqualTo(notifications)
    }
}
