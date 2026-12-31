package dev.kpui.backend.auth

import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * Growing delays after failures, per key (a username, a client address). The first
 * [freeFailures] failures within [window] cost nothing; each one after that blocks the key for
 * twice as long as the one before, from [firstDelay] up to [maxDelay]. A success forgets the key.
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
    private class State(var failures: Int, var lastFailureAt: Long, var blockedUntil: Long)

    private val states = ConcurrentHashMap<String, State>()

    /** Seconds until [key] may try again, or null if it may now. */
    public fun retryAfter(key: String): Long? {
        val now = clock.millis()
        val state = states[key] ?: return null
        if (now - state.lastFailureAt > window.toMillis()) {
            states.remove(key, state)
            return null
        }
        val wait = state.blockedUntil - now
        return if (wait > 0) (wait + 999) / 1000 else null
    }

    /** Counts a failure of [key]. */
    public fun failed(key: String) {
        val now = clock.millis()
        sweep(now)
        states.compute(key) { _, old ->
            val state = old?.takeIf { now - it.lastFailureAt <= window.toMillis() } ?: State(0, now, 0)
            state.failures++
            state.lastFailureAt = now
            val over = state.failures - freeFailures
            if (over > 0) {
                val delay = firstDelay.toMillis().shl((over - 1).coerceAtMost(30)).coerceAtMost(maxDelay.toMillis())
                state.blockedUntil = now + delay
            }
            state
        }
    }

    /** Forgets [key] after a success. */
    public fun succeeded(key: String) {
        states.remove(key)
    }

    /** Drops expired keys now and then, so that a flood of distinct keys cannot fill memory. */
    private fun sweep(now: Long) {
        if (states.size < SWEEP_ABOVE) return
        states.entries.removeIf { now - it.value.lastFailureAt > window.toMillis() }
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

private val IPV6 = Regex("[0-9A-Fa-f:][0-9A-Fa-f:.]*")

/**
 * What the limits count [address] as: an IPv4 address as it is, an IPv6 address by its first 64
 * bits. That is the smallest network a provider gives to one customer, and any device in it picks
 * the other 64 bits as it likes, so counted whole, one sender would never meet a limit. A
 * household then shares a limit, as it does with IPv4 behind its router.
 */
internal fun networkOf(address: String): String {
    val literal = address.removePrefix("[").substringBefore(']').substringBefore('%')
    // Nothing else goes to InetAddress, which would ask DNS for a name.
    if (':' !in literal || !IPV6.matches(literal)) return address
    val parsed = try {
        InetAddress.getByName(literal)
    } catch (_: UnknownHostException) {
        return address
    }
    // An IPv4 address written as IPv6 (`::ffff:192.0.2.1`) comes back as the IPv4 address it is.
    return if (parsed is Inet6Address) HexFormat.of().formatHex(parsed.address, 0, 8) + "/64" else parsed.hostAddress
}
