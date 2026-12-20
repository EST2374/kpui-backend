package dev.kpui.backend.push

import java.net.URI
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebPushTest {
    private val random = SecureRandom()

    private fun decode(text: String) = assertNotNull(Base64Url.decode(text))

    /** The receiving side of RFC 8291, as a device does it: the check on what the server sends. */
    private fun decrypt(body: ByteArray, devicePrivate: ECPrivateKey, devicePublic: ECPublicKey, auth: ByteArray): ByteArray {
        val buffer = ByteBuffer.wrap(body)
        val salt = ByteArray(16).also(buffer::get)
        assertEquals(4096, buffer.int)
        val serverPoint = ByteArray(buffer.get().toInt()).also(buffer::get)
        val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
        val serverPublic = assertNotNull(P256.publicKey(serverPoint))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(devicePrivate)
            doPhase(serverPublic, true)
            generateSecret()
        }
        val ikm = WebPush.hkdf(auth, secret, "WebPush: info".toByteArray() + byteArrayOf(0) + P256.point(devicePublic) + serverPoint, 32)
        val key = WebPush.hkdf(salt, ikm, "Content-Encoding: aes128gcm".toByteArray() + byteArrayOf(0), 16)
        val nonce = WebPush.hkdf(salt, ikm, "Content-Encoding: nonce".toByteArray() + byteArrayOf(0), 12)
        val record = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            doFinal(ciphertext)
        }
        assertEquals(2, record.last().toInt(), "the delimiter of the last record")
        return record.copyOf(record.size - 1)
    }

    @Test
    fun encryptionGivesTheExampleOfRfc8291() {
        // Section 5 and appendix A of RFC 8291.
        val serverKeys = KeyPair(
            P256.publicKey(decode("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")),
            P256.privateKey(decode("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")),
        )
        val devicePublic = assertNotNull(P256.publicKey(decode("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")))
        val body = WebPush.encrypt(
            plaintext = "When I grow up, I want to be a watermelon".toByteArray(),
            devicePublic = devicePublic,
            auth = decode("BTBZMqHH6r4Tts7J_aSIgg"),
            random = random,
            serverKeys = serverKeys,
            salt = decode("DGv6ra1nlYgDCS1FRnbzlw"),
        )
        assertEquals(
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml" +
                "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT" +
                "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
            Base64Url.encode(body),
        )
        val devicePrivate = P256.privateKey(decode("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"))
        assertEquals("When I grow up, I want to be a watermelon", decrypt(body, devicePrivate, devicePublic, decode("BTBZMqHH6r4Tts7J_aSIgg")).decodeToString())
    }

    @Test
    fun aDeviceReadsWhatWasEncryptedForItAndNobodyElse() {
        val device = P256.generate(random)
        val auth = ByteArray(16).also(random::nextBytes)
        val first = WebPush.encrypt("""{"type":"changed"}""".toByteArray(), device.public as ECPublicKey, auth, random)
        val second = WebPush.encrypt("""{"type":"changed"}""".toByteArray(), device.public as ECPublicKey, auth, random)
        assertEquals("""{"type":"changed"}""", decrypt(first, device.private as ECPrivateKey, device.public as ECPublicKey, auth).decodeToString())
        assertNotEquals(Base64Url.encode(first), Base64Url.encode(second), "a new key and salt for every message")

        val other = P256.generate(random)
        assertFailsWith<javax.crypto.AEADBadTagException> { decrypt(first, other.private as ECPrivateKey, other.public as ECPublicKey, auth) }
        assertFailsWith<javax.crypto.AEADBadTagException> {
            decrypt(first, device.private as ECPrivateKey, device.public as ECPublicKey, ByteArray(16))
        }
        assertFailsWith<IllegalArgumentException> { WebPush.encrypt(ByteArray(WebPush.MAX_PLAINTEXT + 1), device.public as ECPublicKey, auth, random) }
    }

    @Test
    fun onlyPointsOnTheCurveAreKeys() {
        val point = P256.point(P256.generate(random).public as ECPublicKey)
        assertEquals(65, point.size)
        assertContentEquals(point, P256.point(assertNotNull(P256.publicKey(point))))
        assertNull(P256.publicKey(point.copyOf(64)), "too short")
        assertNull(P256.publicKey(byteArrayOf(2) + point.copyOfRange(1, 65)), "not the uncompressed form")
        val off = point.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertNull(P256.publicKey(off), "a point off the curve")
        assertNull(P256.publicKey(byteArrayOf(4) + ByteArray(64) { 0xFF.toByte() }), "coordinates beyond the field")
    }

    @Test
    fun theVapidTokenIsSignedForThePushServerAndKept() {
        val vapid = Vapid.generate(random, "mailto:admin@example.org")
        val now = Instant.parse("2026-01-15T10:00:00Z")
        val header = vapid.authorization(URI("https://push.example.net:8443/up/abc?x=1"), now)
        val (token, key) = assertNotNull(Regex("^vapid t=([^,]+), k=(.+)$").matchEntire(header)).destructured
        assertEquals(vapid.publicKey, key)
        val (head, claims, signature) = token.split('.')
        assertEquals("""{"typ":"JWT","alg":"ES256"}""", decode(head).decodeToString())
        assertEquals(
            """{"aud":"https://push.example.net:8443","exp":${now.epochSecond + 12 * 3600},"sub":"mailto:admin@example.org"}""",
            decode(claims).decodeToString(),
        )
        val public = assertNotNull(P256.publicKey(decode(key)))
        val valid = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(public.encoded)))
            update("$head.$claims".toByteArray())
            verify(decode(signature))
        }
        assertTrue(valid)

        // The same token for the same push server for a while, a new one later and for another.
        assertEquals(header, vapid.authorization(URI("https://push.example.net:8443/up/other"), now.plusSeconds(3600)))
        assertNotEquals(header, vapid.authorization(URI("https://push.example.net:8443/up/abc"), now.plusSeconds(7 * 3600)))
        assertNotEquals(header, vapid.authorization(URI("https://other.example.net/up/abc"), now))

        // What the database keeps gives the same identity back; no contact, no `sub`.
        val restored = Vapid.of(vapid.stored(), null)
        assertEquals(vapid.publicKey, restored.publicKey)
        val anonymous = restored.authorization(URI("https://push.example.net/up"), now).substringAfter("t=").substringBefore(",").split('.')[1]
        assertEquals("""{"aud":"https://push.example.net","exp":${now.epochSecond + 12 * 3600}}""", decode(anonymous).decodeToString())
    }
}
