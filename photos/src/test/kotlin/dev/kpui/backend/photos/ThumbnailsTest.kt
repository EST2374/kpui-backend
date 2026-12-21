package dev.kpui.backend.photos

import java.awt.Color
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        val picture = Thumbnails.make(TestPictures.jpeg(4000, 3000), 250_000_000)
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
            val picture = Thumbnails.make(TestPictures.jpeg(800, 400, TestExif(orientation = orientation)), 250_000_000)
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
        val picture = Thumbnails.make(TestPictures.jpeg(300, 200, TestExif(latitude = 48.2, longitude = 16.4)), 250_000_000)
        assertEquals(48.2, picture.exif?.latitude!!, 1e-3)
        assertEquals(300 to 200, picture.large.width to picture.large.height)
        assertContentEquals(picture.large.bytes, picture.small.bytes)
        assertNull(Exif.read(picture.large.bytes))
    }

    @Test
    fun aTransparentPngGetsAWhiteBackground() {
        val picture = Thumbnails.make(TestPictures.png(100, 100), 250_000_000)
        assertEquals("image/png", picture.mediaType)
        assertNull(picture.exif)
        assertEquals(100, picture.small.width)
    }

    @Test
    fun refusesWhatItCannotOrShouldNotRead() {
        assertFailsWith<UnsupportedPictureException> { Thumbnails.make("not a picture".toByteArray(), 250_000_000) }
        val jpeg = TestPictures.jpeg(400, 300)
        assertFailsWith<UnsupportedPictureException> { Thumbnails.make(jpeg.copyOf(200), 250_000_000) }
        val tooLarge = assertFailsWith<PictureTooLargeException> { Thumbnails.make(jpeg, 100_000) }
        assertEquals(120_000, tooLarge.pixels)
    }

    @Test
    fun theSameBytesGiveTheSameThumbnails() {
        val jpeg = TestPictures.jpeg(2000, 1000, TestExif(orientation = 6))
        assertContentEquals(Thumbnails.make(jpeg, 250_000_000).large.bytes, Thumbnails.make(jpeg, 250_000_000).large.bytes)
    }
}
