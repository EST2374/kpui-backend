package dev.kpui.backend.photos

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.imageio.stream.ImageInputStream

/**
 * What a picture's EXIF says that the photos payload keeps: the camera, the orientation, when it
 * was taken (local time, with the offset when the camera wrote one), and where.
 */
public data class ExifData(
    val make: String? = null,
    val model: String? = null,
    /** 1 to 8, as in TIFF: how to turn the stored pixels to show them upright. */
    val orientation: Int? = null,
    /** `2026-05-01T14:03:22`, with `.123` and `+02:00` when the camera wrote them. */
    val takenAt: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** Metres above sea level; negative below it. */
    val altitude: Double? = null,
)

/** What [Exif.head] found before a JPEG's picture data. */
internal class JpegHead(
    /** The TIFF structure of the first `Exif` APP1 segment, for [Exif.readBlock]. */
    val exif: ByteArray?,
    /**
     * Whether the frame is progressive (or another kind that is decoded as a whole); null if
     * the reading stopped before a frame, which callers take as "may be".
     */
    val progressive: Boolean?,
)

/**
 * Reads the EXIF block (APP1) of a JPEG: the few tags of [ExifData], from IFD0, the Exif IFD and
 * the GPS IFD. The bytes come from users, so every read is checked against the block's bounds,
 * each IFD is read once, and anything malformed simply ends the reading with what was found
 * so far. A full EXIF library would read far more than the payload keeps; this is the part
 * that matters, in one small file without a new dependency.
 */
public object Exif {
    private const val SOI = 0xD8
    private const val SOS = 0xDA
    private const val EOI = 0xD9
    private const val APP1 = 0xE1

    /** Entries of one IFD beyond which the block is taken as broken. */
    private const val MAX_ENTRIES = 1000

    /** Segments before the picture data beyond which a JPEG is refused. */
    private const val MAX_SEGMENTS = 2000

    /** Fill bytes (FF) before one marker beyond which [head] stops looking. */
    private const val MAX_FILL = 64

    /** The EXIF of [jpeg], or null if it is not a JPEG or has no EXIF block. */
    public fun read(jpeg: ByteArray): ExifData? {
        val tiff = findApp1(jpeg) ?: return null
        return runCatching { Tiff(jpeg, tiff.first, tiff.second).read() }.getOrNull()
    }

    /** The EXIF in [block], the TIFF structure of an APP1 segment after its `Exif` header. */
    public fun readBlock(block: ByteArray): ExifData? = runCatching { Tiff(block, 0, block.size).read() }.getOrNull()

    /**
     * What the segments of the JPEG in [input] before its picture data say, read by seeking from
     * segment to segment, so that a large file is never loaded: the EXIF block and whether the
     * picture is progressive. Null if [input] is not a JPEG. Leaves the stream anywhere.
     */
    internal fun head(input: ImageInputStream): JpegHead? {
        input.seek(0)
        if (input.read() != 0xFF || input.read() != SOI) return null
        var exif: ByteArray? = null
        var at = 2L
        // Cameras write a dozen segments; a file with thousands of them is made to be slow to read.
        repeat(MAX_SEGMENTS) {
            input.seek(at)
            if (input.read() != 0xFF) return JpegHead(exif, progressive = null)
            var marker = input.read()
            var fill = 0
            while (marker == 0xFF) {
                if (++fill > MAX_FILL) return JpegHead(exif, progressive = null)
                at++
                marker = input.read()
            }
            when {
                marker < 0 || marker == SOS || marker == EOI -> return JpegHead(exif, progressive = null)
                marker == 0x01 || marker in 0xD0..0xD7 -> at += 2 // markers without a length
                else -> {
                    val high = input.read()
                    val low = input.read()
                    if (low < 0) return JpegHead(exif, progressive = null)
                    val length = (high shl 8) or low
                    if (length < 2) return JpegHead(exif, progressive = null)
                    // A start of frame: C0 and C1 are read line by line, C2 holds the whole picture's coefficients.
                    if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return JpegHead(exif, progressive = marker != 0xC0 && marker != 0xC1)
                    if (marker == APP1 && exif == null && length >= 8) {
                        val header = ByteArray(6)
                        if (input.read(header) == 6 && String(header, Charsets.ISO_8859_1) == "Exif\u0000\u0000") {
                            val block = ByteArray(length - 8)
                            if (readFully(input, block)) exif = block
                        }
                    }
                    at += 2 + length
                }
            }
        }
        throw UnsupportedPictureException("The JPEG has more than $MAX_SEGMENTS segments before its picture.")
    }

    /** Where the TIFF structure of the first `Exif` APP1 segment starts, and where it ends. */
    private fun findApp1(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != SOI) return null
        var at = 2
        while (at + 4 <= bytes.size) {
            if (u8(bytes, at) != 0xFF) return null
            val marker = u8(bytes, at + 1)
            if (marker == 0xFF) {
                at++ // fill byte
                continue
            }
            if (marker == SOS || marker == EOI) return null
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                at += 2 // markers without a length
                continue
            }
            val length = (u8(bytes, at + 2) shl 8) or u8(bytes, at + 3)
            if (length < 2) return null
            val start = at + 4
            val end = at + 2 + length
            if (end > bytes.size) return null
            if (marker == APP1 && end - start >= 6 && String(bytes, start, 6, Charsets.ISO_8859_1) == "Exif\u0000\u0000") return (start + 6) to end
            at = end
        }
        return null
    }

    private fun readFully(input: ImageInputStream, target: ByteArray): Boolean {
        var done = 0
        while (done < target.size) {
            val n = input.read(target, done, target.size - done)
            if (n < 0) return false
            done += n
        }
        return true
    }

    private fun u8(bytes: ByteArray, at: Int) = bytes[at].toInt() and 0xFF

    /** The TIFF structure in [bytes] from [start] to [end]; offsets in it count from [start]. */
    private class Tiff(private val bytes: ByteArray, private val start: Int, private val end: Int) {
        private var little = false

        fun read(): ExifData? {
            if (end - start < 8) return null
            little = when (String(bytes, start, 2, Charsets.ISO_8859_1)) {
                "II" -> true
                "MM" -> false
                else -> return null
            }
            if (u16(2) != 42) return null
            val ifd0 = entries(u32(4)) ?: return null
            val exif = ifd0[0x8769]?.long(0)?.let { entries(it) }.orEmpty()
            val gps = ifd0[0x8825]?.long(0)?.let { entries(it) }.orEmpty()

            val taken = (exif[0x9003] ?: exif[0x9004])?.ascii()?.let { localTime(it, exif[0x9291]?.ascii(), (exif[0x9011] ?: exif[0x9010])?.ascii()) }
            var latitude = gps[0x0002]?.degrees()?.let { if (gps[0x0001]?.ascii()?.startsWith("S") == true) -it else it }?.takeIf { it in -90.0..90.0 }
            var longitude = gps[0x0004]?.degrees()?.let { if (gps[0x0003]?.ascii()?.startsWith("W") == true) -it else it }?.takeIf { it in -180.0..180.0 }
            // Cameras without a fix sometimes write zeros instead of nothing.
            if (latitude == null || longitude == null || (latitude == 0.0 && longitude == 0.0)) {
                latitude = null
                longitude = null
            }
            val altitude = if (latitude == null) {
                null
            } else {
                gps[0x0006]?.rational(0)?.let { if (gps[0x0005]?.long(0) == 1L) -it else it }?.takeIf { it in -20_000.0..100_000.0 }
            }
            return ExifData(
                make = ifd0[0x010F]?.ascii()?.let(::clean),
                model = ifd0[0x0110]?.ascii()?.let(::clean),
                orientation = ifd0[0x0112]?.long(0)?.toInt()?.takeIf { it in 1..8 },
                takenAt = taken,
                latitude = latitude,
                longitude = longitude,
                altitude = altitude,
            )
        }

        /** One IFD entry: its type, count, and where its value lies. */
        inner class Entry(private val type: Int, private val count: Long, private val valueAt: Int) {
            private val size = when (type) {
                1, 2, 6, 7 -> 1
                3, 8 -> 2
                4, 9, 11 -> 4
                5, 10, 12 -> 8
                else -> 0
            }

            /** Where the value's [index]-th item starts, or null if outside the block. */
            private fun at(index: Int): Int? {
                if (size == 0 || index >= count) return null
                val total = size * count
                val base = if (total <= 4) valueAt else start + u32(valueAt - start).let { if (it < 0 || it > end - start) return null else it.toInt() }
                val position = base + index * size
                return position.takeIf { it >= start && it + size <= end }
            }

            /** A whole number (BYTE, SHORT, LONG and their signed kinds). */
            fun long(index: Int): Long? {
                val at = at(index) ?: return null
                return when (type) {
                    1, 7 -> (bytes[at].toInt() and 0xFF).toLong()
                    6 -> bytes[at].toLong()
                    3 -> u16(at - start).toLong()
                    8 -> u16(at - start).toShort().toLong()
                    4 -> u32(at - start)
                    9 -> u32(at - start).toInt().toLong()
                    else -> null
                }
            }

            /** A fraction (RATIONAL or SRATIONAL); null if its denominator is 0. */
            fun rational(index: Int): Double? {
                val at = at(index) ?: return null
                if (type != 5 && type != 10) return null
                val numerator = u32(at - start).let { if (type == 10) it.toInt().toLong() else it }
                val denominator = u32(at - start + 4).let { if (type == 10) it.toInt().toLong() else it }
                if (denominator == 0L) return null
                return numerator.toDouble() / denominator
            }

            /** Text (ASCII, or UNDEFINED as some cameras write it), up to the first NUL. */
            fun ascii(): String? {
                if ((type != 2 && type != 7) || count > 1024) return null
                val first = at(0) ?: return null
                val last = at(count.toInt() - 1) ?: return null
                val text = String(bytes, first, last - first + 1, Charsets.UTF_8)
                return text.substringBefore('\u0000')
            }

            /** Degrees from GPS's three rationals: degrees, minutes, seconds. */
            fun degrees(): Double? {
                val degrees = rational(0) ?: return null
                val minutes = rational(1) ?: 0.0
                val seconds = rational(2) ?: 0.0
                return degrees + minutes / 60 + seconds / 3600
            }
        }

        /** The entries of the IFD at [offset], by tag; null if it lies outside the block. */
        private fun entries(offset: Long): Map<Int, Entry>? {
            if (offset < 8 || offset + 2 > end - start) return null
            val at = offset.toInt()
            val count = u16(at)
            if (count > MAX_ENTRIES || at + 2 + count * 12 > end - start) return null
            val result = HashMap<Int, Entry>()
            for (i in 0 until count) {
                val entry = at + 2 + i * 12
                result.putIfAbsent(u16(entry), Entry(u16(entry + 2), u32(entry + 4), start + entry + 8))
            }
            return result
        }

        private fun u16(offset: Int): Int {
            val a = bytes[start + offset].toInt() and 0xFF
            val b = bytes[start + offset + 1].toInt() and 0xFF
            return if (little) a or (b shl 8) else (a shl 8) or b
        }

        private fun u32(offset: Int): Long {
            val a = u16(offset).toLong()
            val b = u16(offset + 2).toLong()
            return if (little) a or (b shl 16) else (a shl 16) or b
        }
    }

    private val EXIF_TIME = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss")
    private val PAYLOAD_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")
    private val OFFSET = Regex("^[+-][0-9]{2}:[0-9]{2}$")

    /** `2026:05:01 14:03:22` with sub-seconds and offset as the payload's `taken_at`, or null. */
    internal fun localTime(dateTime: String, subSeconds: String?, offset: String?): String? {
        val time = try {
            LocalDateTime.parse(dateTime.trim(), EXIF_TIME)
        } catch (_: DateTimeParseException) {
            return null
        }
        val text = StringBuilder(time.format(PAYLOAD_TIME))
        subSeconds?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.let { text.append('.').append(it.take(9)) }
        offset?.trim()?.takeIf { OFFSET.matches(it) }?.let { text.append(it) }
        return text.toString()
    }

    /** Printable text of at most 100 characters, or null if nothing is left. */
    private fun clean(text: String): String? =
        text.filter { !it.isISOControl() }.trim().take(100).trim().takeIf { it.isNotEmpty() }
}
