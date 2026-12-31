package dev.kpui.backend.photos

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream

/** What a test picture's EXIF block says; null fields are left out. */
data class TestExif(
    val make: String? = null,
    val model: String? = null,
    val orientation: Int? = null,
    /** `2026:05:01 14:03:22`, as EXIF writes it. */
    val dateTimeOriginal: String? = null,
    val subSeconds: String? = null,
    val offset: String? = null,
    /** Degrees; negative is south. */
    val latitude: Double? = null,
    /** Degrees; negative is west. */
    val longitude: Double? = null,
    /** Metres; negative is below sea level. */
    val altitude: Double? = null,
    val littleEndian: Boolean = false,
)

/** Pictures for tests: JPEGs with an EXIF block written here, plain PNGs, BMPs, TIFFs and a WBMP. */
object TestPictures {
    /**
     * A [width] × [height] JPEG, red in its top-left quarter and blue elsewhere (so a test can
     * tell where the top-left went after turning), with [exif] as an APP1 block if given.
     */
    fun jpeg(width: Int, height: Int, exif: TestExif? = null, progressive: Boolean = false): ByteArray {
        val image = marked(width, height, BufferedImage.TYPE_INT_RGB)
        val bytes = if (progressive) encodeProgressive(image) else encode(image, "jpeg")
        if (exif == null) return bytes
        val tiff = tiff(exif)
        val segment = ByteArrayOutputStream()
        segment.write(0xFF)
        segment.write(0xE1)
        val length = 2 + 6 + tiff.size
        segment.write(length shr 8)
        segment.write(length and 0xFF)
        segment.write("Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1))
        segment.write(tiff)
        // Right after SOI, where cameras put it.
        return bytes.copyOfRange(0, 2) + segment.toByteArray() + bytes.copyOfRange(2, bytes.size)
    }

    /** A PNG with transparency, marked like [jpeg]. */
    fun png(width: Int, height: Int): ByteArray = encode(marked(width, height, BufferedImage.TYPE_INT_ARGB), "png")

    /** A BMP marked like [jpeg]. */
    fun bmp(width: Int, height: Int): ByteArray = encode(marked(width, height, BufferedImage.TYPE_INT_RGB), "bmp")

    /** A BMP that says it is [width] × [height] and holds the file [picture]: a JPEG ([compression] 4) or a PNG (5). */
    fun bmpAround(picture: ByteArray, width: Int, height: Int, compression: Int): ByteArray =
        ByteBuffer.allocate(54 + picture.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("BM".toByteArray()).putInt(capacity()).putInt(0).putInt(54)
            putInt(40).putInt(width).putInt(height).putShort(1).putShort(24).putInt(compression).putInt(picture.size)
            repeat(4) { putInt(0) }
            put(picture)
        }.array()

    /** A TIFF that says it is [width] × [height], and whose only strip is the file [jpeg] ([compression] 7, or 6 for the old form). */
    fun tiffAround(jpeg: ByteArray, width: Int, height: Int, compression: Int): ByteArray {
        val fields = 10
        val bits = 8 + 2 + fields * 12 + 4
        return ByteBuffer.allocate(bits + 6 + jpeg.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            fun short(tag: Int, value: Int) = putShort(tag.toShort()).putShort(3).putInt(1).putShort(value.toShort()).putShort(0)
            fun long(tag: Int, value: Int) = putShort(tag.toShort()).putShort(4).putInt(1).putInt(value)
            put("II".toByteArray()).putShort(42).putInt(8).putShort(fields.toShort())
            short(256, width)
            short(257, height)
            putShort(258).putShort(3).putInt(3).putInt(bits) // three samples of eight bits, listed behind the fields
            short(259, compression)
            short(262, 2) // RGB
            long(273, bits + 6)
            short(277, 3)
            short(278, height)
            long(279, jpeg.size)
            short(284, 1)
            putInt(0)
            repeat(3) { putShort(8) }
            put(jpeg)
        }.array()
    }

    /**
     * A TIFF marked like [jpeg], in strips of [rowsPerStrip] rows; all rows in one strip by default.
     * [compression] is ImageIO's name for one, such as `LZW`; null for none.
     */
    fun tiffPicture(width: Int, height: Int, rowsPerStrip: Int = height, compression: String? = null): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("tiff").next()
        val out = ByteArrayOutputStream()
        try {
            MemoryCacheImageOutputStream(out).use { stream ->
                writer.output = stream
                val param = writer.defaultWriteParam
                param.tilingMode = ImageWriteParam.MODE_EXPLICIT
                // A "tile" as wide as the picture is written as a strip.
                param.setTiling(width, rowsPerStrip, 0, 0)
                if (compression != null) {
                    param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    param.compressionType = compression
                }
                writer.write(null, IIOImage(marked(width, height, BufferedImage.TYPE_INT_RGB), null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }

    /** A WBMP, the one format ImageIO reads that the server refuses: it has no signature. */
    fun wbmp(width: Int, height: Int): ByteArray = encode(BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY), "wbmp")

    private fun encodeProgressive(image: BufferedImage): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        try {
            MemoryCacheImageOutputStream(out).use { stream ->
                writer.output = stream
                val param = writer.defaultWriteParam
                param.progressiveMode = ImageWriteParam.MODE_DEFAULT
                writer.write(null, IIOImage(image, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }

    private fun marked(width: Int, height: Int, type: Int): BufferedImage {
        val image = BufferedImage(width, height, type)
        val g = image.createGraphics()
        g.color = Color.BLUE
        g.fillRect(0, 0, width, height)
        g.color = Color.RED
        g.fillRect(0, 0, width / 2, height / 2)
        g.dispose()
        return image
    }

    private fun encode(image: BufferedImage, format: String): ByteArray {
        val out = ByteArrayOutputStream()
        check(ImageIO.write(image, format, out)) { "No $format writer" }
        return out.toByteArray()
    }

    private class Entry(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    /** The TIFF structure of [exif]: IFD0, then the Exif IFD and the GPS IFD, then their values. */
    fun tiff(exif: TestExif): ByteArray {
        val order = if (exif.littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        fun ascii(tag: Int, text: String) = (text.toByteArray(Charsets.UTF_8) + 0).let { Entry(tag, 2, it.size, it) }
        fun short(tag: Int, value: Int) = Entry(tag, 3, 1, ByteBuffer.allocate(2).order(order).putShort(value.toShort()).array())
        fun long(tag: Int, value: Long) = Entry(tag, 4, 1, ByteBuffer.allocate(4).order(order).putInt(value.toInt()).array())
        fun byte(tag: Int, value: Int) = Entry(tag, 1, 1, byteArrayOf(value.toByte()))
        fun rationals(tag: Int, vararg values: Pair<Long, Long>) =
            Entry(tag, 5, values.size, ByteBuffer.allocate(8 * values.size).order(order).apply { values.forEach { putInt(it.first.toInt()); putInt(it.second.toInt()) } }.array())
        fun dms(degrees: Double): Array<Pair<Long, Long>> {
            val d = degrees.toLong()
            val minutes = (degrees - d) * 60
            val m = minutes.toLong()
            val s = Math.round((minutes - m) * 60 * 1000)
            return arrayOf(d to 1L, m to 1L, s to 1000L)
        }

        val exifIfd = listOfNotNull(
            exif.dateTimeOriginal?.let { ascii(0x9003, it) },
            exif.offset?.let { ascii(0x9011, it) },
            exif.subSeconds?.let { ascii(0x9291, it) },
        )
        val gpsIfd = buildList {
            exif.latitude?.let { add(ascii(0x0001, if (it < 0) "S" else "N")); add(rationals(0x0002, *dms(Math.abs(it)))) }
            exif.longitude?.let { add(ascii(0x0003, if (it < 0) "W" else "E")); add(rationals(0x0004, *dms(Math.abs(it)))) }
            exif.altitude?.let { add(byte(0x0005, if (it < 0) 1 else 0)); add(rationals(0x0006, Math.round(Math.abs(it) * 10) to 10L)) }
        }
        // Offsets of the sub-IFDs are filled in once the layout is known; placeholders first.
        val ifd0 = listOfNotNull(
            exif.make?.let { ascii(0x010F, it) },
            exif.model?.let { ascii(0x0110, it) },
            exif.orientation?.let { short(0x0112, it) },
            if (exifIfd.isNotEmpty()) long(0x8769, 0) else null,
            if (gpsIfd.isNotEmpty()) long(0x8825, 0) else null,
        )
        val ifds = listOf(ifd0, exifIfd, gpsIfd).filter { it.isNotEmpty() || it === ifd0 }
        fun ifdSize(entries: List<Entry>) = 2 + entries.size * 12 + 4
        val ifdOffsets = ArrayList<Int>()
        var at = 8
        for (ifd in ifds) {
            ifdOffsets += at
            at += ifdSize(ifd)
        }
        val dataStart = at
        val exifOffset = if (exifIfd.isNotEmpty()) ifdOffsets[ifds.indexOf(exifIfd)] else 0
        val gpsOffset = if (gpsIfd.isNotEmpty()) ifdOffsets[ifds.indexOf(gpsIfd)] else 0
        val values = ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(64 * 1024).order(order)
        buffer.put(if (exif.littleEndian) "II".toByteArray() else "MM".toByteArray())
        buffer.putShort(42)
        buffer.putInt(8)
        for (ifd in ifds) {
            buffer.putShort(ifd.size.toShort())
            for (entry in ifd.sortedBy { it.tag }) {
                val value = when (entry.tag) {
                    0x8769 -> ByteBuffer.allocate(4).order(order).putInt(exifOffset).array()
                    0x8825 -> ByteBuffer.allocate(4).order(order).putInt(gpsOffset).array()
                    else -> entry.value
                }
                buffer.putShort(entry.tag.toShort())
                buffer.putShort(entry.type.toShort())
                buffer.putInt(entry.count)
                if (value.size <= 4) {
                    buffer.put(value.copyOf(4))
                } else {
                    buffer.putInt(dataStart + values.size())
                    values.write(value)
                }
            }
            buffer.putInt(0)
        }
        buffer.put(values.toByteArray())
        return buffer.array().copyOf(buffer.position())
    }
}
