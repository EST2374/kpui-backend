package dev.kpui.backend.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Why an answer of an authenticator is not accepted; the reason goes to no client or log. */
internal class WebAuthnException(reason: String) : Exception(reason)

/**
 * The parts of WebAuthn (W3C Web Authentication, Level 3) that a relying party checks: the
 * client data, the authenticator data, COSE public keys and signatures. Pure functions;
 * [Passkeys] keeps the challenges and the credentials.
 *
 * Attestation is not verified: the server asks for none (`attestation: "none"`), keeps no list
 * of trusted authenticator models, and treats every new credential as self-attested, as most
 * relying parties do (§7.1, steps 21 to 24 leave this to the relying party's policy).
 */
internal object WebAuthn {
    /** COSE algorithms the server accepts, in the order it prefers them: EdDSA, ES256, RS256. */
    const val EDDSA = -8
    const val ES256 = -7
    const val RS256 = -257
    val ALGORITHMS = listOf(EDDSA, ES256, RS256)

    /** The longest credential id the specification allows. */
    const val MAX_CREDENTIAL_ID = 1023

    private const val FLAG_UP = 0x01
    private const val FLAG_UV = 0x04
    private const val FLAG_BE = 0x08
    private const val FLAG_BS = 0x10
    private const val FLAG_AT = 0x40
    private const val FLAG_ED = 0x80

    private val json = Json { ignoreUnknownKeys = true }

    /** `CollectedClientData`, the JSON the client signed along. */
    data class ClientData(val type: String, val challenge: String, val origin: String, val crossOrigin: Boolean)

    /** Authenticator data; [credentialId] and [publicKey] (a COSE key) only when a credential was made. */
    class AuthenticatorData(
        val rpIdHash: ByteArray,
        val flags: Int,
        val signCount: Long,
        val credentialId: ByteArray?,
        val publicKey: ByteArray?,
    ) {
        val userPresent: Boolean get() = (flags and FLAG_UP) != 0
        val userVerified: Boolean get() = (flags and FLAG_UV) != 0
        val backupEligible: Boolean get() = (flags and FLAG_BE) != 0
        val backedUp: Boolean get() = (flags and FLAG_BS) != 0
    }

    /** A credential's public key with its algorithm. */
    class CoseKey(val algorithm: Int, val key: PublicKey)

    /** Base64url without padding, as WebAuthn's JSON forms write binary values. */
    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Base64url, with or without padding; anything else is not valid. */
    fun decode(text: String): ByteArray = try {
        Base64.getUrlDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        throw WebAuthnException("not base64url")
    }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Parses the client data (§5.8.1); its fields are checked by the caller. */
    fun clientData(bytes: ByteArray): ClientData {
        val obj = try {
            json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw WebAuthnException("client data is not a JSON object")
        fun text(name: String) = (obj[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw WebAuthnException("client data without $name")
        return ClientData(
            type = text("type"),
            challenge = text("challenge"),
            origin = text("origin"),
            crossOrigin = (obj["crossOrigin"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }

    /** The `authData` of an attestation object (§6.5.4): a CBOR map with `fmt`, `attStmt` and `authData`. */
    fun attestedData(attestationObject: ByteArray): ByteArray {
        val reader = CborReader(attestationObject)
        val map = try {
            reader.read() as? Map<*, *>
        } catch (e: CborException) {
            throw WebAuthnException("attestation object: ${e.message}")
        } ?: throw WebAuthnException("attestation object is not a map")
        if (reader.position != attestationObject.size) throw WebAuthnException("bytes after the attestation object")
        if (map["fmt"] !is String || map["attStmt"] !is Map<*, *>) throw WebAuthnException("attestation object without fmt or attStmt")
        return map["authData"] as? ByteArray ?: throw WebAuthnException("attestation object without authData")
    }

    /**
     * Parses authenticator data (§6.1): the hash of the relying party's id, flags, the signature
     * counter, and the attested credential data and extensions when their flags say so. Nothing
     * may follow.
     */
    fun authenticatorData(bytes: ByteArray): AuthenticatorData {
        if (bytes.size < 37) throw WebAuthnException("authenticator data too short")
        val flags = bytes[32].toInt() and 0xff
        val signCount = ((bytes[33].toLong() and 0xff) shl 24) or ((bytes[34].toLong() and 0xff) shl 16) or
            ((bytes[35].toLong() and 0xff) shl 8) or (bytes[36].toLong() and 0xff)
        var position = 37
        var credentialId: ByteArray? = null
        var publicKey: ByteArray? = null
        if ((flags and FLAG_AT) != 0) {
            // AAGUID (16 bytes, not kept), then the credential id with its length, then the key.
            if (bytes.size < position + 18) throw WebAuthnException("attested credential data too short")
            position += 16
            val length = ((bytes[position].toInt() and 0xff) shl 8) or (bytes[position + 1].toInt() and 0xff)
            position += 2
            if (length == 0 || length > MAX_CREDENTIAL_ID || bytes.size < position + length) throw WebAuthnException("bad credential id length")
            credentialId = bytes.copyOfRange(position, position + length)
            position += length
            val reader = CborReader(bytes, position)
            try {
                reader.read() as? Map<*, *> ?: throw WebAuthnException("credential public key is not a map")
            } catch (e: CborException) {
                throw WebAuthnException("credential public key: ${e.message}")
            }
            publicKey = bytes.copyOfRange(position, reader.position)
            position = reader.position
        }
        if ((flags and FLAG_ED) != 0) {
            val reader = CborReader(bytes, position)
            try {
                reader.read() as? Map<*, *> ?: throw WebAuthnException("extensions are not a map")
            } catch (e: CborException) {
                throw WebAuthnException("extensions: ${e.message}")
            }
            position = reader.position
        }
        if (position != bytes.size) throw WebAuthnException("bytes after the authenticator data")
        return AuthenticatorData(bytes.copyOfRange(0, 32), flags, signCount, credentialId, publicKey)
    }

    /**
     * Checks what every ceremony needs of authenticator data: made for [rpId], with the user
     * present and verified (a PIN, a fingerprint, the screen lock), and consistent backup flags.
     */
    fun checkAuthenticatorData(data: AuthenticatorData, rpId: String) {
        if (!MessageDigest.isEqual(data.rpIdHash, sha256(rpId.toByteArray(Charsets.UTF_8)))) throw WebAuthnException("made for another relying party")
        if (!data.userPresent) throw WebAuthnException("user not present")
        if (!data.userVerified) throw WebAuthnException("user not verified")
        if (data.backedUp && !data.backupEligible) throw WebAuthnException("backed up but not backup eligible")
    }

    /** The public key of a COSE key (RFC 9052, RFC 9053) for one of [ALGORITHMS]. */
    fun coseKey(bytes: ByteArray): CoseKey {
        val reader = CborReader(bytes)
        val map = try {
            reader.read() as? Map<*, *>
        } catch (e: CborException) {
            throw WebAuthnException("COSE key: ${e.message}")
        } ?: throw WebAuthnException("COSE key is not a map")
        if (reader.position != bytes.size) throw WebAuthnException("bytes after the COSE key")
        val kty = map[1L] as? Long
        val alg = (map[3L] as? Long)?.toInt()
        fun bytesOf(label: Long) = map[label] as? ByteArray ?: throw WebAuthnException("COSE key without $label")
        return try {
            when (alg) {
                ES256 -> {
                    if (kty != 2L || map[-1L] != 1L) throw WebAuthnException("ES256 needs an EC2 key on P-256")
                    val x = bytesOf(-2L)
                    val y = bytesOf(-3L)
                    if (x.size != 32 || y.size != 32) throw WebAuthnException("bad P-256 coordinates")
                    CoseKey(ES256, p256(BigInteger(1, x), BigInteger(1, y)))
                }
                EDDSA -> {
                    if (kty != 1L || map[-1L] != 6L) throw WebAuthnException("EdDSA needs an OKP key on Ed25519")
                    val x = bytesOf(-2L)
                    if (x.size != 32) throw WebAuthnException("bad Ed25519 key")
                    CoseKey(EDDSA, KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_PREFIX + x)))
                }
                RS256 -> {
                    if (kty != 3L) throw WebAuthnException("RS256 needs an RSA key")
                    val n = BigInteger(1, bytesOf(-1L))
                    val e = BigInteger(1, bytesOf(-2L))
                    if (n.bitLength() !in 2048..8192 || e < BigInteger.valueOf(3) || !e.testBit(0)) throw WebAuthnException("weak RSA key")
                    CoseKey(RS256, KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e)))
                }
                else -> throw WebAuthnException("unsupported algorithm $alg")
            }
        } catch (e: GeneralSecurityException) {
            throw WebAuthnException("COSE key: ${e.javaClass.simpleName}")
        }
    }

    /** Whether [signature] (DER for ES256, as WebAuthn sends it) signs [data] with [key]. */
    fun verify(key: CoseKey, data: ByteArray, signature: ByteArray): Boolean {
        val algorithm = when (key.algorithm) {
            ES256 -> "SHA256withECDSA"
            EDDSA -> "Ed25519"
            RS256 -> "SHA256withRSA"
            else -> return false
        }
        return try {
            Signature.getInstance(algorithm).run {
                initVerify(key.key)
                update(data)
                verify(signature)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    /** A P-256 public key, after checking that the point is on the curve. */
    private fun p256(x: BigInteger, y: BigInteger): PublicKey {
        val p = P256.curve.field.let { (it as java.security.spec.ECFieldFp).p }
        if (x >= p || y >= p) throw WebAuthnException("P-256 coordinate out of range")
        val left = y.multiply(y).mod(p)
        val right = x.pow(3).add(P256.curve.a.multiply(x)).add(P256.curve.b).mod(p)
        if (left != right) throw WebAuthnException("point not on P-256")
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), P256))
    }

    private val P256: ECParameterSpec = AlgorithmParameters.getInstance("EC").run {
        init(ECGenParameterSpec("secp256r1"))
        getParameterSpec(ECParameterSpec::class.java)
    }

    /** The DER of an Ed25519 SubjectPublicKeyInfo before its 32 key bytes (RFC 8410). */
    private val ED25519_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
}
