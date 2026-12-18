package dev.kpui.backend.testing

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock that stands still until a test moves it with [advance]. */
public class TestClock(private var now: Instant = Instant.parse("2026-01-15T10:00:00Z")) : Clock() {
    /** Moves the clock forward by [duration]. */
    @Synchronized
    public fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    @Synchronized
    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = if (zone == ZoneOffset.UTC) this else throw UnsupportedOperationException("TestClock is UTC only")
}
