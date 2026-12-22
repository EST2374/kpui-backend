package dev.kpui.backend.photos

import java.io.ByteArrayInputStream
import java.util.Random
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    private fun head(bytes: ByteArray): JpegHead? = MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { Exif.head(it) }

    @Test
    fun theHeadOfAJpegSaysWhatTheWholeFileSays() {
        for (progressive in listOf(false, true)) {
            val jpeg = TestPictures.jpeg(64, 48, full, progressive)
            val head = assertNotNull(head(jpeg))
            assertEquals(progressive, head.progressive)
            assertEquals(Exif.read(jpeg), Exif.readBlock(assertNotNull(head.exif)))
        }
        // The EXIF block after another segment, as files that went through an editor have it.
        val plain = TestPictures.jpeg(64, 48)
        val withExif = TestPictures.jpeg(64, 48, full)
        val exifSegment = withExif.copyOfRange(2, 2 + withExif.size - plain.size)
        val app0End = 4 + ((plain[4].toInt() and 0xFF) shl 8 or (plain[5].toInt() and 0xFF))
        val later = plain.copyOfRange(0, app0End) + exifSegment + plain.copyOfRange(app0End, plain.size)
        assertEquals("Galaxy S24", assertNotNull(head(later)?.exif).let(Exif::readBlock)?.model)

        assertNull(head(TestPictures.png(8, 8)))
        assertNull(head(ByteArray(0)))
        val noExif = assertNotNull(head(plain))
        assertNull(noExif.exif)
        assertEquals(false, noExif.progressive)
        // Cut off before the frame: nothing says how it is coded.
        assertNull(assertNotNull(head(withExif.copyOf(exifSegment.size + 2))).progressive)
    }

    @Test
    fun theHeadSurvivesBrokenFilesAndRefusesEndlessOnes() {
        val good = TestPictures.jpeg(16, 16, full, progressive = true)
        val random = Random(11)
        repeat(3000) {
            val bytes = good.copyOf()
            repeat(1 + random.nextInt(8)) { bytes[2 + random.nextInt(bytes.size - 2)] = random.nextInt(256).toByte() }
            for (candidate in listOf(bytes, bytes.copyOf(random.nextInt(bytes.size)))) {
                try {
                    head(candidate)?.exif?.let(Exif::readBlock)
                } catch (_: UnsupportedPictureException) {
                    // The one refusal the reading has.
                }
            }
        }
        // Thousands of empty comment segments before the frame.
        val comments = ByteArray(4 * 5000) { i -> byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 2)[i % 4] }
        val endless = good.copyOfRange(0, 2) + comments + good.copyOfRange(2, good.size)
        assertFailsWith<UnsupportedPictureException> { head(endless) }
        // A megabyte of fill bytes is given up on, not walked.
        val fill = good.copyOfRange(0, 2) + ByteArray(1 shl 20) { 0xFF.toByte() } + good.copyOfRange(2, good.size)
        assertNull(assertNotNull(head(fill)).progressive)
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
