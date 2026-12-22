package dev.kpui.backend.sync

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.HexFormat

/**
 * Checking Ed25519 signatures (RFC 8032) with the JDK, for the signatures devices make over each
 * other's keys. The server only checks them, so that it stores nothing that no client could
 * accept; it never signs, and trusting a signature is the devices' decision.
 */
internal object Ed25519 {
    /** What precedes the 32 raw bytes of an Ed25519 public key in its X.509 form. */
    private val X509_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100")

    /**
     * Whether [signature] (64 bytes, base64url) is [publicKey]'s (32 bytes, base64url) over
     * [message]. A runtime without Ed25519 (a module missing from the image) is an error, not
     * a wrong signature: it would turn every device away with a reason that is not theirs.
     */
    fun verify(publicKey: String, message: ByteArray, signature: String): Boolean {
        val verifier = Signature.getInstance("Ed25519")
        val keys = KeyFactory.getInstance("Ed25519")
        return try {
            val key = Base64.getUrlDecoder().decode(publicKey)
            val bytes = Base64.getUrlDecoder().decode(signature)
            key.size == 32 && bytes.size == 64 && verifier.run {
                initVerify(keys.generatePublic(X509EncodedKeySpec(X509_PREFIX + key)))
                update(message)
                verify(bytes)
            }
        } catch (_: GeneralSecurityException) {
            false // not a point of the curve, or a malformed signature
        } catch (_: IllegalArgumentException) {
            false // not base64url
        }
    }
}
