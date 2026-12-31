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
import javax.imageio.plugins.tiff.BaselineTIFFTagSet
import javax.imageio.plugins.tiff.TIFFDirectory
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import java.nio.file.Path
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** A picture the JDK cannot decode (HEIC, WebP, a video, ciphertext) or one that is broken. */
public class UnsupportedPictureException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A picture that would take more memory to decode than the server spends on one: [detail] says which limit. */
public class PictureTooLargeException(public val pixels: Long, public val detail: String) : Exception(detail)

/** How much of a picture [Thumbnails] decodes. */
public data class PictureLimits(
    /** The most pixels (width × height) of any picture. */
    val maxPixels: Long = 250_000_000,
    /**
     * The most pixels of a progressive JPEG. The decoder keeps every coefficient of such a
     * picture in memory outside the Java heap, 3 to 6 bytes a pixel, whatever size is asked
     * for, where other formats are read a few lines at a time.
     */
    val maxProgressivePixels: Long = 36_000_000,
    /** The most bytes one strip or tile of a TIFF may decode to; the reader holds one at a time. */
    val maxTileBytes: Long = 64L * 1024 * 1024,
)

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
 * Thumbnails with the JDK's ImageIO, which reads JPEG, PNG, GIF, BMP and TIFF, the last two only
 * when the pixels are their own and not another picture put inside. The picture is
 * read from its file, subsampled to at most twice the large size, so a 200-megapixel panorama
 * costs tens of megabytes rather than gigabytes ([PictureLimits] refuses the kinds that cannot be
 * read that way), then turned upright by its EXIF orientation and scaled down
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

    /** The formats read, by media type; ImageIO would also take WBMP, which has no signature to tell it by. */
    private val FORMATS = setOf("image/jpeg", "image/png", "image/gif", "image/bmp", "image/tiff")

    /**
     * The compressions of a BMP's own pixels: none, the two run-length encodings, and none with bit
     * masks. The others (4 and 5) say that the file holds a whole JPEG or PNG.
     */
    private val BMP_COMPRESSIONS = 0L..3L

    /**
     * The compressions of a TIFF's own pixels. Not among them: JPEG, in its old and its new form,
     * where each strip or tile is a whole JPEG file.
     */
    private val TIFF_COMPRESSIONS = setOf(
        BaselineTIFFTagSet.COMPRESSION_NONE,
        BaselineTIFFTagSet.COMPRESSION_CCITT_RLE,
        BaselineTIFFTagSet.COMPRESSION_CCITT_T_4,
        BaselineTIFFTagSet.COMPRESSION_CCITT_T_6,
        BaselineTIFFTagSet.COMPRESSION_LZW,
        BaselineTIFFTagSet.COMPRESSION_ZLIB,
        BaselineTIFFTagSet.COMPRESSION_PACKBITS,
        BaselineTIFFTagSet.COMPRESSION_DEFLATE,
    )

    /** Reads the picture in [file] and makes both thumbnails, within [limits]. */
    public fun make(file: Path, limits: PictureLimits = PictureLimits()): Picture =
        // Seeks in the file itself, so the picture's bytes never sit in memory.
        FileImageInputStream(file.toFile()).use { make(it, limits) }

    /** Reads the picture in [bytes] and makes both thumbnails, within [limits]. */
    public fun make(bytes: ByteArray, limits: PictureLimits = PictureLimits()): Picture =
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { make(it, limits) }

    private fun make(input: ImageInputStream, limits: PictureLimits): Picture {
        var reader: ImageReader? = null
        try {
            val head = Exif.head(input)
            input.seek(0)
            reader = ImageIO.getImageReaders(input).asSequence().firstOrNull { mediaTypeOf(it) in FORMATS }
                ?: throw UnsupportedPictureException("Not a format the server reads.")
            if (mediaTypeOf(reader) == "image/bmp" && bmpCompression(input) !in BMP_COMPRESSIONS) throw pictureInside("BMP")
            input.seek(0)
            reader.input = input
            return read(reader, head, limits)
        } catch (e: PictureTooLargeException) {
            throw e
        } catch (e: UnsupportedPictureException) {
            throw e
        } catch (e: OutOfMemoryError) {
            // A format whose reader allocates by what the file claims (one huge strip, say) asked
            // for more than the heap has. The request for that one array failed and nothing else
            // was lost, so this is one refused picture rather than a server error.
            throw PictureTooLargeException(0, "The picture takes more memory to read than the server has.")
        } catch (e: Exception) {
            // IIOException for broken or unsupported data (CMYK JPEGs, say), and the runtime
            // exceptions that some readers throw on malformed input.
            throw UnsupportedPictureException("The picture cannot be read: ${e.message}", e)
        } finally {
            reader?.dispose()
        }
    }

    private fun mediaTypeOf(reader: ImageReader): String =
        reader.originatingProvider?.mimeTypes?.firstOrNull { it.startsWith("image/") && !it.startsWith("image/x-") } ?: "image/${reader.formatName.lowercase()}"

    /** The compression field of the BMP in [input]; 0, none, for the oldest header, which has no such field. */
    private fun bmpCompression(input: ImageInputStream): Long {
        fun number(at: Long): Long {
            input.seek(at)
            // Least significant byte first; read here, since the stream's byte order is the reader's to set.
            return (0 until 4).fold(0L) { value, i -> value or (input.readUnsignedByte().toLong() shl (8 * i)) }
        }
        return if (number(at = 14) == 12L) 0 else number(at = 30)
    }

    /**
     * Refuses a [format] file that wraps another picture. ImageIO reads the inner one by what that
     * says of its own size and kind, which may be anything whatever the outer file says, so
     * [PictureLimits] would be checked against the wrong picture. Such files are rare, and the
     * client makes the thumbnails of what the server does not read.
     */
    private fun pictureInside(format: String) = UnsupportedPictureException("A $format with another picture inside is not read.")

    private fun read(reader: ImageReader, head: JpegHead?, limits: PictureLimits): Picture {
        val width = reader.getWidth(0)
        val height = reader.getHeight(0)
        val pixels = width.toLong() * height
        if (pixels > limits.maxPixels) throw PictureTooLargeException(pixels, "The picture has $pixels pixels; the server reads at most ${limits.maxPixels}.")
        val mediaType = mediaTypeOf(reader)
        if (mediaType == "image/jpeg" && head?.progressive != false && pixels > limits.maxProgressivePixels) {
            throw PictureTooLargeException(pixels, "The picture is a progressive JPEG of $pixels pixels; the server reads at most ${limits.maxProgressivePixels} of those.")
        }
        if (mediaType == "image/tiff") {
            val compression = TIFFDirectory.createFromMetadata(reader.getImageMetadata(0)).getTIFFField(BaselineTIFFTagSet.TAG_COMPRESSION)?.getAsInt(0)
            if (compression != null && compression !in TIFF_COMPRESSIONS) throw pictureInside("TIFF")
            // Strips count as tiles as wide as the picture. Four bytes a pixel when the reader cannot say.
            val bytesPerPixel = reader.getRawImageType(0)?.sampleModel?.let { model -> (0 until model.numBands).sumOf { (model.getSampleSize(it) + 7) / 8 } } ?: 4
            val tileBytes = reader.getTileWidth(0).toLong() * reader.getTileHeight(0) * bytesPerPixel
            if (tileBytes > limits.maxTileBytes) {
                throw PictureTooLargeException(pixels, "The TIFF's strips or tiles decode to $tileBytes bytes each; the server reads at most ${limits.maxTileBytes}.")
            }
        }
        val exif = head?.exif?.let(Exif::readBlock)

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
