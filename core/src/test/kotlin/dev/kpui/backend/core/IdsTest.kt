package dev.kpui.backend.core

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random
import kotlin.random.asJavaRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IdsTest {
    private fun clockAt(millis: Long) = Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC)

    @Test
    fun idsAreVersion7WithTheRfcVariant() {
        val id = Ids(clockAt(1_766_000_000_000)).next()
        assertEquals(7, id.version())
        assertEquals(2, id.variant())
    }

    @Test
    fun idsCarryTheClocksMilliseconds() {
        val millis = 1_766_000_000_123
        assertEquals(millis, Ids(clockAt(millis)).next().timestampMillis)
    }

    @Test
    fun laterIdsSortAfterEarlierOnes() {
        val random = Random(1).asJavaRandom()
        val earlier = Ids(clockAt(1_766_000_000_000), random).next()
        val later = Ids(clockAt(1_766_000_000_001), random).next()
        // UUIDv7 strings sort like their timestamps, which is what database indexes see.
        assertTrue(earlier.toString() < later.toString())
    }

    @Test
    fun idsDifferWithinTheSameMillisecond() {
        val ids = Ids(clockAt(1_766_000_000_000))
        assertEquals(1000, List(1000) { ids.next() }.toSet().size)
    }
}
