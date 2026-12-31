package dev.kpui.backend.auth

import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * Growing delays after failures, per key (a username, a client address). The first
 * [freeFailures] failures within [window] cost nothing; each one after that blocks the key for
 * twice as long as the one before, from [firstDelay] up to [maxDelay].
 *
 * Checking a password takes a while, so an attempt counts from its beginning: as long as nobody
 * knows how it ends, it takes one of the free failures, and when none is left the attempts of a
 * key go one at a time. So as many failures pass at the same moment as one after the other.
 *
 * Keys live in memory only and are forgotten [window] after their last failure, so client
 * addresses are never stored (docs/PRIVACY.md, rule 4). A restart forgets everything, which is
 * fine for a limit meant to make guessing slow, not impossible to retry.
 */
public class FailureLimiter(
    private val clock: Clock,
    private val freeFailures: Int,
    private val firstDelay: Duration = Duration.ofSeconds(1),
    private val maxDelay: Duration = Duration.ofMinutes(15),
    private val window: Duration = Duration.ofMinutes(15),
) {
    /** What is known of a key; read and changed only while the map holds its entry. */
    private class State {
        var failures = 0
        var underway = 0
        var lastFailureAt = 0L
        var blockedUntil = 0L
    }

    private val states = ConcurrentHashMap<String, State>()

    /**
     * Runs [block], one attempt of [key], or throws a 429 problem without running it when the
     * key has to wait. A problem it throws for which [isFailure] is true counts as a failure of
     * the key; any other outcome takes the attempt back, a failure of the server itself included.
     * An attempt that is cancelled counts, since nobody learned how it ended.
     */
    public suspend fun <T> attempt(key: String, isFailure: (ProblemException) -> Boolean = { true }, block: suspend () -> T): T {
        begin(key)?.let { throw rateLimited(it) }
        var failed = true
        try {
            return block().also { failed = false }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProblemException) {
            // Another limit that refused the attempt within this one says nothing about it.
            failed = e.problem.code != ProblemCodes.RATE_LIMITED && isFailure(e)
            throw e
        } catch (e: Exception) {
            failed = false
            throw e
        } finally {
            end(key, failed)
        }
    }

    /** Seconds until [key] may try again, or null if it may now and an attempt has begun: [end] ends it. */
    internal fun begin(key: String): Long? {
        val now = clock.millis()
        sweep(now)
        var wait: Long? = null
        states.compute(key) { _, old ->
            val state = old ?: State()
            state.forgetOldFailures(now)
            when {
                state.blockedUntil > now -> wait = (state.blockedUntil - now + 999) / 1000
                state.underway > 0 && state.failures + state.underway >= freeFailures -> wait = 1
                else -> state.underway++
            }
            state
        }
        return wait
    }

    /** Ends an attempt that [begin] let through. */
    internal fun end(key: String, failed: Boolean) {
        val now = clock.millis()
        states.computeIfPresent(key) { _, state ->
            state.underway--
            if (failed) {
                state.forgetOldFailures(now)
                state.failures++
                state.lastFailureAt = now
                val over = state.failures - freeFailures
                if (over > 0) state.blockedUntil = now + firstDelay.toMillis().shl((over - 1).coerceAtMost(30)).coerceAtMost(maxDelay.toMillis())
            }
            state.takeUnless { it.isEmpty() }
        }
    }

    /** Forgets the failures of [key] after a success. */
    public fun succeeded(key: String) {
        states.computeIfPresent(key) { _, state ->
            state.failures = 0
            state.blockedUntil = 0
            state.takeUnless { it.isEmpty() }
        }
    }

    private fun State.forgetOldFailures(now: Long) {
        if (now - lastFailureAt <= window.toMillis()) return
        failures = 0
        blockedUntil = 0
    }

    private fun State.isEmpty() = failures == 0 && underway == 0

    /** Drops expired keys now and then, so that a flood of distinct keys cannot fill memory. */
    private fun sweep(now: Long) {
        if (states.size < SWEEP_ABOVE) return
        for (key in states.keys) {
            states.computeIfPresent(key) { _, state ->
                state.forgetOldFailures(now)
                state.takeUnless { it.isEmpty() }
            }
        }
    }

    private companion object {
        const val SWEEP_ABOVE = 10_000
    }
}

/**
 * A token bucket per key (a device session): [perMinute] requests a minute on average, with
 * bursts of up to [burst]. For routes that are not about guessing anything, where a limit only
 * stops a runaway client.
 */
public class RequestLimiter(
    private val clock: Clock,
    private val perMinute: Int,
    private val burst: Int = perMinute,
) {
    private class Bucket(var tokens: Double, var updatedAt: Long)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    /** Takes one request of [key]: null if allowed, else the seconds until the next one is. */
    public fun take(key: String): Long? {
        val now = clock.millis()
        if (buckets.size > SWEEP_ABOVE) buckets.entries.removeIf { now - it.value.updatedAt > 60_000 }
        var retryAfter: Long? = null
        buckets.compute(key) { _, old ->
            val bucket = old ?: Bucket(burst.toDouble(), now)
            val refill = (now - bucket.updatedAt) * perMinute / 60_000.0
            bucket.tokens = (bucket.tokens + refill).coerceAtMost(burst.toDouble())
            bucket.updatedAt = now
            if (bucket.tokens >= 1) {
                bucket.tokens -= 1
            } else {
                retryAfter = ((1 - bucket.tokens) * 60.0 / perMinute).toLong().coerceAtLeast(1)
            }
            bucket
        }
        return retryAfter
    }

    private companion object {
        const val SWEEP_ABOVE = 10_000
    }
}
