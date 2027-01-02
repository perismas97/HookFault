package com.hookfault.receiver

import com.hookfault.receiver.events.DemoEventProcessor
import com.hookfault.receiver.events.DemoUserCreated
import com.hookfault.receiver.events.ReceiverFault
import com.hookfault.receiver.events.ReceiverFaultProfile
import com.hookfault.receiver.events.ReceiverFaultState
import com.hookfault.receiver.events.ReceiverRunState
import com.hookfault.receiver.events.ReceiverRunTransaction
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
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayInputStream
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

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = ["hookfault.receiver.mode=BROKEN"])
@Import(ReceiverPostgresTestConfiguration::class)
class BrokenReceiverHttpTest @Autowired internal constructor(
    private val jdbc: JdbcTemplate,
    private val processor: DemoEventProcessor,
    private val transactions: TransactionTemplate,
    private val mapper: ObjectMapper,
) {
    companion object {
        private val testKey = ByteArray(32) { it.toByte() }
        private val keyFile = Files.createTempFile("hookfault-broken-test", ".key")

        @JvmStatic
        @DynamicPropertySource
        fun configure(registry: DynamicPropertyRegistry) {
            Files.write(keyFile, testKey)
            registry.add("HOOKFAULT_DEMO_SIGNING_KEY_FILE") { keyFile.toString() }
        }

        @JvmStatic
        @AfterAll
        fun removeKey() { Files.deleteIfExists(keyFile) }
    }

    @LocalServerPort
    private var port: Int = 0
    private val run = UUID.randomUUID()
    private val event = UUID.randomUUID()
    private val user = UUID.randomUUID()
    private val body = eventBody(run)
    private val safeSettings = ReceiverSettings(MockEnvironment())
    private val safeTransaction = ReceiverRunTransaction(jdbc, transactions, safeSettings)
    private val safeFaults = ReceiverFaultState(jdbc, safeSettings)
    private val safeProcessor = DemoEventProcessor(jdbc, safeTransaction, safeFaults, safeSettings)
    private val safeState = ReceiverRunState(jdbc, safeTransaction, safeSettings)

    @Test
    fun threeDeliveriesOfOneEventPerformThreeFakeActions() {
        repeat(3) { assertThat(send(signed().build()).statusCode()).isEqualTo(204) }
        assertState(run, 3)
        assertThat(jdbc.queryForObject(
            "select count(distinct event_id) from hookfault_receiver.broken_processed_events where run_id = ?",
            Int::class.java, run,
        )).isEqualTo(1)
        assertThat(jdbc.queryForObject(
            "select count(distinct processing_id) from hookfault_receiver.broken_processed_events where run_id = ?",
            Int::class.java, run,
        )).isEqualTo(3)
        assertThat(safeState.inspect(run).processedEventCount).isZero()
    }

    @Test
    fun simultaneousDuplicatesAlsoPerformOneActionPerDelivery() {
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(8).use { executor ->
            val requests = (1..8).map {
                executor.submit<Int> {
                    check(start.await(10, TimeUnit.SECONDS))
                    send(signed().build()).statusCode()
                }
            }
            start.countDown()
            assertThat(requests.map { it.get(15, TimeUnit.SECONDS) }).containsOnly(204)
        }
        assertState(run, 8)
    }

    @Test
    fun theSameRunAndEventStayIsolatedBetweenModesIncludingResets() {
        repeat(3) { safeProcessor.process(DemoUserCreated(run, event, user)) }
        repeat(3) { assertThat(send(signed().build()).statusCode()).isEqualTo(204) }
        assertThat(safeState.inspect(run).welcomeNotificationCount).isEqualTo(1)
        assertState(run, 3)
        assertThat(send(management(run).DELETE().build()).statusCode()).isEqualTo(204)
        assertState(run, 0)
        assertThat(safeState.inspect(run).welcomeNotificationCount).isEqualTo(1)
        assertThat(send(signed().build()).statusCode()).isEqualTo(204)
        safeState.reset(run)
        assertThat(safeState.inspect(run).welcomeNotificationCount).isZero()
        assertState(run, 1)
    }

    @Test
    fun aSafeTransactionDoesNotBlockTheSameRunOnBroken() {
        transactions.executeWithoutResult {
            safeProcessor.process(DemoUserCreated(run, event, user))
            assertThat(send(signed().timeout(Duration.ofSeconds(2)).build()).statusCode()).isEqualTo(204)
        }
        assertState(run, 1)
        assertThat(safeState.inspect(run).welcomeNotificationCount).isEqualTo(1)
    }

    @Test
    fun failuresAndResetHaveIndependentBudgetsInEachMode() {
        val delivery = DemoUserCreated(run, event, user)
        repeat(2) { assertThat(safeProcessor.process(delivery, ReceiverFaultProfile.TEMPORARY_FAILURE)).isEqualTo(ReceiverFault.HTTP_500) }
        assertThat(send(signed(path = "/webhooks/temporary-failure").build()).statusCode()).isEqualTo(500)
        assertFaults(1, 0)
        assertThat(safeFaults.inspect(run).temporaryFailuresApplied).isEqualTo(2)
        assertThat(send(management(run).DELETE().build()).statusCode()).isEqualTo(204)
        assertFaults(0, 0)
        assertThat(safeFaults.inspect(run).temporaryFailuresApplied).isEqualTo(2)
        assertThat(send(signed(path = "/webhooks/temporary-failure").build()).statusCode()).isEqualTo(500)
        safeState.reset(run)
        assertFaults(1, 0)
        assertThat(safeFaults.inspect(run).temporaryFailuresApplied).isZero()
    }

    @Test
    fun temporary500sDoNothingButSubsequentAcceptedDuplicatesRepeatTheAction() {
        repeat(2) {
            assertThat(send(signed(path = "/webhooks/temporary-failure").build()).statusCode()).isEqualTo(500)
            assertState(run, 0)
        }
        repeat(2) { assertThat(send(signed(path = "/webhooks/temporary-failure").build()).statusCode()).isEqualTo(204) }
        assertState(run, 2)
        assertFaults(2, 0)
    }

    @Test
    fun aTimeoutThenRedeliveryDemonstratesTheExtraAction() {
        assertThatThrownBy {
            send(signed(path = "/webhooks/slow-response").timeout(Duration.ofSeconds(5)).build())
        }.isInstanceOf(HttpTimeoutException::class.java)
        assertState(run, 1)
        assertThat(send(signed(path = "/webhooks/slow-response").build()).statusCode()).isEqualTo(204)
        assertState(run, 2)
        assertFaults(0, 1)
    }

    @Test
    fun processingAndItsFakeActionStillRollBackAtomically() {
        transactions.executeWithoutResult { tx ->
            processor.process(DemoUserCreated(run, event, user))
            tx.setRollbackOnly()
        }
        assertState(run, 0)
        assertThat(send(signed().build()).statusCode()).isEqualTo(204)
        assertState(run, 1)
    }

    @Test
    fun resetOfOneBrokenRunDoesNotEraseAnotherRun() {
        val other = UUID.randomUUID()
        repeat(2) { assertThat(send(signed().build()).statusCode()).isEqualTo(204) }
        assertThat(send(signed(bytes = eventBody(other)).build()).statusCode()).isEqualTo(204)
        assertThat(send(management(run).DELETE().build()).statusCode()).isEqualTo(204)
        assertState(run, 0)
        assertState(other, 1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["/webhooks", "/webhooks/temporary-failure", "/webhooks/slow-response"])
    fun everyRouteStillRejectsInvalidAuthenticationBeforeAnyFaultOrAction(path: String) {
        val unsigned = request(path).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val stale = signed(path = path, at = Instant.now().minusSeconds(600)).build()
        val invalid = signed(path = path).setHeader("X-HookFault-Signature", "v1=" + "00".repeat(32)).build()
        val changed = signed(path = path).POST(HttpRequest.BodyPublishers.ofString("not-for-echo")).build()
        val duplicate = signed(path = path).header("X-HookFault-Signature", "another-value").build()
        listOf(unsigned, stale, invalid, changed, duplicate).forEach {
            val response = send(it)
            assertThat(response.statusCode()).isEqualTo(401)
            assertThat(response.headers().firstValue("WWW-Authenticate")).contains("HookFault-HMAC")
            assertThat(response.body()).doesNotContain("not-for-echo", "another-value")
        }
        assertState(run, 0)
        assertFaults(0, 0)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun oversizedBodiesAreRejectedEvenWithoutContentLength(chunked: Boolean) {
        val bytes = ByteArray(MAX_WEBHOOK_BODY_BYTES + 1)
        val publisher = if (chunked) HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(bytes) }
            else HttpRequest.BodyPublishers.ofByteArray(bytes)
        assertThat(send(request("/webhooks").POST(publisher).build()).statusCode()).isEqualTo(413)
        assertState(run, 0)
    }

    @Test
    fun supportedPayloadAndModeCannotBeChangedThroughAManagementRequest() {
        assertThat(send(signed(bytes = "{}".toByteArray()).build()).statusCode()).isEqualTo(400)
        val unsupported = body.toString(Charsets.UTF_8).replace("demo.user.created", "demo.unknown").toByteArray()
        assertThat(send(signed(bytes = unsupported).build()).statusCode()).isEqualTo(400)
        assertThat(send(request("/demo/mode").POST(HttpRequest.BodyPublishers.ofString("SAFE")).build()).statusCode())
            .isEqualTo(404)
        assertState(run, 0)
        assertFaults(0, 0)
    }

    private fun assertState(id: UUID, effects: Long) {
        val response = send(management(id).GET().build())
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("X-HookFault-Receiver")).contains("demo-v2")
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store")
        val snapshot = mapper.readTree(response.body())
        assertThat(snapshot.propertyNames()).containsExactlyInAnyOrder("runId", "mode", "processedEventCount", "welcomeNotificationCount", "profiles")
        assertThat(snapshot.path("runId").asString()).isEqualTo(id.toString())
        assertThat(snapshot.path("mode").asString()).isEqualTo("BROKEN")
        assertThat(snapshot.path("processedEventCount").asLong()).isEqualTo(effects)
        assertThat(snapshot.path("welcomeNotificationCount").asLong()).isEqualTo(effects)
    }

    @Test
    fun authenticatedOutOfOrderProfilesDeliberatelyRegressToTheLastArrival() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        fun profile(id: UUID, version: Int, name: String) =
            """{"schemaVersion":1,"id":"$id","type":"demo.user.profile.updated","occurredAt":"2026-11-06T10:00:00Z","runId":"$run","payload":{"userId":"$user","displayName":"$name","version":$version}}""".toByteArray()
        val newest = profile(first, 2, "Current demo profile")
        val older = profile(second, 1, "Previous demo profile")
        assertThat(send(request("/webhooks").POST(HttpRequest.BodyPublishers.ofByteArray(newest)).build()).statusCode()).isEqualTo(401)
        listOf(newest, older).forEach { assertThat(send(signed(bytes = it).build()).statusCode()).isEqualTo(204) }
        val snapshot = mapper.readTree(send(management(run).GET().build()).body())
        assertThat(snapshot.path("processedEventCount").asLong()).isEqualTo(2)
        assertThat(snapshot.path("welcomeNotificationCount").asLong()).isZero()
        assertThat(snapshot.path("profiles").path(0).path("version").asInt()).isEqualTo(1)
        assertThat(snapshot.path("profiles").path(0).path("eventId").asString()).isEqualTo(second.toString())
        assertThat(send(management(run).DELETE().build()).statusCode()).isEqualTo(204)
        assertThat(mapper.readTree(send(management(run).GET().build()).body()).path("profiles").size()).isZero()
    }

    private fun assertFaults(failures: Int, delays: Int) {
        val response = send(request("/demo/runs/$run/faults").GET().build())
        assertThat(response.statusCode()).isEqualTo(200)
        val snapshot = mapper.readTree(response.body())
        assertThat(snapshot.path("mode").asString()).isEqualTo("BROKEN")
        assertThat(snapshot.path("temporaryFailuresApplied").asInt()).isEqualTo(failures)
        assertThat(snapshot.path("responseDelaysApplied").asInt()).isEqualTo(delays)
    }

    private fun eventBody(id: UUID): ByteArray =
        """{"schemaVersion":1,"id":"$event","type":"demo.user.created","occurredAt":"2026-11-06T10:00:00Z","runId":"$id","payload":{"userId":"$user","displayName":"Demo user"}}""".toByteArray()

    private fun signed(path: String = "/webhooks", bytes: ByteArray = body, at: Instant = Instant.now()): HttpRequest.Builder {
        val timestamp = at.epochSecond.toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(testKey, "HmacSHA256"))
        val digest = mac.doFinal("$timestamp.".toByteArray(Charsets.US_ASCII) + bytes)
        return request(path).header("X-HookFault-Timestamp", timestamp)
            .header("X-HookFault-Signature", "v1=${HexFormat.of().formatHex(digest)}")
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
    }

    private fun management(id: UUID) = request("/demo/runs/$id")

    private fun request(path: String) = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        .header("Content-Type", "application/json").timeout(Duration.ofSeconds(10))

    private fun send(request: HttpRequest): HttpResponse<String> = HttpClient.newHttpClient().use {
        it.send(request, HttpResponse.BodyHandlers.ofString())
    }
}
