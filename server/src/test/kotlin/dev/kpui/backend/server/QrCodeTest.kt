package dev.kpui.backend.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class QrCodeTest {
    @Test
    fun itGrowsWithTheTextUpToItsLimit() {
        assertEquals(21, assertNotNull(QrCode.of("kpui")).size)
        assertEquals(53, assertNotNull(QrCode.of("x".repeat(QrCode.MAX_BYTES))).size)
        assertNull(QrCode.of("x".repeat(QrCode.MAX_BYTES + 1)))
    }

    /** For a look with a scanner, one of each size: `zbarimg server/build/qr/&#42;.pbm`. */
    @Test
    fun everySizeIsWritten() {
        val directory = File("build/qr").apply { mkdirs() }
        for ((version, length) in listOf(17, 32, 53, 78, 106, 134, 154, 192, 230).withIndex()) {
            val text = "Server: https://kpui.example.org\nInvite: ".repeat(6).take(length)
            val code = assertNotNull(QrCode.of(text))
            assertEquals(21 + 4 * version, code.size)
            val rows = (-4 until code.size + 4).joinToString("\n") { y -> (-4 until code.size + 4).joinToString(" ") { x -> if (code.isDark(x, y)) "1" else "0" } }
            File(directory, "version-${version + 1}.pbm").writeText("P1\n${code.size + 8} ${code.size + 8}\n$rows\n")
        }
    }
}
