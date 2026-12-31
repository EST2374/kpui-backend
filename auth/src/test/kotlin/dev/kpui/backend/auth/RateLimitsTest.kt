package dev.kpui.backend.auth

import dev.kpui.backend.testing.TestClock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class RateLimitsTest {
    private val clock = TestClock()

    @Test
    fun delaysGrowAfterTheFreeFailuresUpToTheMaximum() {
        val limiter = FailureLimiter(clock, freeFailures = 2, maxDelay = Duration.ofSeconds(8))
        repeat(2) { limiter.failed("k") }
        assertNull(limiter.retryAfter("k"))
        val delays = (1..6).map {
            limiter.failed("k")
            limiter.retryAfter("k")!!.also { clock.advance(Duration.ofSeconds(it)) }
        }
        assertEquals(listOf(1L, 2, 4, 8, 8, 8), delays)
    }

    @Test
    fun keysAreIndependentAndASuccessForgets() {
        val limiter = FailureLimiter(clock, freeFailures = 0)
        limiter.failed("a")
        assertEquals(1, limiter.retryAfter("a"))
        assertNull(limiter.retryAfter("b"))
        limiter.succeeded("a")
        assertNull(limiter.retryAfter("a"))
    }

    @Test
    fun failuresAreForgottenAfterTheWindow() {
        val limiter = FailureLimiter(clock, freeFailures = 1, window = Duration.ofMinutes(15))
        limiter.failed("k")
        clock.advance(Duration.ofMinutes(16))
        limiter.failed("k")
        assertNull(limiter.retryAfter("k"), "the old failure no longer counts")
    }

    @Test
    fun aBucketAllowsBurstsAndRefills() {
        val limiter = RequestLimiter(clock, perMinute = 60, burst = 3)
        repeat(3) { assertNull(limiter.take("s")) }
        assertEquals(1, limiter.take("s"))
        clock.advance(Duration.ofSeconds(1))
        assertNull(limiter.take("s"))
        assertNull(limiter.take("other"))
    }

    @Test
    fun anIpv6AddressCountsByItsNetwork() {
        val network = networkOf("2001:db8:1:2::1")
        for (same in listOf("2001:db8:1:2:ffff:ffff:ffff:ffff", "2001:0DB8:0001:0002:0:0:0:7", "2001:db8:1:2::1%eth0", "[2001:db8:1:2::9]:4711", "2001:db8:1:2::192.0.2.1")) {
            assertEquals(network, networkOf(same), same)
        }
        assertNotEquals(network, networkOf("2001:db8:1:3::1"), "the neighbour's")
        assertNotEquals(network, networkOf("2001:db8:2:2::1"))
    }

    @Test
    fun anIpv4AddressCountsWhole() {
        assertEquals("192.0.2.1", networkOf("192.0.2.1"))
        assertEquals("192.0.2.1", networkOf("::ffff:192.0.2.1"), "also written as IPv6")
        assertNotEquals(networkOf("::ffff:192.0.2.1"), networkOf("::ffff:192.0.2.2"))
        for (other in listOf("localhost", "unknown", "a:b", "::1::", "x::1", "")) assertEquals(other, networkOf(other), "what is no address stays as it is")
    }
}
