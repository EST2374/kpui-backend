package dev.kpui.backend.testing

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * A passkey in software, for tests: it answers a server's WebAuthn options as a platform
 * authenticator would, with attestation `none`, and can be told to answer wrongly. [algorithm]
 * is a COSE algorithm: -7 (ES256), -8 (EdDSA) or -257 (RS256).
 */
class SoftAuthenticator(
    val rpId: String,
    val origin: String,
    val algorithm: Int = -7,
    /** Whether its signature counter grows with each use; synced passkeys keep it at 0. */
    val counting: Boolean = false,
    /** Whether it says it is synced (backup eligible and backed up). */
    val synced: Boolean = true,
) {
    val credentialId: ByteArray = ByteArray(16).also(random::nextBytes)
    private val keys: KeyPair = when (algorithm) {
        -7 -> KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        -8 -> KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        -257 -> KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        else -> error("unsupported algorithm $algorithm")
    }

    /** The user handle the server gave when the passkey was made. */
    var userHandle: ByteArray? = null
        private set
    var signCount: Long = 0
        private set

    /** `RegistrationResponseJSON` for the options' [challenge] and [userId] (base64url). */
    fun register(
        challenge: String,
        userId: String,
        type: String = "webauthn.create",
        origin: String = this.origin,
        rpId: String = this.rpId,
        userVerified: Boolean = true,
    ): String {
        userHandle = decode(userId)
        val clientData = clientData(type, challenge, origin)
        val authData = authenticatorData(rpId, userVerified, attested = true)
        val attestation = Cbor.encode(linkedMapOf("fmt" to "none", "attStmt" to emptyMap<String, Any>(), "authData" to authData))
        val id = encode(credentialId)
        return """{"id":"$id","rawId":"$id","type":"public-key","authenticatorAttachment":"platform","clientExtensionResults":{},""" +
            """"response":{"clientDataJSON":"${encode(clientData)}","attestationObject":"${encode(attestation)}","transports":["internal","hybrid"]}}"""
    }

    /** `AuthenticationResponseJSON` for the options' [challenge]. */
    fun signIn(
        challenge: String,
        type: String = "webauthn.get",
        origin: String = this.origin,
        rpId: String = this.rpId,
        userVerified: Boolean = true,
        userHandle: ByteArray? = this.userHandle,
        tamper: Boolean = false,
    ): String {
        if (counting) signCount++
        val clientData = clientData(type, challenge, origin)
        val authData = authenticatorData(rpId, userVerified, attested = false)
        val signed = authData + MessageDigest.getInstance("SHA-256").digest(clientData)
        val signature = Signature.getInstance(signatureAlgorithm()).run {
            initSign(keys.private)
            update(signed)
            sign()
        }
        if (tamper) signature[signature.size - 1] = (signature.last().toInt() xor 1).toByte()
        val id = encode(credentialId)
        val handle = userHandle?.let { "\"${encode(it)}\"" } ?: "null"
        return """{"id":"$id","rawId":"$id","type":"public-key","clientExtensionResults":{},""" +
            """"response":{"clientDataJSON":"${encode(clientData)}","authenticatorData":"${encode(authData)}","signature":"${encode(signature)}","userHandle":$handle}}"""
    }

    /** Pretends to be a copy of the authenticator whose counter fell behind. */
    fun rewindCounter(by: Long) {
        signCount -= by
    }

    private fun clientData(type: String, challenge: String, origin: String): ByteArray =
        """{"type":"$type","challenge":"$challenge","origin":"$origin","crossOrigin":false}""".toByteArray()

    private fun authenticatorData(rpId: String, userVerified: Boolean, attested: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(MessageDigest.getInstance("SHA-256").digest(rpId.toByteArray()))
        var flags = 0x01
        if (userVerified) flags = flags or 0x04
        if (synced) flags = flags or 0x08 or 0x10
        if (attested) flags = flags or 0x40
        out.write(flags)
        out.write(byteArrayOf((signCount ushr 24).toByte(), (signCount ushr 16).toByte(), (signCount ushr 8).toByte(), signCount.toByte()))
        if (attested) {
            out.write(ByteArray(16))
            out.write(credentialId.size ushr 8)
            out.write(credentialId.size and 0xff)
            out.write(credentialId)
            out.write(coseKey())
        }
        return out.toByteArray()
    }

    /** The public key as a COSE key (RFC 9053). */
    fun coseKey(): ByteArray = Cbor.encode(
        when (algorithm) {
            -7 -> {
                val point = (keys.public as ECPublicKey).w
                linkedMapOf(1L to 2L, 3L to -7L, -1L to 1L, -2L to unsigned(point.affineX, 32), -3L to unsigned(point.affineY, 32))
            }
            -8 -> linkedMapOf(1L to 1L, 3L to -8L, -1L to 6L, -2L to keys.public.encoded.takeLast(32).toByteArray())
            else -> {
                val rsa = keys.public as RSAPublicKey
                linkedMapOf(1L to 3L, 3L to -257L, -1L to unsigned(rsa.modulus, 256), -2L to unsigned(rsa.publicExponent, 0))
            }
        },
    )

    private fun signatureAlgorithm() = when (algorithm) {
        -7 -> "SHA256withECDSA"
        -8 -> "Ed25519"
        else -> "SHA256withRSA"
    }

    companion object {
        private val random = SecureRandom()

        fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

        /** [value] as big-endian bytes without a sign byte, left-padded to [size] if that is more. */
        private fun unsigned(value: BigInteger, size: Int): ByteArray {
            val bytes = value.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
            return if (bytes.size >= size) bytes else ByteArray(size - bytes.size) + bytes
        }
    }
}

/** A CBOR encoder (RFC 8949) for tests: Long, Int, ByteArray, String, List, Map, Boolean, null. */
object Cbor {
    fun encode(value: Any?): ByteArray = ByteArrayOutputStream().also { write(it, value) }.toByteArray()

    private fun write(out: ByteArrayOutputStream, value: Any?) {
        when (value) {
            null -> out.write(0xf6)
            true -> out.write(0xf5)
            false -> out.write(0xf4)
            is Int -> write(out, value.toLong())
            is Long -> if (value >= 0) head(out, 0, value) else head(out, 1, -1 - value)
            is ByteArray -> {
                head(out, 2, value.size.toLong())
                out.write(value)
            }
            is String -> {
                val bytes = value.toByteArray()
                head(out, 3, bytes.size.toLong())
                out.write(bytes)
            }
            is List<*> -> {
                head(out, 4, value.size.toLong())
                value.forEach { write(out, it) }
            }
            is Map<*, *> -> {
                head(out, 5, value.size.toLong())
                value.forEach { (k, v) ->
                    write(out, k)
                    write(out, v)
                }
            }
            else -> error("cannot encode ${value.javaClass}")
        }
    }

    /** A head: major type and argument, in the shortest form. */
    fun head(out: ByteArrayOutputStream, major: Int, argument: Long) {
        val type = major shl 5
        when {
            argument < 24 -> out.write(type or argument.toInt())
            argument < 0x100 -> {
                out.write(type or 24)
                out.write(argument.toInt())
            }
            argument < 0x10000 -> {
                out.write(type or 25)
                out.write((argument ushr 8).toInt())
                out.write(argument.toInt() and 0xff)
            }
            argument < 0x100000000 -> {
                out.write(type or 26)
                for (shift in 24 downTo 0 step 8) out.write(((argument ushr shift) and 0xff).toInt())
            }
            else -> {
                out.write(type or 27)
                for (shift in 56 downTo 0 step 8) out.write(((argument ushr shift) and 0xff).toInt())
            }
        }
    }
}
