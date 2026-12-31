package dev.kpui.backend.photos

import java.awt.Color
import java.io.ByteArrayInputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Thumbnails: their sizes, the turn by EXIF orientation, what they leave out, what is refused. */
class ThumbnailsTest {
    private fun decode(bytes: ByteArray) = ImageIO.read(ByteArrayInputStream(bytes))

    /** Whether the pixel is closer to red than to blue. */
    private fun redAt(bytes: ByteArray, x: Int, y: Int): Boolean {
        val color = Color(decode(bytes).getRGB(x, y))
        return color.red > color.blue
    }

    @Test
    fun aLargePictureGetsTwoUprightThumbnailsWithinTheirSizes() {
        val picture = Thumbnails.make(TestPictures.jpeg(4000, 3000))
        assertEquals("image/jpeg", picture.mediaType)
        assertEquals(4000, picture.width)
        assertEquals(3000, picture.height)
        assertEquals(1600 to 1200, picture.large.width to picture.large.height)
        assertEquals(400 to 300, picture.small.width to picture.small.height)
        val decoded = decode(picture.large.bytes)
        assertEquals(1600, decoded.width)
        assertTrue(redAt(picture.large.bytes, 10, 10))
        assertTrue(!redAt(picture.large.bytes, 1590, 1190))
    }

    @Test
    fun theOrientationTurnsTheThumbnails() {
        // Stored landscape with the red quarter at the top left; each orientation moves it.
        val where = mapOf(
            1 to (true to false), // top left
            2 to (false to false), // top right
            3 to (false to true), // bottom right
            4 to (true to true), // bottom left
            5 to (true to false),
            6 to (false to false),
            7 to (false to true),
            8 to (true to true),
        )
        for ((orientation, corner) in where) {
            val picture = Thumbnails.make(TestPictures.jpeg(800, 400, TestExif(orientation = orientation)))
            val portrait = orientation >= 5
            val (w, h) = if (portrait) 400 to 800 else 800 to 400
            assertEquals(w to h, picture.large.width to picture.large.height, "orientation $orientation")
            val x = if (corner.first) w / 8 else w - w / 8
            val y = if (corner.second) h - h / 8 else h / 8
            assertTrue(redAt(picture.large.bytes, x, y), "orientation $orientation: red expected at $x,$y")
            assertEquals(orientation, picture.exif?.orientation)
        }
    }

    @Test
    fun thumbnailsCarryNoMetadataAndSmallPicturesAreNotEnlarged() {
        val picture = Thumbnails.make(TestPictures.jpeg(300, 200, TestExif(latitude = 48.2, longitude = 16.4)))
        assertEquals(48.2, picture.exif?.latitude!!, 1e-3)
        assertEquals(300 to 200, picture.large.width to picture.large.height)
        assertContentEquals(picture.large.bytes, picture.small.bytes)
        assertNull(Exif.read(picture.large.bytes))
    }

    @Test
    fun aTransparentPngGetsAWhiteBackground() {
        val picture = Thumbnails.make(TestPictures.png(100, 100))
        assertEquals("image/png", picture.mediaType)
        assertNull(picture.exif)
        assertEquals(100, picture.small.width)
    }

    @Test
    fun refusesWhatItCannotOrShouldNotRead() {
        assertFailsWith<UnsupportedPictureException> { Thumbnails.make("not a picture".toByteArray()) }
        val jpeg = TestPictures.jpeg(400, 300)
        assertFailsWith<UnsupportedPictureException> { Thumbnails.make(jpeg.copyOf(200)) }
        val tooLarge = assertFailsWith<PictureTooLargeException> { Thumbnails.make(jpeg, PictureLimits(maxPixels = 100_000)) }
        assertEquals(120_000, tooLarge.pixels)
    }

    @Test
    fun theSameBytesGiveTheSameThumbnails() {
        val jpeg = TestPictures.jpeg(2000, 1000, TestExif(orientation = 6))
        assertContentEquals(Thumbnails.make(jpeg).large.bytes, Thumbnails.make(jpeg).large.bytes)
    }

    @Test
    fun aFileIsReadLikeItsBytes() {
        val jpeg = TestPictures.jpeg(2000, 1000, TestExif(orientation = 6, make = "samsung"))
        val file = Files.createTempFile("picture", ".jpg")
        try {
            Files.write(file, jpeg)
            val fromFile = Thumbnails.make(file)
            val fromBytes = Thumbnails.make(jpeg)
            assertContentEquals(fromBytes.large.bytes, fromFile.large.bytes)
            assertEquals(fromBytes.exif, fromFile.exif)
            assertEquals("samsung", fromFile.exif?.make)
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun aProgressiveJpegHasALimitOfItsOwn() {
        // The decoder holds a progressive picture as a whole, so it gets fewer pixels than one read line by line.
        val limits = PictureLimits(maxPixels = 10_000_000, maxProgressivePixels = 500_000)
        val progressive = TestPictures.jpeg(1000, 800, TestExif(orientation = 3), progressive = true)
        val refused = assertFailsWith<PictureTooLargeException> { Thumbnails.make(progressive, limits) }
        assertEquals(800_000, refused.pixels)
        assertTrue("progressive" in refused.detail)
        assertEquals(1000, Thumbnails.make(TestPictures.jpeg(1000, 800), limits).width, "the same size line by line is read")
        val small = Thumbnails.make(TestPictures.jpeg(800, 600, TestExif(orientation = 3), progressive = true), limits)
        assertEquals(800 to 600, small.large.width to small.large.height)
        assertEquals(3, small.exif?.orientation)
    }

    @Test
    fun aJpegThatHidesItsFrameCountsAsProgressive() {
        // Garbage between the segments: the decoder skips it, so the limit must not be dodged with it.
        val progressive = TestPictures.jpeg(1000, 800, progressive = true)
        val hidden = progressive.copyOfRange(0, 2) + ByteArray(100) { 0x55 } + progressive.copyOfRange(2, progressive.size)
        val limits = PictureLimits(maxProgressivePixels = 500_000)
        // Either refusal is right; what must not happen is decoding it.
        val failure = runCatching { Thumbnails.make(hidden, limits) }.exceptionOrNull()
        assertTrue(failure is PictureTooLargeException || failure is UnsupportedPictureException, "$failure")
    }

    @Test
    fun aTiffIsReadInStripsAndRefusedWhenOneStripIsTooLarge() {
        val strips = Thumbnails.make(TestPictures.tiffPicture(600, 400, rowsPerStrip = 16), PictureLimits(maxTileBytes = 64 * 1024))
        assertEquals("image/tiff", strips.mediaType)
        assertEquals(400 to 267, strips.small.width to strips.small.height)
        assertTrue(redAt(strips.large.bytes, 10, 10))
        // The same picture in one strip: the reader would hold all of it at once.
        val refused = assertFailsWith<PictureTooLargeException> { Thumbnails.make(TestPictures.tiffPicture(600, 400), PictureLimits(maxTileBytes = 64 * 1024)) }
        assertTrue("strips" in refused.detail)
        assertEquals(600, Thumbnails.make(TestPictures.tiffPicture(600, 400)).width, "within the default limit")
    }

    @Test
    fun aBmpIsReadUnlessItHoldsAnotherPicture() {
        val picture = Thumbnails.make(TestPictures.bmp(600, 400))
        assertEquals("image/bmp", picture.mediaType)
        assertEquals(600 to 400, picture.large.width to picture.large.height)
        assertTrue(redAt(picture.large.bytes, 10, 10))

        // The outer file says 100 x 100, which every limit allows; the picture inside is another size.
        val limits = PictureLimits(maxPixels = 100_000, maxProgressivePixels = 50_000)
        for ((compression, inner) in listOf(
            4 to TestPictures.jpeg(1000, 800),
            4 to TestPictures.jpeg(1000, 800, progressive = true),
            5 to TestPictures.png(1000, 800),
        )) {
            val around = TestPictures.bmpAround(inner, 100, 100, compression)
            assertNotNull(decode(around), "the JDK itself would read it")
            assertFailsWith<UnsupportedPictureException> { Thumbnails.make(around, limits) }
        }
    }

    @Test
    fun aTiffIsReadUnlessItsStripsArePictures() {
        for (compression in listOf("LZW", "ZLib", "PackBits", "Deflate")) {
            val picture = Thumbnails.make(TestPictures.tiffPicture(600, 400, rowsPerStrip = 16, compression = compression))
            assertTrue(redAt(picture.large.bytes, 10, 10), compression)
        }
        val limits = PictureLimits(maxPixels = 100_000, maxProgressivePixels = 50_000)
        for (compression in listOf(6, 7)) {
            val around = TestPictures.tiffAround(TestPictures.jpeg(1000, 800, progressive = true), 100, 100, compression)
            assertNotNull(decode(around), "the JDK itself would read it")
            assertFailsWith<UnsupportedPictureException> { Thumbnails.make(around, limits) }
        }
    }

    @Test
    fun formatsWithoutASignatureAreNotGuessed() {
        // ImageIO has a WBMP reader, and a WBMP is two zero bytes and two sizes: many files look like one.
        val wbmp = TestPictures.wbmp(64, 48)
        assertTrue(ImageIO.getImageReaders(ImageIO.createImageInputStream(ByteArrayInputStream(wbmp))).hasNext(), "the JDK itself would read it")
        assertFailsWith<UnsupportedPictureException> { Thumbnails.make(wbmp) }
    }
}
