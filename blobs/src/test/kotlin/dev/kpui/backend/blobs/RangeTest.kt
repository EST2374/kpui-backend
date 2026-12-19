package dev.kpui.backend.blobs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RangeTest {
    @Test
    fun oneRangeIsServed() {
        assertEquals(Range.Bytes(0, 99), parseRange("bytes=0-99", 1000))
        assertEquals(Range.Bytes(500, 999), parseRange("bytes=500-", 1000))
        assertEquals(Range.Bytes(900, 999), parseRange("bytes=-100", 1000))
        assertEquals(Range.Bytes(0, 999), parseRange("bytes=-5000", 1000), "a suffix longer than the blob is all of it")
        assertEquals(Range.Bytes(990, 999), parseRange("bytes=990-5000", 1000), "the end is cut to the blob")
    }

    @Test
    fun aRangeBeyondTheBlobCannotBeServed() {
        assertEquals(Range.Unsatisfiable, parseRange("bytes=1000-", 1000))
        assertEquals(Range.Unsatisfiable, parseRange("bytes=-0", 1000))
        assertEquals(Range.Unsatisfiable, parseRange("bytes=0-", 0))
    }

    @Test
    fun anythingElseGetsTheWholeBlob() {
        assertNull(parseRange(null, 1000))
        assertNull(parseRange("bytes=0-1,5-6", 1000), "several ranges")
        assertNull(parseRange("items=0-1", 1000))
        assertNull(parseRange("bytes=9-3", 1000))
        assertNull(parseRange("bytes=a-b", 1000))
    }
}
