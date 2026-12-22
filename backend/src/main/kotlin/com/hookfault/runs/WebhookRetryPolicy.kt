package com.hookfault.runs

import com.hookfault.delivery.WebhookAttemptFailure
import com.hookfault.delivery.WebhookAttemptOutcome
import org.springframework.stereotype.Component
import java.time.Duration

internal object WebhookRetryPolicy {
    const val MAX_ATTEMPTS = 3

    fun isRetryable(outcome: WebhookAttemptOutcome, status: Int?, failure: WebhookAttemptFailure?): Boolean =
        when (outcome) {
            WebhookAttemptOutcome.HTTP_RESPONSE -> status in setOf(408, 429, 500, 502, 503, 504)
            WebhookAttemptOutcome.FAILED -> failure in setOf(WebhookAttemptFailure.TIMEOUT, WebhookAttemptFailure.NETWORK_ERROR)
            WebhookAttemptOutcome.IN_PROGRESS -> false
        }

    fun delayAfter(attemptNumber: Int): Duration = when (attemptNumber) {
        1 -> Duration.ofMillis(500)
        2 -> Duration.ofSeconds(1)
        else -> throw IllegalArgumentException("No retry delay after this attempt")
    }
}

@Component
class WebhookRetryDelay {
    @Throws(InterruptedException::class)
    fun pause(duration: Duration) {
        try {
            Thread.sleep(duration.toMillis())
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
    }
}
