package dev.kpui.backend.push

import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Base64url without padding, as Web Push writes keys and tokens. */
internal object Base64Url {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

    /** The bytes of [text], or null if it is not base64url. */
    fun decode(text: String): ByteArray? = try {
        decoder.decode(text)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** The curve P-256 with the JDK's own classes: keys as Web Push carries them. */
internal object P256 {
    private val parameters: ECParameterSpec = AlgorithmParameters.getInstance("EC")
        .apply { init(ECGenParameterSpec("secp256r1")) }
        .getParameterSpec(ECParameterSpec::class.java)

    /** A new key pair. */
    fun generate(random: SecureRandom): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()

    /**
     * The public key of an uncompressed point (65 bytes: `04`, X, Y), or null if [point] is not
     * one on the curve. Checked here because a point off the curve would leak bits of our
     * private key through the shared secret (an invalid-curve attack).
     */
    fun publicKey(point: ByteArray): ECPublicKey? {
        if (point.size != 65 || point[0] != 4.toByte()) return null
        val x = BigInteger(1, point.copyOfRange(1, 33))
        val y = BigInteger(1, point.copyOfRange(33, 65))
        val curve = parameters.curve
        val p = (curve.field as ECFieldFp).p
        if (x >= p || y >= p) return null
        val right = (x.pow(3) + curve.a * x + curve.b).mod(p)
        if (y.pow(2).mod(p) != right) return null
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), parameters)) as ECPublicKey
    }

    /** The private key with the scalar [scalar] (32 bytes). */
    fun privateKey(scalar: ByteArray): ECPrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, scalar), parameters)) as ECPrivateKey

    /** [key] as an uncompressed point. */
    fun point(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    /** The scalar of [key], 32 bytes. */
    fun scalar(key: ECPrivateKey): ByteArray = fixed(key.s)

    private fun fixed(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return when {
            bytes.size == 32 -> bytes
            bytes.size > 32 -> bytes.copyOfRange(bytes.size - 32, bytes.size)
            else -> ByteArray(32 - bytes.size) + bytes
        }
    }
}

/**
 * Message encryption for Web Push (RFC 8291, with the `aes128gcm` content coding of RFC 8188):
 * only the device that gave its public key and authentication secret can read a message, not
 * the push server that carries it.
 */
internal object WebPush {
    /** The record size announced in the header; a message is one record. */
    private const val RECORD_SIZE = 4096

    /** The largest plaintext: a record less the delimiter and the tag of AES-GCM. */
    const val MAX_PLAINTEXT: Int = RECORD_SIZE - 17

    private val ZERO = byteArrayOf(0)
    private val FIRST_BLOCK = byteArrayOf(1)
    private val LAST_RECORD = byteArrayOf(2)

    /**
     * [plaintext] encrypted for the device with public key [devicePublic] and secret [auth], as
     * the body of a request with `Content-Encoding: aes128gcm`. [serverKeys] and [salt] are new
     * for every message; tests pass the ones of the RFC's example.
     */
    fun encrypt(
        plaintext: ByteArray,
        devicePublic: ECPublicKey,
        auth: ByteArray,
        random: SecureRandom,
        serverKeys: KeyPair = P256.generate(random),
        salt: ByteArray = ByteArray(16).also(random::nextBytes),
    ): ByteArray {
        require(plaintext.size <= MAX_PLAINTEXT) { "A push message has at most $MAX_PLAINTEXT bytes" }
        val serverPublic = P256.point(serverKeys.public as ECPublicKey)
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(serverKeys.private)
            doPhase(devicePublic, true)
            generateSecret()
        }
        // RFC 8291, section 3.4: the shared secret is combined with the authentication secret and
        // both public keys, then HKDF gives the key and nonce of the one record.
        val keyInfo = "WebPush: info".toByteArray() + ZERO + P256.point(devicePublic) + serverPublic
        val ikm = hkdf(salt = auth, ikm = secret, info = keyInfo, length = 32)
        val key = hkdf(salt, ikm, "Content-Encoding: aes128gcm".toByteArray() + ZERO, 16)
        val nonce = hkdf(salt, ikm, "Content-Encoding: nonce".toByteArray() + ZERO, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        }
        // 0x02 ends the last (here: only) record; no padding, since every message is as short.
        val ciphertext = cipher.doFinal(plaintext + LAST_RECORD)
        return ByteBuffer.allocate(16 + 4 + 1 + serverPublic.size + ciphertext.size)
            .put(salt).putInt(RECORD_SIZE).put(serverPublic.size.toByte()).put(serverPublic).put(ciphertext)
            .array()
    }

    /** HKDF with SHA-256 (RFC 5869) for outputs of up to 32 bytes, which is one block. */
    internal fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length <= 32)
        val prk = hmac(salt, ikm)
        return hmac(prk, info + FIRST_BLOCK).copyOf(length)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
}

/**
 * The server's identity towards push servers (VAPID, RFC 8292): a P-256 key pair whose public
 * half the device hands to its distributor when it registers, so that only this server may
 * send to the endpoint, and a signed token on every message that proves it holds the private
 * half. Push servers that do not ask for it ignore the header.
 */
internal class Vapid(private val keys: KeyPair, private val contact: String?) {
    /** The public key as devices pass it on: an uncompressed point in base64url. */
    val publicKey: String = Base64Url.encode(P256.point(keys.public as ECPublicKey))

    private class Token(val header: String, val renewAt: Instant)

    private val tokens = java.util.concurrent.ConcurrentHashMap<String, Token>()

    /**
     * The `Authorization` header for a message to [endpoint] at [now]. A token names the push
     * server it is for (the endpoint's origin) and is valid 12 hours; it is signed once and
     * used for half of that.
     */
    fun authorization(endpoint: URI, now: Instant): String {
        val audience = endpoint.scheme + "://" + endpoint.rawAuthority
        tokens[audience]?.takeIf { now < it.renewAt }?.let { return it.header }
        val header = """{"typ":"JWT","alg":"ES256"}"""
        val subject = contact?.let { ""","sub":"${it.replace("\\", "\\\\").replace("\"", "\\\"")}"""" } ?: ""
        val claims = """{"aud":"$audience","exp":${now.epochSecond + VALID_SECONDS}$subject}"""
        val signed = Base64Url.encode(header.toByteArray()) + "." + Base64Url.encode(claims.toByteArray())
        // The JWS form of ECDSA is the two numbers side by side, not the DER the JDK emits by default.
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(keys.private)
            update(signed.toByteArray())
            sign()
        }
        val value = "vapid t=$signed.${Base64Url.encode(signature)}, k=$publicKey"
        if (tokens.size > 1000) tokens.clear()
        tokens[audience] = Token(value, now.plusSeconds(VALID_SECONDS / 2))
        return value
    }

    /** The key pair as one string for the database: the scalar and the point, in base64url. */
    fun stored(): String = Base64Url.encode(P256.scalar(keys.private as ECPrivateKey)) + "." + publicKey

    companion object {
        private const val VALID_SECONDS = 12L * 3600

        /** A new identity. */
        fun generate(random: SecureRandom, contact: String?): Vapid = Vapid(P256.generate(random), contact)

        /** The identity [stored] wrote. */
        fun of(stored: String, contact: String?): Vapid {
            val (scalar, point) = stored.split('.').also { require(it.size == 2) { "Not a stored VAPID key" } }
            val public = P256.publicKey(Base64Url.decode(point) ?: error("Not a stored VAPID key")) ?: error("Not a stored VAPID key")
            return Vapid(KeyPair(public, P256.privateKey(Base64Url.decode(scalar) ?: error("Not a stored VAPID key"))), contact)
        }
    }
}
