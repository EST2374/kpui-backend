package dev.kpui.backend.auth

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Time-based one-time passwords (RFC 6238 over RFC 4226): HMAC-SHA1, 30-second steps, six
 * digits, which is what every authenticator app understands. Pure functions of a secret and a
 * time; [Auth] keeps the secrets and the last step used.
 */
public object Totp {
    /** The length of a step in seconds. */
    public const val STEP_SECONDS: Long = 30

    /** How many digits a code has. */
    public const val DIGITS: Int = 6

    /** Steps before and after the current one that are accepted, for clocks a little off. */
    public const val WINDOW: Int = 1

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val random = SecureRandom()

    /** A new secret of 160 bits (RFC 4226's recommendation), in base32 without padding. */
    public fun newSecret(): String = base32(ByteArray(20).also(random::nextBytes))

    /** The step [epochSeconds] falls in. */
    public fun step(epochSeconds: Long): Long = Math.floorDiv(epochSeconds, STEP_SECONDS)

    /** The code of [secret] (base32) for [step]. */
    public fun code(secret: String, step: Long): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(decodeBase32(secret), "HmacSHA1"))
        val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array())
        val offset = hash.last().toInt() and 0x0f
        val binary = ((hash[offset].toInt() and 0x7f) shl 24) or
            ((hash[offset + 1].toInt() and 0xff) shl 16) or
            ((hash[offset + 2].toInt() and 0xff) shl 8) or
            (hash[offset + 3].toInt() and 0xff)
        return (binary % 1_000_000).toString().padStart(DIGITS, '0')
    }

    /**
     * The step within [WINDOW] of [epochSeconds] whose code is [code] and that comes after
     * [lastStep] (a code is good once), or null.
     */
    public fun match(secret: String, code: String, epochSeconds: Long, lastStep: Long?): Long? {
        if (code.length != DIGITS || !code.all { it in '0'..'9' }) return null
        val now = step(epochSeconds)
        return (now - WINDOW..now + WINDOW).firstOrNull { candidate ->
            (lastStep == null || candidate > lastStep) && constantTimeEquals(code(secret, candidate), code)
        }
    }

    /** The `otpauth://` URI an authenticator app reads from a QR code. */
    public fun uri(secret: String, issuer: String, account: String): String {
        val label = encode("$issuer:$account")
        return "otpauth://totp/$label?secret=$secret&issuer=${encode(issuer)}&algorithm=SHA1&digits=$DIGITS&period=$STEP_SECONDS"
    }

    private fun encode(text: String): String = java.net.URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    private fun constantTimeEquals(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    internal fun base32(bytes: ByteArray): String = buildString {
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 31])
    }

    internal fun decodeBase32(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (char in text.uppercase()) {
            if (char == '=') break
            val value = ALPHABET.indexOf(char)
            require(value >= 0) { "not base32" }
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}
