package btm.m.auraplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResilientCircuitBreakerTest {
    @Test fun opensAfterThresholdAndRecoversSuccessfullyAfterCooldown() {
        var now = 1_000L
        val breaker = ResilientCircuitBreaker(failureThreshold = 3, openMs = 10_000L, maxOpenMs = 60_000L) { now }
        assertTrue(breaker.allow())
        repeat(3) { breaker.recordFailure() }
        assertFalse(breaker.allow())
        assertEquals(10_000L, breaker.remainingBlockedMs())

        now += 10_000L
        assertTrue(breaker.allow())
        breaker.recordSuccess()
        assertTrue(breaker.allow())
        assertEquals(0L, breaker.remainingBlockedMs())
    }

    @Test fun repeatedTripsBackOffUpToMaximum() {
        var now = 0L
        val breaker = ResilientCircuitBreaker(failureThreshold = 1, openMs = 10_000L, maxOpenMs = 25_000L) { now }
        breaker.recordFailure()
        assertEquals(10_000L, breaker.remainingBlockedMs())
        now += 10_000L
        breaker.recordFailure()
        assertEquals(20_000L, breaker.remainingBlockedMs())
        now += 20_000L
        breaker.recordFailure()
        assertEquals(25_000L, breaker.remainingBlockedMs())
    }

    @Test fun keysAreIsolated() {
        var now = 0L
        val breaker = ResilientCircuitBreaker(failureThreshold = 1, openMs = 5_000L) { now }
        breaker.recordFailure("depth")
        assertFalse(breaker.allow("depth"))
        assertTrue(breaker.allow("matting"))
    }
}
