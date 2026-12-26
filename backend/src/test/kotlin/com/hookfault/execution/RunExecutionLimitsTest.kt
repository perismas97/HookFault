package com.hookfault.execution

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RunExecutionLimitsTest {
    @Test
    fun defaultsAreSmallAndBounded() {
        assertThat(RunExecutionProperties().maxConcurrentRuns).isEqualTo(4)
        assertThat(RunExecutionProperties().maxRunDuration).isEqualTo(Duration.ofSeconds(20))
    }

    @ParameterizedTest
    @ValueSource(ints = [-1, 0, 9, Int.MAX_VALUE])
    fun rejectsInvalidCapacity(value: Int) {
        assertThatThrownBy { RunExecutionProperties(maxConcurrentRuns = value) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @ParameterizedTest
    @ValueSource(longs = [-1, 0, 99, 60001, Long.MAX_VALUE])
    fun rejectsInvalidDuration(value: Long) {
        assertThatThrownBy { RunExecutionProperties(maxRunDuration = Duration.ofMillis(value)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun oneMonotonicBudgetCapsOperationsWithoutResettingForEachAttempt() {
        val clock = AtomicLong()
        val budget = RunExecutionBudget(Duration.ofSeconds(2), clock::get)
        assertThat(budget.timeoutMs).isEqualTo(2000)
        assertThat(budget.cap(Duration.ofSeconds(5))).isEqualTo(Duration.ofSeconds(2))
        clock.addAndGet(Duration.ofMillis(1500).toNanos())
        assertThat(budget.cap(Duration.ofSeconds(5))).isEqualTo(Duration.ofMillis(500))
        assertThat(budget.cap(Duration.ofMillis(100))).isEqualTo(Duration.ofMillis(100))
        clock.addAndGet(Duration.ofMillis(500).toNanos())
        assertThatThrownBy { budget.check() }.isInstanceOf(RunDeadlineExceededException::class.java)
    }

    @Test
    fun nanoTimeWraparoundDoesNotResetTheBudget() {
        val clock = AtomicLong(Long.MAX_VALUE - 100)
        val budget = RunExecutionBudget(Duration.ofNanos(200), clock::get)
        clock.addAndGet(199)
        budget.check()
        clock.incrementAndGet()
        assertThatThrownBy { budget.check() }.isInstanceOf(RunDeadlineExceededException::class.java)
    }

    @Test
    fun admissionIsImmediateAndReleasesCapacityOnEveryExit() {
        val limiter = RunExecutionLimiter(RunExecutionProperties(maxConcurrentRuns = 1))
        limiter.execute {
            assertThatThrownBy { limiter.execute { error("Must not execute or queue") } }.isInstanceOf(RunCapacityExceededException::class.java)
        }
        assertThatThrownBy { limiter.execute { throw IllegalStateException("test") } }.isInstanceOf(IllegalStateException::class.java)
        assertThat(limiter.execute { 42 }).isEqualTo(42)
    }

    @Test
    fun concurrentCallersNeverExceedTheConfiguredCapacity() {
        val limiter = RunExecutionLimiter(RunExecutionProperties(maxConcurrentRuns = 2))
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        val workers = (1..2).map {
            CompletableFuture.runAsync {
                limiter.execute {
                    active.incrementAndGet()
                    entered.countDown()
                    try { check(release.await(5, SECONDS)) } finally { active.decrementAndGet() }
                }
            }
        }
        try {
            assertThat(entered.await(5, SECONDS)).isTrue()
            repeat(5) { assertThatThrownBy { limiter.execute { error("Capacity leak") } }.isInstanceOf(RunCapacityExceededException::class.java) }
            assertThat(active.get()).isEqualTo(2)
        } finally {
            release.countDown()
            workers.forEach { it.get(5, SECONDS) }
        }
        limiter.execute { assertThat(active.get()).isZero() }
    }

    @Test
    fun interruptionIsPreservedWithoutConsumingAPermit() {
        val limiter = RunExecutionLimiter(RunExecutionProperties(maxConcurrentRuns = 1))
        try {
            Thread.currentThread().interrupt()
            assertThatThrownBy { limiter.execute { error("Must not start") } }.isInstanceOf(InterruptedException::class.java)
            assertThatThrownBy { RunExecutionBudget(Duration.ofSeconds(1)).check() }.isInstanceOf(InterruptedException::class.java)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally { Thread.interrupted() }
        limiter.execute { it.check() }
    }
}
