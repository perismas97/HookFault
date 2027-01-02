package com.hookfault.verification

import com.hookfault.http.MAX_WEBHOOK_RESPONSE_BYTES
import com.hookfault.http.WebhookDestinationPolicy
import com.hookfault.http.WebhookDestinationProperties
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReceiverInspectionClientTest {
    private val id = UUID.randomUUID()
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val calls = AtomicInteger()
    private var handler: (HttpExchange) -> Unit = { reply(it) }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        this.executor = this@ReceiverInspectionClientTest.executor
        createContext("/") { exchange ->
            calls.incrementAndGet()
            try { exchange.use { handler(it) } }
            catch (_: IOException) { }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).proxy(ProxySelector.of(null))
        .followRedirects(HttpClient.Redirect.NEVER).build()
    private val decoder = ReceiverSnapshotDecoder(JsonMapper.builder().build())
    private fun subject(timeout: Duration = Duration.ofSeconds(2), origins: List<String> = listOf(base)) =
        ReceiverInspectionClient(client, WebhookDestinationPolicy(WebhookDestinationProperties(origins)), decoder, timeout)

    @AfterEach
    fun close() {
        server.stop(0)
        executor.shutdownNow()
        check(executor.awaitTermination(3, TimeUnit.SECONDS))
        client.close()
    }

    private fun reply(exchange: HttpExchange, body: ByteArray = json(), status: Int = 200, marker: String? = "demo-v1", type: String = "application/json") {
        marker?.let { exchange.responseHeaders.add("X-HookFault-Receiver", it) }
        if (type.isNotEmpty()) exchange.responseHeaders.set("Content-Type", type)
        if (status == 204) exchange.sendResponseHeaders(status, -1) else {
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.write(body)
        }
    }

    private fun json() = """{"runId":"$id","mode":"SAFE","processedEventCount":1,"welcomeNotificationCount":1}""".toByteArray()

    @Test
    fun supportsProtocolTwoWhileKeepingStrictLegacyProtocolValidation() {
        handler = { reply(it, (json().toString(Charsets.UTF_8).dropLast(1) + ",\"profiles\":[]}").toByteArray(), marker = "demo-v2") }
        val result = subject().inspect("$base/webhooks", id) as ReceiverInspectionResult.Observed
        assertThat(result.effects.profiles).isEmpty()
        handler = { reply(it, marker = "demo-v2") }
        assertThat(subject().inspect("$base/webhooks", id)).isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.INVALID_RESPONSE, 200))
    }

    @Test
    fun requestsOnlyTheFixedInspectionPathWithoutWebhookQueriesOrSigningHeaders() {
        handler = {
            assertThat(it.requestMethod).isEqualTo("GET")
            assertThat(it.requestURI.path).isEqualTo("/demo/runs/$id")
            assertThat(it.requestURI.rawQuery).isNull()
            assertThat(it.requestHeaders.getFirst("X-HookFault-Signature")).isNull()
            assertThat(it.requestHeaders.getFirst("Authorization")).isNull()
            assertThat(it.requestHeaders.getFirst("Accept")).isEqualTo("application/json")
            reply(it)
        }
        val result = subject().inspect("$base/webhooks/slow-response?token=private-marker", id)
        assertThat(result).isEqualTo(ReceiverInspectionResult.Observed(ObservedReceiverEffects(id, ObservedReceiverMode.SAFE, 1, 1), 200))
        assertThat(calls.get()).isEqualTo(1)
    }

    @ParameterizedTest
    @ValueSource(ints = [201, 204, 301, 302, 307, 308, 400, 401, 403, 404, 405, 500, 501, 503])
    fun unsupportedAndFailedResponsesAreUnverifiedAndRedirectsAreNotFollowed(status: Int) {
        handler = { it.responseHeaders.set("Location", "$base/redirect-target"); reply(it, status = status) }
        val result = subject().inspect("$base/webhooks", id)
        assertThat(result).isEqualTo(ReceiverInspectionResult.Unavailable(
            if (status in setOf(404, 405, 501)) EffectVerificationReason.UNSUPPORTED_RECEIVER else EffectVerificationReason.HTTP_ERROR, status))
        assertThat(calls.get()).isEqualTo(1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "demo-v3", "demo-v1,demo-v1"])
    fun requiresAnUnambiguousSupportedProtocolMarker(marker: String) {
        handler = { reply(it, marker = marker.takeIf { value -> value.isNotEmpty() }) }
        assertThat(subject().inspect("$base/webhooks", id))
            .isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.UNSUPPORTED_RECEIVER, 200))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "text/html", "invalid-content-type"])
    fun doesNotInterpretAnArbitrary200ResponseAsEvidence(type: String) {
        handler = { reply(it, type = type) }
        assertThat(subject().inspect("$base/webhooks", id))
            .isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.INVALID_RESPONSE, 200))
    }

    @Test
    fun requiresTheRequestedRunIdAndValidJson() {
        handler = { reply(it, json().toString(Charsets.UTF_8).replace(id.toString(), UUID.randomUUID().toString()).toByteArray()) }
        assertThat(subject().inspect("$base/webhooks", id))
            .isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.INVALID_RESPONSE, 200))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun rejectsOversizedFixedLengthAndChunkedBodies(chunked: Boolean) {
        handler = {
            it.responseHeaders.set("X-HookFault-Receiver", "demo-v1")
            it.responseHeaders.set("Content-Type", "application/json")
            it.sendResponseHeaders(200, if (chunked) 0 else (MAX_WEBHOOK_RESPONSE_BYTES + 1).toLong())
            it.responseBody.write(ByteArray(MAX_WEBHOOK_RESPONSE_BYTES + 1))
        }
        assertThat(subject().inspect("$base/webhooks", id))
            .isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.RESPONSE_TOO_LARGE, 200))
    }

    @Test
    fun acceptsAValidResponseAtTheExactByteLimit() {
        handler = { reply(it, json() + ByteArray(MAX_WEBHOOK_RESPONSE_BYTES - json().size) { ' '.code.toByte() }) }
        assertThat(subject().inspect("$base/webhooks", id)).isInstanceOf(ReceiverInspectionResult.Observed::class.java)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun deadlineIncludesStalledHeadersAndAStalledResponseBody(headersSent: Boolean) {
        handler = {
            if (headersSent) { it.sendResponseHeaders(200, 0); it.responseBody.write('{'.code); it.responseBody.flush() }
            Thread.sleep(2_000)
        }
        val result = subject(Duration.ofMillis(200)).inspect("$base/webhooks", id)
        assertThat(result).isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.TIMEOUT, if (headersSent) 200 else null))
    }

    @Test
    fun networkErrorsDoNotProduceZeroCounters() {
        val closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}" }
        assertThat(subject(origins = listOf(closed)).inspect("$closed/webhooks", id))
            .isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.NETWORK_ERROR))
    }

    @Test
    fun blockedStoredDestinationsAreNotContacted() {
        assertThat(subject().inspect("http://example.com/webhooks?token=private-marker", id))
            .isEqualTo(ReceiverInspectionResult.Unavailable(EffectVerificationReason.DESTINATION_NOT_ALLOWED))
        assertThat(calls.get()).isZero()
    }

    @ParameterizedTest
    @ValueSource(strings = ["http://localhost:8090/webhooks?q=x", "http://[::1]:8090/webhooks?q=x", "https://demo-receiver-broken/webhooks?q=x"])
    fun uriConstructionRetainsOnlyTheValidatedOriginAndRequestedRun(url: String) {
        val source = URI(url)
        val target = inspectionUri(source, id)
        assertThat(target.scheme).isEqualTo(source.scheme)
        assertThat(target.host).isEqualTo(source.host)
        assertThat(target.port).isEqualTo(source.port)
        assertThat(target.path).isEqualTo("/demo/runs/$id")
        assertThat(target.rawQuery).isNull()
    }
}
