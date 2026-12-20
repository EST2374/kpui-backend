package dev.kpui.backend.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TotpTest {
    // RFC 6238, appendix B: the SHA-1 secret is "12345678901234567890"; its codes are eight
    // digits there, and six-digit codes are their last six.
    private val secret = Totp.base32("12345678901234567890".toByteArray())

    @Test
    fun codesMatchRfc6238() {
        for ((time, code) in listOf(59L to "287082", 1111111109L to "081804", 1234567890L to "005924", 20000000000L to "353130")) {
            assertEquals(code, Totp.code(secret, Totp.step(time)), "at $time")
        }
    }

    @Test
    fun base32RoundTrips() {
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", secret)
        val bytes = ByteArray(20) { it.toByte() }
        assertEquals(bytes.toList(), Totp.decodeBase32(Totp.base32(bytes)).toList())
    }

    @Test
    fun aCodeMatchesOneStepEitherSideAndOnlyOnce() {
        val step = Totp.step(1234567890)
        val code = Totp.code(secret, step)
        assertEquals(step, Totp.match(secret, code, 1234567890 + 30, null))
        assertEquals(step, Totp.match(secret, code, 1234567890 - 30, null))
        assertNull(Totp.match(secret, code, 1234567890 + 60, null))
        assertNull(Totp.match(secret, code, 1234567890, lastStep = step), "used already")
        assertNull(Totp.match(secret, "12345", 1234567890, null))
        assertNull(Totp.match(secret, "abcdef", 1234567890, null))
    }

    @Test
    fun theUriNamesIssuerAndAccount() {
        assertEquals(
            "otpauth://totp/kpui%3Aalice?secret=$secret&issuer=kpui&algorithm=SHA1&digits=6&period=30",
            Totp.uri(secret, "kpui", "alice"),
        )
    }
}
