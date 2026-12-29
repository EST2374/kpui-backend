package dev.kpui.backend.server

import kotlin.math.abs

/**
 * A QR code (ISO/IEC 18004) of a short text, for showing the first account's token in a terminal:
 * bytes in UTF-8, the lowest error correction (a screen has no scratches), up to [MAX_BYTES].
 * No library, because this is the server's only one and takes a page.
 */
internal class QrCode private constructor(val size: Int) {
    private val dark = Array(size) { BooleanArray(size) }

    /** What belongs to the frame of the code and is neither data nor masked. */
    private val fixed = Array(size) { BooleanArray(size) }

    /** Whether the module at [x], [y] is dark; outside the code it is light. */
    fun isDark(x: Int, y: Int): Boolean = y in 0 until size && x in 0 until size && dark[y][x]

    /**
     * The code for a terminal, two modules to a character, black on white whatever the terminal's
     * colours are, with the light border that scanners need.
     */
    fun lines(): List<String> = (-BORDER until size + BORDER step 2).map { y ->
        buildString {
            append("\u001b[38;5;16;48;5;231m")
            for (x in -BORDER until size + BORDER) {
                append(if (isDark(x, y)) (if (isDark(x, y + 1)) '█' else '▀') else (if (isDark(x, y + 1)) '▄' else ' '))
            }
            append("\u001b[0m")
        }
    }

    private fun set(x: Int, y: Int, value: Boolean) {
        dark[y][x] = value
        fixed[y][x] = true
    }

    private fun frame(version: Int) {
        for (i in 0 until size) {
            set(6, i, i % 2 == 0)
            set(i, 6, i % 2 == 0)
        }
        for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
            for (dy in -4..4) for (dx in -4..4) {
                val ring = maxOf(abs(dx), abs(dy))
                if (cx + dx in 0 until size && cy + dy in 0 until size) set(cx + dx, cy + dy, ring != 2 && ring != 4)
            }
        }
        val centers = ALIGNMENT[version]
        for (cy in centers) for (cx in centers) {
            val atFinder = (cx == 6 && cy == 6) || (cx == 6 && cy == size - 7) || (cx == size - 7 && cy == 6)
            if (!atFinder) for (dy in -2..2) for (dx in -2..2) set(cx + dx, cy + dy, maxOf(abs(dx), abs(dy)) != 1)
        }
        format(0)
        if (version >= 7) {
            var rest = version
            repeat(12) { rest = (rest shl 1) xor ((rest ushr 11) * 0x1F25) }
            val bits = (version shl 12) or rest
            for (i in 0 until 18) {
                val value = bits ushr i and 1 == 1
                set(size - 11 + i % 3, i / 3, value)
                set(i / 3, size - 11 + i % 3, value)
            }
        }
    }

    /** The error correction (always the lowest) and [mask], twice. */
    private fun format(mask: Int) {
        val data = (1 shl 3) or mask
        var rest = data
        repeat(10) { rest = (rest shl 1) xor ((rest ushr 9) * 0x537) }
        val bits = ((data shl 10) or rest) xor 0x5412
        fun bit(i: Int) = bits ushr i and 1 == 1
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6))
        set(8, 8, bit(7))
        set(7, 8, bit(8))
        for (i in 9..14) set(14 - i, 8, bit(i))
        for (i in 0..7) set(size - 1 - i, 8, bit(i))
        for (i in 8..14) set(8, size - 15 + i, bit(i))
        set(8, size - 8, true)
    }

    /** Lays the bits of [codewords] in columns of two, up and down from the right. */
    private fun fill(codewords: ByteArray) {
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until size) for (x in intArrayOf(right, right - 1)) {
                val y = if ((right + 1) and 2 == 0) size - 1 - step else step
                if (fixed[y][x]) continue
                dark[y][x] = i < codewords.size * 8 && codewords[i / 8].toInt() ushr (7 - i % 8) and 1 == 1
                i++
            }
            right -= 2
        }
    }

    private fun mask(pattern: Int) {
        for (y in 0 until size) for (x in 0 until size) {
            val flip = when (pattern) {
                0 -> (x + y) % 2 == 0
                1 -> y % 2 == 0
                2 -> x % 3 == 0
                3 -> (x + y) % 3 == 0
                4 -> (x / 3 + y / 2) % 2 == 0
                5 -> x * y % 2 + x * y % 3 == 0
                6 -> (x * y % 2 + x * y % 3) % 2 == 0
                else -> ((x + y) % 2 + x * y % 3) % 2 == 0
            }
            if (flip && !fixed[y][x]) dark[y][x] = !dark[y][x]
        }
    }

    /** How hard the code is to read, by the standard's four rules. */
    private fun penalty(): Int {
        var result = 0
        for (rows in listOf(true, false)) for (a in 0 until size) {
            fun at(b: Int) = if (rows) dark[a][b] else dark[b][a]
            var run = 1
            for (b in 1..size) {
                if (b < size && at(b) == at(b - 1)) {
                    run++
                } else {
                    if (run >= 5) result += run - 2
                    run = 1
                }
            }
            for (b in 0..size - 11) {
                if (FINDER_LIKE.indices.all { at(b + it) == FINDER_LIKE[it] } || FINDER_LIKE.indices.all { at(b + 10 - it) == FINDER_LIKE[it] }) result += 40
            }
        }
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            if (dark[y][x] == dark[y][x + 1] && dark[y][x] == dark[y + 1][x] && dark[y][x] == dark[y + 1][x + 1]) result += 3
        }
        val percent = dark.sumOf { row -> row.count { it } } * 100 / (size * size)
        return result + abs(percent - 50) / 5 * 10
    }

    companion object {
        /** The longest text in bytes: version 9, the last one whose blocks are all of one length. */
        const val MAX_BYTES: Int = 230

        private const val BORDER = 4
        private val FINDER_LIKE = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
        private val ALIGNMENT = listOf(
            emptyList(), emptyList(), listOf(6, 18), listOf(6, 22), listOf(6, 26), listOf(6, 30), listOf(6, 34),
            listOf(6, 22, 38), listOf(6, 24, 42), listOf(6, 26, 46),
        )

        // Of versions 1 to 9 at the lowest error correction: the data in bytes, the blocks they are
        // divided into, and the bytes of error correction that each block gets.
        private val DATA = intArrayOf(0, 19, 34, 55, 80, 108, 136, 156, 194, 232)
        private val BLOCKS = intArrayOf(0, 1, 1, 1, 1, 1, 2, 2, 2, 2)
        private val CORRECTION = intArrayOf(0, 7, 10, 15, 20, 26, 18, 20, 24, 30)

        /** The code of [text], or null if it is longer than [MAX_BYTES]. */
        fun of(text: String): QrCode? {
            val bytes = text.toByteArray()
            val version = (1..9).firstOrNull { bytes.size + 2 <= DATA[it] } ?: return null
            val codewords = withCorrection(data(bytes, DATA[version]), BLOCKS[version], CORRECTION[version])
            return (0..7).map { pattern ->
                QrCode(17 + 4 * version).apply {
                    frame(version)
                    fill(codewords)
                    mask(pattern)
                    format(pattern)
                }
            }.minBy { it.penalty() }
        }

        /** The mode (bytes), the length, the bytes and the padding, in [size] bytes. */
        private fun data(bytes: ByteArray, size: Int): ByteArray {
            val nibbles = buildList {
                add(4)
                for (b in listOf(bytes.size) + bytes.map { it.toInt() and 0xff }) {
                    add(b ushr 4)
                    add(b and 15)
                }
                add(0)
            }
            return ByteArray(size) { i ->
                if (2 * i < nibbles.size) (nibbles[2 * i] shl 4 or nibbles[2 * i + 1]).toByte()
                else (if ((i - nibbles.size / 2) % 2 == 0) 0xEC else 0x11).toByte()
            }
        }

        private fun withCorrection(data: ByteArray, blocks: Int, correction: Int): ByteArray {
            val length = data.size / blocks
            val parts = List(blocks) { data.copyOfRange(it * length, (it + 1) * length) }
            val generator = generator(correction)
            val ends = parts.map { remainder(it, generator) }
            return ByteArray(data.size + blocks * correction) { i ->
                if (i < data.size) parts[i % blocks][i / blocks] else ends[(i - data.size) % blocks][(i - data.size) / blocks]
            }
        }

        // Reed-Solomon over GF(256) with the polynomial 0x11D.
        private fun times(a: Int, b: Int): Int {
            var product = 0
            for (i in 7 downTo 0) {
                product = (product shl 1) xor ((product ushr 7) * 0x11D)
                if (b ushr i and 1 == 1) product = product xor a
            }
            return product
        }

        private fun generator(degree: Int): IntArray {
            val result = IntArray(degree).also { it[degree - 1] = 1 }
            var root = 1
            repeat(degree) {
                for (i in 0 until degree) {
                    result[i] = times(result[i], root) xor (if (i + 1 < degree) result[i + 1] else 0)
                }
                root = times(root, 2)
            }
            return result
        }

        private fun remainder(data: ByteArray, generator: IntArray): ByteArray {
            val rest = IntArray(generator.size)
            for (b in data) {
                val factor = (b.toInt() and 0xff) xor rest[0]
                for (i in rest.indices) rest[i] = (if (i + 1 < rest.size) rest[i + 1] else 0) xor times(generator[i], factor)
            }
            return ByteArray(rest.size) { rest[it].toByte() }
        }
    }
}
