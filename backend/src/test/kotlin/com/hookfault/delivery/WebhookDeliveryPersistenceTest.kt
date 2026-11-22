package com.hookfault.delivery

import com.hookfault.PostgresTestConfiguration
import com.hookfault.endpoints.WebhookEndpoint
import com.hookfault.endpoints.WebhookEndpointNotFoundException
import com.hookfault.endpoints.WebhookEndpointRepository
import com.hookfault.endpoints.WebhookEndpointService
import com.hookfault.events.DemoUserCreatedPayload
import com.hookfault.events.SerializedWebhookEvent
import com.hookfault.events.WebhookEventEnvelope
import com.hookfault.events.WebhookEventSerializer
import com.hookfault.events.WebhookEventType
import com.hookfault.http.MAX_JSON_REQUEST_BYTES
import com.hookfault.http.MAX_WEBHOOK_RESPONSE_BYTES
import com.hookfault.http.WebhookDestinationRejectedException
import com.hookfault.signing.SignedWebhookEvent
import com.hookfault.signing.WebhookEventSigner
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.NONE
import org.springframework.context.annotation.Import
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@SpringBootTest(webEnvironment = NONE)
@Import(PostgresTestConfiguration::class)
class WebhookDeliveryPersistenceTest @Autowired constructor(
    private val service: WebhookDeliveryService,
    private val attempts: WebhookDeliveryAttemptRepository,
    private val endpoints: WebhookEndpointService,
    private val endpointRepository: WebhookEndpointRepository,
    private val serializer: WebhookEventSerializer,
    private val signer: WebhookEventSigner,
    private val jdbc: JdbcTemplate,
    private val transactionManager: PlatformTransactionManager,
) {
    companion object {
        private val handlers = ConcurrentHashMap<String, HttpHandler>()
        private val calls = ConcurrentHashMap<String, AtomicInteger>()
        private val executor = Executors.newVirtualThreadPerTaskExecutor()
        private val closedPort = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        private val receiver by lazy {
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                this.executor = WebhookDeliveryPersistenceTest.executor
                createContext("/") { exchange ->
                    try {
                        exchange.use {
                            it.requestBody.readAllBytes()
                            val path = it.requestURI.path
                            calls.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
                            handlers[path]?.handle(it) ?: it.sendResponseHeaders(404, -1)
                        }
                    } catch (_: IOException) {
                        // Oversized, cancelled, and deliberately truncated replies close the socket.
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                start()
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun configureDestinations(registry: DynamicPropertyRegistry) {
            registry.add("hookfault.webhooks.allowed-origins") {
                "http://127.0.0.1:${receiver.address.port},http://127.0.0.1:$closedPort"
            }
        }

        @JvmStatic
        @AfterAll
        fun stopReceiver() {
            receiver.stop(0)
            executor.shutdownNow()
            check(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private val createdEndpoints = mutableListOf<UUID>()
    private val paths = mutableListOf<String>()
    private val envelope = WebhookEventEnvelope(
        1, UUID.randomUUID(), WebhookEventType.DEMO_USER_CREATED, Instant.now(), UUID.randomUUID(),
        DemoUserCreatedPayload(UUID.randomUUID(), "Demo payload privacy marker"),
    )

    @AfterEach
    fun removeOnlyThisTestsRecords() {
        createdEndpoints.forEach { id ->
            jdbc.update("delete from webhook_delivery_attempts where endpoint_id = ?", id)
            jdbc.update("delete from webhook_endpoints where id = ?", id)
        }
        paths.forEach { handlers.remove(it); calls.remove(it) }
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 204, 302, 400, 401, 429, 500, 600])
    fun persistsHttpResponsesWithoutConfusingARejectionWithATransportError(status: Int) {
        val body = "sensitive-test-only-receiver-response".toByteArray()
        val endpoint = receiver { exchange ->
            exchange.sendResponseHeaders(status, if (status == 204) -1 else body.size.toLong())
            if (status != 204) exchange.responseBody.write(body)
        }
        val signed = signed()
        val result = service.deliver(endpoint.id, signed, 1)
        assertThat(result.outcome).isEqualTo(WebhookAttemptOutcome.HTTP_RESPONSE)
        assertThat(result.httpStatus).isEqualTo(status)
        assertThat(result.failureReason).isNull()
        assertThat(result.endpointId).isEqualTo(endpoint.id)
        assertThat(result.runId).isEqualTo(envelope.runId)
        assertThat(result.eventId).isEqualTo(envelope.id)
        assertThat(result.attemptNumber).isEqualTo(1)
        assertThat(result.durationMs).isNotNegative()
        assertThat(result.completedAt).isNotNull()
        assertThat(attempts.findById(result.id)).isEqualTo(result)
        assertThat(callCount(endpoint)).isEqualTo(1)
        val stored = jdbc.queryForMap("select * from webhook_delivery_attempts where id = ?", result.id).toString()
        assertThat(stored).doesNotContain(body.toString(Charsets.UTF_8), signed.signature, "Demo payload privacy marker", "private-query-marker")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun recordsOversizedResponsesAsFailuresEvenWhenTheStatusWas200(chunked: Boolean) {
        val body = ByteArray(MAX_WEBHOOK_RESPONSE_BYTES + 1)
        val endpoint = receiver {
            it.sendResponseHeaders(200, if (chunked) 0 else body.size.toLong())
            it.responseBody.write(body)
        }
        val result = service.deliver(endpoint.id, signed(), 1)
        assertFailure(result, WebhookAttemptFailure.RESPONSE_TOO_LARGE, 200)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun persistsTimeoutsWithOnlyAnActuallyObservedStatus(sendHeaders: Boolean) {
        val release = CountDownLatch(1)
        val endpoint = receiver {
            if (sendHeaders) {
                it.sendResponseHeaders(200, 0)
                it.responseBody.write(1)
                it.responseBody.flush()
            }
            release.await(10, TimeUnit.SECONDS)
        }
        try {
            val result = service.deliver(endpoint.id, signed(), 1)
            assertFailure(result, WebhookAttemptFailure.TIMEOUT, if (sendHeaders) 200 else null)
            assertThat(result.durationMs).isBetween(4000, 8000)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun persistsConnectionFailureWithNoInventedHttpStatus() {
        val endpoint = endpoints.register("Unavailable receiver", "http://127.0.0.1:$closedPort/webhooks")
            .also { createdEndpoints.add(it.id) }
        assertFailure(service.deliver(endpoint.id, signed(), 1), WebhookAttemptFailure.NETWORK_ERROR, null)
    }

    @Test
    fun persistsTruncatedResponsesAsNetworkFailuresWithTheObservedStatus() {
        val endpoint = receiver { it.sendResponseHeaders(500, 20); it.responseBody.write(1) }
        assertFailure(service.deliver(endpoint.id, signed(), 1), WebhookAttemptFailure.NETWORK_ERROR, 500)
    }

    @Test
    fun commitsThePendingAttemptBeforeHttpAndMeasuresTheWaitWithoutHoldingATransaction() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val endpoint = receiver {
            received.countDown()
            release.await(10, TimeUnit.SECONDS)
            it.sendResponseHeaders(204, -1)
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val future = worker.submit<WebhookDeliveryAttempt> { service.deliver(endpoint.id, signed(), 1) }
            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue()
            val id = jdbc.queryForObject("select id from webhook_delivery_attempts where endpoint_id = ?", UUID::class.java, endpoint.id)!!
            val pending = checkNotNull(attempts.findById(id))
            assertThat(pending.outcome).isEqualTo(WebhookAttemptOutcome.IN_PROGRESS)
            assertThat(pending.durationMs).isNull()
            assertThat(pending.completedAt).isNull()
            Thread.sleep(30)
            release.countDown()
            val result = future.get(5, TimeUnit.SECONDS)
            assertThat(result.id).isEqualTo(id)
            assertThat(result.outcome).isEqualTo(WebhookAttemptOutcome.HTTP_RESPONSE)
            assertThat(result.durationMs).isGreaterThanOrEqualTo(30)
        } finally {
            release.countDown()
            worker.shutdownNow()
            assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun keepsConcurrentIntentionalRedeliveriesAsSeparateAttempts() {
        val endpoint = receiver { it.sendResponseHeaders(204, -1) }
        val event = signed()
        Executors.newFixedThreadPool(8).use { worker ->
            val results = (1..8).map { number -> worker.submit<WebhookDeliveryAttempt> { service.deliver(endpoint.id, event, number) } }
                .map { it.get(10, TimeUnit.SECONDS) }
            assertThat(results.map { it.id }.toSet()).hasSize(8)
            assertThat(results.map { it.attemptNumber }).containsExactlyElementsOf(1..8)
            assertThat(results.map { it.eventId }.toSet()).containsExactly(envelope.id)
            assertThat(results.map { it.runId }.toSet()).containsExactly(envelope.runId)
            results.forEach { assertThat(attempts.findById(it.id)).isEqualTo(it) }
        }
        assertThat(callCount(endpoint)).isEqualTo(8)
    }

    @Test
    fun preventsConcurrentReuseOfAnAttemptNumberBeforeTheSecondHttpSideEffect() {
        val endpoint = receiver { it.sendResponseHeaders(204, -1) }
        val event = signed()
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(4).use { worker ->
            val futures = (1..4).map {
                worker.submit<Boolean> {
                    check(start.await(5, TimeUnit.SECONDS))
                    try {
                        service.deliver(endpoint.id, event, 1)
                        true
                    } catch (_: DuplicateKeyException) {
                        false
                    }
                }
            }
            start.countDown()
            assertThat(futures.map { it.get(10, TimeUnit.SECONDS) }.count { it }).isEqualTo(1)
        }
        assertThat(callCount(endpoint)).isEqualTo(1)
        assertThat(jdbc.queryForObject("select count(*) from webhook_delivery_attempts where endpoint_id = ?", Long::class.java, endpoint.id))
            .isEqualTo(1)
    }

    @Test
    fun rejectsMissingOrNowDisallowedStoredEndpointsAndOversizedBodiesBeforeRecordingOrSending() {
        val event = signed()
        assertThatThrownBy { service.deliver(UUID.randomUUID(), event, 1) }.isInstanceOf(WebhookEndpointNotFoundException::class.java)
        val blocked = endpointRepository.create(UUID.randomUUID(), "Old receiver", "http://example.com/webhooks")
            .also { createdEndpoints.add(it.id) }
        assertThatThrownBy { service.deliver(blocked.id, event, 1) }.isInstanceOf(WebhookDestinationRejectedException::class.java)
        val endpoint = receiver { it.sendResponseHeaders(204, -1) }
        val tooLarge = signer.sign(SerializedWebhookEvent(envelope, ByteArray(MAX_JSON_REQUEST_BYTES + 1)), ByteArray(32), Instant.now())
        assertThatThrownBy { service.deliver(endpoint.id, tooLarge, 1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(jdbc.queryForObject("select count(*) from webhook_delivery_attempts where run_id = ?", Long::class.java, envelope.runId)).isZero()
        assertThat(callCount(endpoint)).isZero()
    }

    @Test
    fun rejectsAnAmbientTransactionBeforeRecordingOrSending() {
        val endpoint = receiver { it.sendResponseHeaders(204, -1) }
        TransactionTemplate(transactionManager).executeWithoutResult {
            assertThatThrownBy { service.deliver(endpoint.id, signed(), 1) }
                .isInstanceOf(IllegalTransactionStateException::class.java)
        }
        assertThat(jdbc.queryForObject("select count(*) from webhook_delivery_attempts where endpoint_id = ?", Long::class.java, endpoint.id)).isZero()
        assertThat(callCount(endpoint)).isZero()
    }

    @Test
    fun recordsAnInterruptedHttpCallBeforeRestoringCancellation() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val endpoint = receiver { received.countDown(); release.await(10, TimeUnit.SECONDS) }
        val error = AtomicReference<Throwable>()
        val interrupted = AtomicBoolean()
        val worker = Thread {
            try {
                service.deliver(endpoint.id, signed(), 1)
            } catch (caught: Throwable) {
                error.set(caught)
                interrupted.set(Thread.currentThread().isInterrupted)
            }
        }
        worker.start()
        try {
            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue()
            worker.interrupt()
            worker.join(5000)
            assertThat(worker.isAlive).isFalse()
            assertThat(error.get()).isInstanceOf(InterruptedException::class.java)
            assertThat(interrupted.get()).isTrue()
            val id = jdbc.queryForObject("select id from webhook_delivery_attempts where endpoint_id = ?", UUID::class.java, endpoint.id)!!
            assertFailure(checkNotNull(attempts.findById(id)), WebhookAttemptFailure.INTERRUPTED, null)
        } finally {
            release.countDown()
            worker.interrupt()
            worker.join(5000)
        }
    }

    private fun signed(): SignedWebhookEvent = signer.sign(serializer.serialize(envelope), ByteArray(32) { it.toByte() }, Instant.now())

    private fun receiver(handler: HttpHandler): WebhookEndpoint {
        val path = "/receiver-${UUID.randomUUID()}"
        paths.add(path)
        handlers[path] = handler
        return endpoints.register("Test receiver", "http://127.0.0.1:${receiver.address.port}$path?token=private-query-marker")
            .also { createdEndpoints.add(it.id) }
    }

    private fun callCount(endpoint: WebhookEndpoint): Int = calls[java.net.URI.create(endpoint.url).path]?.get() ?: 0

    private fun assertFailure(result: WebhookDeliveryAttempt, reason: WebhookAttemptFailure, status: Int?) {
        assertThat(result.outcome).isEqualTo(WebhookAttemptOutcome.FAILED)
        assertThat(result.failureReason).isEqualTo(reason)
        assertThat(result.httpStatus).isEqualTo(status)
        assertThat(result.durationMs).isNotNegative()
        assertThat(result.completedAt).isNotNull()
        assertThat(attempts.findById(result.id)).isEqualTo(result)
    }
}
