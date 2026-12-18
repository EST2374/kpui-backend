package dev.kpui.backend.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

/**
 * Opaque tokens: 256 random bits as base64url. The database keeps only [hash] of a token, so a
 * leaked copy of it signs nobody in; SHA-256 is enough (no slow hash), because a token has as
 * much entropy as its hash and cannot be guessed.
 */
public object Tokens {
    private val random = SecureRandom()

    /** A new token. */
    public fun next(): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** What the database stores for [token]: its SHA-256 in hex. */
    public fun hash(token: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))
}
