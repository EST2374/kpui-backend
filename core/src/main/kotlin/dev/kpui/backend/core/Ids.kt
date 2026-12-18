package dev.kpui.backend.core

import java.security.SecureRandom
import java.time.Clock
import java.util.UUID

/**
 * Makes UUIDv7 ids (RFC 9562): 48 bits of Unix milliseconds, then random bits. They sort by
 * creation time, which keeps database indexes compact, and clients make the same kind for the
 * entities they create offline.
 *
 * Ids made within the same millisecond are not ordered among themselves; nothing relies on that.
 */
public class Ids(
    private val clock: Clock = Clock.systemUTC(),
    private val random: java.util.Random = SecureRandom(),
) {
    /** A new UUIDv7. */
    public fun next(): UUID {
        val millis = clock.millis() and TIMESTAMP_MASK
        val randA = random.nextInt() and 0xFFF
        val mostSignificant = (millis shl 16) or VERSION_7 or randA.toLong()
        val leastSignificant = (random.nextLong() and RAND_B_MASK) or VARIANT_RFC
        return UUID(mostSignificant, leastSignificant)
    }

    private companion object {
        const val TIMESTAMP_MASK = 0xFFFF_FFFF_FFFFL
        const val VERSION_7 = 0x7000L
        const val RAND_B_MASK = 0x3FFF_FFFF_FFFF_FFFFL
        const val VARIANT_RFC = Long.MIN_VALUE // the bits 10 at the top of the low half
    }
}

/** The Unix milliseconds a UUIDv7 was made at. */
public val UUID.timestampMillis: Long
    get() {
        require(version() == 7) { "Not a UUIDv7: $this" }
        return mostSignificantBits ushr 16
    }
