package dev.kpui.backend.photos

import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** A picture the JDK cannot decode (HEIC, WebP, a video, ciphertext) or one that is broken. */
public class UnsupportedPictureException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A picture with more pixels than the server decodes. */
public class PictureTooLargeException(public val pixels: Long) : Exception("The picture has $pixels pixels.")

/** A JPEG thumbnail as made: its bytes and its size in pixels. */
public class Thumbnail(public val bytes: ByteArray, public val width: Int, public val height: Int)

/** What [Thumbnails.make] found and made. */
public class Picture(
    /** The format's media type, for example `image/jpeg`. */
    public val mediaType: String,
    /** The stored pixels, before turning by [ExifData.orientation]. */
    public val width: Int,
    public val height: Int,
    public val exif: ExifData?,
    /** Upright, at most [Thumbnails.SMALL] pixels on its longer side. */
    public val small: Thumbnail,
    /** Upright, at most [Thumbnails.LARGE] pixels on its longer side. */
    public val large: Thumbnail,
)

/**
 * Thumbnails with the JDK's ImageIO, which reads JPEG, PNG, GIF, BMP and TIFF. The picture is
 * read subsampled to at most twice the large size, so a 200-megapixel panorama costs tens of
 * megabytes rather than gigabytes, then turned upright by its EXIF orientation and scaled down
 * in halving steps (a single bilinear step from far above would alias). Thumbnails are JPEGs
 * without metadata: they carry no place even when the original does.
 */
public object Thumbnails {
    /** The longer side of the small thumbnail: a cell of the photo grid on a dense screen. */
    public const val SMALL: Int = 400

    /** The longer side of the large thumbnail: the picture on a phone's screen. */
    public const val LARGE: Int = 1600

    private const val QUALITY = 0.82f

    init {
        // No disk cache for streams: the bytes are in memory already, and a server needs no temp files for this.
        ImageIO.setUseCache(false)
    }

    /** Reads [bytes] and makes both thumbnails; refuses pictures of more than [maxPixels]. */
    public fun make(bytes: ByteArray, maxPixels: Long): Picture {
        val input = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: throw UnsupportedPictureException("No image input.")
        input.use {
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: throw UnsupportedPictureException("Not a format the server reads.")
            try {
                reader.input = input
                return read(reader, bytes, maxPixels)
            } catch (e: PictureTooLargeException) {
                throw e
            } catch (e: UnsupportedPictureException) {
                throw e
            } catch (e: Exception) {
                // IIOException for broken or unsupported data (CMYK JPEGs, say), and the runtime
                // exceptions that some readers throw on malformed input.
                throw UnsupportedPictureException("The picture cannot be read: ${e.message}", e)
            } finally {
                reader.dispose()
            }
        }
    }

    private fun read(reader: ImageReader, bytes: ByteArray, maxPixels: Long): Picture {
        val width = reader.getWidth(0)
        val height = reader.getHeight(0)
        val pixels = width.toLong() * height
        if (pixels > maxPixels) throw PictureTooLargeException(pixels)
        val mediaType = reader.originatingProvider?.mimeTypes?.firstOrNull { it.startsWith("image/") } ?: "image/${reader.formatName.lowercase()}"
        val exif = if (mediaType == "image/jpeg") Exif.read(bytes) else null

        val param = reader.defaultReadParam
        val step = max(1, ceil(max(width, height) / (2.0 * LARGE)).toInt())
        param.setSourceSubsampling(step, step, 0, 0)
        val decoded = reader.read(0, param)
        val upright = orient(decoded, exif?.orientation ?: 1)
        val large = scale(upright, LARGE)
        val small = scale(large, SMALL)
        return Picture(mediaType, width, height, exif, encode(small), encode(large))
    }

    /** [image] turned as EXIF orientation [orientation] says, on white (thumbnails have no alpha). */
    private fun orient(image: BufferedImage, orientation: Int): BufferedImage {
        val w = image.width
        val h = image.height
        val swap = orientation in 5..8
        val transform = when (orientation) {
            2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w.toDouble(), 0.0)
            3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w.toDouble(), h.toDouble())
            4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h.toDouble())
            5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
            6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h.toDouble(), 0.0)
            7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, h.toDouble(), w.toDouble())
            8 -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w.toDouble())
            else -> AffineTransform()
        }
        val result = BufferedImage(if (swap) h else w, if (swap) w else h, BufferedImage.TYPE_INT_RGB)
        val g = result.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, result.width, result.height)
            g.drawImage(image, transform, null)
        } finally {
            g.dispose()
        }
        return result
    }

    /** [image] scaled down so that its longer side is at most [side]; never up. */
    private fun scale(image: BufferedImage, side: Int): BufferedImage {
        val longer = max(image.width, image.height)
        if (longer <= side) return image
        val factor = side.toDouble() / longer
        val targetW = max(1, (image.width * factor).roundToInt())
        val targetH = max(1, (image.height * factor).roundToInt())
        var current = image
        while (true) {
            val w = max(targetW, current.width / 2)
            val h = max(targetH, current.height / 2)
            val next = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val g = next.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.drawImage(current, 0, 0, w, h, null)
            } finally {
                g.dispose()
            }
            current = next
            if (w == targetW && h == targetH) return current
        }
    }

    private fun encode(image: BufferedImage): Thumbnail {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        try {
            MemoryCacheImageOutputStream(out).use { stream ->
                writer.output = stream
                val param = writer.defaultWriteParam
                param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                param.compressionQuality = QUALITY
                writer.write(null, IIOImage(image, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return Thumbnail(out.toByteArray(), image.width, image.height)
    }
}
