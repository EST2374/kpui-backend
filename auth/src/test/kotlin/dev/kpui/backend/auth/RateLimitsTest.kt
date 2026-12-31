package dev.kpui.backend.auth

import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.testing.TestClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class RateLimitsTest {
    private val clock = TestClock()

    /** An attempt of [key] that fails, or the seconds the limiter wants it to wait. */
    private fun FailureLimiter.fail(key: String): Long? = begin(key) ?: null.also { end(key, failed = true) }

    /** Whether [key] may try now, without counting anything. */
    private fun FailureLimiter.wait(key: String): Long? = begin(key) ?: null.also { end(key, failed = false) }

    private fun wrongPassword() = ProblemException(Problem(title = "Wrong", status = 401, code = AuthCodes.INVALID_CREDENTIALS))

    @Test
    fun delaysGrowAfterTheFreeFailuresUpToTheMaximum() {
        val limiter = FailureLimiter(clock, freeFailures = 2, maxDelay = Duration.ofSeconds(8))
        repeat(2) { assertNull(limiter.fail("k")) }
        assertNull(limiter.wait("k"))
        val delays = (1..6).map {
            assertNull(limiter.fail("k"))
            limiter.wait("k")!!.also { clock.advance(Duration.ofSeconds(it)) }
        }
        assertEquals(listOf(1L, 2, 4, 8, 8, 8), delays)
    }

    @Test
    fun keysAreIndependentAndASuccessForgets() {
        val limiter = FailureLimiter(clock, freeFailures = 0)
        limiter.fail("a")
        assertEquals(1, limiter.wait("a"))
        assertNull(limiter.wait("b"))
        limiter.succeeded("a")
        assertNull(limiter.wait("a"))
    }

    @Test
    fun failuresAreForgottenAfterTheWindow() {
        val limiter = FailureLimiter(clock, freeFailures = 1, window = Duration.ofMinutes(15))
        limiter.fail("k")
        clock.advance(Duration.ofMinutes(16))
        limiter.fail("k")
        assertNull(limiter.wait("k"), "the old failure no longer counts")
    }

    @Test
    fun attemptsAtTheSameMomentCountLikeOnesAfterEachOther() = runBlocking(Dispatchers.Default) {
        val limiter = FailureLimiter(clock, freeFailures = 5)
        val checked = AtomicInteger()
        val answer = CompletableDeferred<Unit>()
        val attempts = List(100) {
            async {
                assertFailsWith<ProblemException> {
                    limiter.attempt("k") {
                        checked.incrementAndGet()
                        answer.await()
                        throw wrongPassword()
                    }
                }.problem.code
            }
        }
        // The password of none is checked yet when the last one asks.
        withTimeout(10.seconds) { while (attempts.count { it.isCompleted } < 95) delay(5) }
        assertEquals(5, checked.get())
        answer.complete(Unit)
        assertEquals(mapOf(AuthCodes.INVALID_CREDENTIALS to 5, ProblemCodes.RATE_LIMITED to 95), attempts.awaitAll().groupingBy { it }.eachCount())
        // The sixth in a row was always checked, and is the one that has to be waited for.
        assertNull(limiter.fail("k"))
        assertEquals(1, limiter.wait("k"))
    }

    @Test
    fun onlyFailuresCount() = runBlocking {
        val limiter = FailureLimiter(clock, freeFailures = 1)
        repeat(20) { assertEquals(it, limiter.attempt("k") { it }) }
        repeat(20) { assertFailsWith<ProblemException> { limiter.attempt("k", { false }) { throw wrongPassword() } } }
        repeat(20) { assertFailsWith<IllegalStateException> { limiter.attempt("k") { error("the server failed") } } }
        assertNull(limiter.fail("k"))
        assertNull(limiter.fail("k"), "nothing had counted before")
        assertEquals(1, limiter.wait("k"))
    }

    @Test
    fun aCancelledAttemptCountsAndEnds() = runBlocking {
        val limiter = FailureLimiter(clock, freeFailures = 0)
        val attempt = launch(start = CoroutineStart.UNDISPATCHED) { limiter.attempt("k") { awaitCancellation() } }
        assertEquals(1, limiter.begin("k"), "one at a time")
        attempt.cancelAndJoin()
        assertEquals(1, limiter.wait("k"), "it counts as a failure")
        clock.advance(Duration.ofSeconds(1))
        assertNull(limiter.wait("k"), "and holds the key no longer than one")
    }

    @Test
    fun aRefusalOfAnotherLimitIsNoFailure() = runBlocking {
        val user = FailureLimiter(clock, freeFailures = 0)
        val address = FailureLimiter(clock, freeFailures = 0).also { it.fail("a") }
        repeat(3) {
            val refused = assertFailsWith<ProblemException> { user.attempt("u") { address.attempt("a") { } } }
            assertEquals(ProblemCodes.RATE_LIMITED, refused.problem.code)
        }
        assertNull(user.wait("u"))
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
}
