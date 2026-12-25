package com.hookfault.delivery

import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

internal sealed interface BoundedHttpResult {
    class Response(val status: Int, val headers: HttpHeaders, private val body: ByteArray) : BoundedHttpResult {
        fun bodyBytes(): ByteArray = body.copyOf()
    }
    data class Failure(val reason: WebhookDeliveryFailure, val status: Int?) : BoundedHttpResult
}

@Throws(InterruptedException::class)
internal fun readBoundedResponse(client: HttpClient, request: HttpRequest, timeout: Duration): BoundedHttpResult {
    require(!timeout.isNegative && !timeout.isZero) { "HTTP response timeout must be positive" }
    val subscriber = BoundedResponseSubscriber()
    val status = AtomicInteger()
    val started = System.nanoTime()
    val exchange = client.sendAsync(request) { info ->
        status.set(info.statusCode())
        subscriber
    }
    fun failure(reason: WebhookDeliveryFailure) = BoundedHttpResult.Failure(reason, status.get().takeIf { it != 0 })
    try {
        // The deadline includes receiving headers and the entire bounded response body.
        val remaining = timeout.toNanos() - (System.nanoTime() - started)
        if (remaining <= 0) throw TimeoutException()
        val response = exchange.get(remaining, NANOSECONDS)
        return BoundedHttpResult.Response(response.statusCode(), response.headers(), response.body())
    } catch (_: TimeoutException) {
        return failure(WebhookDeliveryFailure.TIMEOUT)
    } catch (error: ExecutionException) {
        var cause: Throwable = error
        while (cause is ExecutionException || cause is CompletionException) cause = cause.cause ?: throw cause
        return when (cause) {
            is HttpTimeoutException -> failure(WebhookDeliveryFailure.TIMEOUT)
            is ResponseBodyTooLargeException -> failure(WebhookDeliveryFailure.RESPONSE_TOO_LARGE)
            is IOException -> failure(WebhookDeliveryFailure.NETWORK_ERROR)
            else -> throw cause
        }
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw error
    } finally {
        subscriber.cancel()
        exchange.cancel(true)
    }
}
