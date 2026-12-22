package dev.kpui.backend.photos

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The EXIF reader on blocks written as cameras write them, and on garbage. */
class ExifTest {
    private val full = TestExif(
        make = "samsung",
        model = "Galaxy S24",
        orientation = 6,
        dateTimeOriginal = "2026:05:01 14:03:22",
        subSeconds = "123",
        offset = "+02:00",
        latitude = 48.2082,
        longitude = -16.3738,
        altitude = -12.5,
    )

    @Test
    fun readsTheTagsThePayloadKeepsInBothByteOrders() {
        for (little in listOf(false, true)) {
            val exif = assertNotNull(Exif.read(TestPictures.jpeg(64, 48, full.copy(littleEndian = little))))
            assertEquals("samsung", exif.make)
            assertEquals("Galaxy S24", exif.model)
            assertEquals(6, exif.orientation)
            assertEquals("2026-05-01T14:03:22.123+02:00", exif.takenAt)
            assertEquals(48.2082, exif.latitude!!, 1e-4)
            assertEquals(-16.3738, exif.longitude!!, 1e-4)
            assertEquals(-12.5, exif.altitude!!, 1e-9)
        }
    }

    @Test
    fun leavesOutWhatIsMissingOrNonsense() {
        val bare = assertNotNull(Exif.read(TestPictures.jpeg(8, 8, TestExif(dateTimeOriginal = "2026:05:01 00:00:00"))))
        assertEquals("2026-05-01T00:00:00", bare.takenAt)
        assertNull(bare.make)
        assertNull(bare.latitude)
        // Cameras without a fix write zeros, and some write an empty date.
        val zeros = assertNotNull(Exif.read(TestPictures.jpeg(8, 8, TestExif(latitude = 0.0, longitude = 0.0, altitude = 3.0, dateTimeOriginal = "0000:00:00 00:00:00", orientation = 0))))
        assertNull(zeros.latitude)
        assertNull(zeros.altitude)
        assertNull(zeros.takenAt)
        assertNull(zeros.orientation)
        assertNull(Exif.read(TestPictures.jpeg(8, 8)))
        assertNull(Exif.read(TestPictures.png(8, 8)))
        assertNull(Exif.read(ByteArray(0)))
    }

    @Test
    fun survivesBrokenBlocks() {
        val good = TestPictures.jpeg(16, 16, full)
        val random = Random(9)
        repeat(3000) {
            val bytes = good.copyOf()
            // Damage the APP1 block (it starts at byte 2), sometimes heavily.
            repeat(1 + random.nextInt(8)) { bytes[2 + random.nextInt(200)] = random.nextInt(256).toByte() }
            Exif.read(bytes)
            Exif.read(bytes.copyOf(random.nextInt(bytes.size)))
        }
        repeat(500) {
            val noise = ByteArray(random.nextInt(400)).also(random::nextBytes)
            if (noise.size > 1) {
                noise[0] = 0xFF.toByte()
                noise[1] = 0xD8.toByte()
            }
            Exif.read(noise)
        }
    }

    @Test
    fun localTimes() {
        assertEquals("2026-12-21T09:05:00", Exif.localTime("2026:12:21 09:05:00", null, null))
        assertEquals("2026-12-21T09:05:00.5-05:00", Exif.localTime("2026:12:21 09:05:00", " 5 ", "-05:00"))
        assertEquals("2026-12-21T09:05:00", Exif.localTime("2026:12:21 09:05:00", "ab", "+2"))
        assertNull(Exif.localTime("2026:13:21 09:05:00", null, null))
        assertNull(Exif.localTime("    :  :     :  :  ", null, null))
    }
}
