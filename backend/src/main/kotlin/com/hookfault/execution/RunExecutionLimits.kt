package com.hookfault.execution

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.Semaphore

class RunCapacityExceededException : RuntimeException("Test run capacity reached")
class RunDeadlineExceededException : RuntimeException("Test run execution deadline reached")

@ConfigurationProperties("hookfault.execution")
data class RunExecutionProperties(val maxConcurrentRuns: Int = 4, val maxRunDuration: Duration = Duration.ofSeconds(20)) {
    init {
        require(maxConcurrentRuns in 1..8) { "Concurrent run limit must be between 1 and 8" }
        require(maxRunDuration >= Duration.ofMillis(100) && maxRunDuration <= Duration.ofSeconds(60)) {
            "Run duration must be between 100 ms and 60 s"
        }
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RunExecutionProperties::class)
class RunExecutionConfiguration

@Component
class RunExecutionLimiter internal constructor(private val properties: RunExecutionProperties, private val nanoTime: () -> Long) {
    @Autowired
    constructor(properties: RunExecutionProperties) : this(properties, System::nanoTime)

    private val slots = Semaphore(properties.maxConcurrentRuns)

    @Throws(InterruptedException::class)
    fun <T> execute(action: (RunExecutionBudget) -> T): T {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Test run interrupted")
        if (!slots.tryAcquire()) throw RunCapacityExceededException()
        try {
            return action(RunExecutionBudget(properties.maxRunDuration, nanoTime))
        } finally {
            slots.release()
        }
    }
}

class RunExecutionBudget internal constructor(duration: Duration, private val nanoTime: () -> Long = System::nanoTime) {
    val timeoutMs: Long = duration.toMillis()
    private val durationNanos = duration.toNanos()
    private val started = nanoTime()

    init { require(durationNanos > 0) { "Run budget must be positive" } }

    @Throws(InterruptedException::class)
    fun check() { remaining() }

    @Throws(InterruptedException::class)
    fun cap(duration: Duration): Duration {
        require(!duration.isNegative && !duration.isZero) { "Operation timeout must be positive" }
        return minOf(duration, remaining())
    }

    private fun remaining(): Duration {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Test run interrupted")
        // Elapsed monotonic time is independent of wall-clock changes, including nanoTime wraparound.
        val remaining = durationNanos - (nanoTime() - started)
        if (remaining <= 0) throw RunDeadlineExceededException()
        return Duration.ofNanos(remaining)
    }
}
