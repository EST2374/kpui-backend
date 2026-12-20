package dev.kpui.backend.auth

import dev.kpui.backend.testing.Cbor
import dev.kpui.backend.testing.SoftAuthenticator
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebAuthnTest {
    private fun read(bytes: ByteArray): Any? = CborReader(bytes).read()

    @Test
    fun cborReadsWhatAuthenticatorsWrite() {
        val value = mapOf(1L to 2L, -1L to "text", "bytes" to byteArrayOf(1, 2, 3), "list" to listOf(0L, -500L, 70_000L, 5_000_000_000L), "flag" to true, "none" to null)
        val decoded = read(Cbor.encode(value)) as Map<*, *>
        assertEquals(2L, decoded[1L])
        assertEquals("text", decoded[-1L])
        assertContentEquals(byteArrayOf(1, 2, 3), decoded["bytes"] as ByteArray)
        assertEquals(listOf(0L, -500L, 70_000L, 5_000_000_000L), decoded["list"])
        assertEquals(true, decoded["flag"])
        assertTrue(decoded.containsKey("none") && decoded["none"] == null)
    }

    @Test
    fun cborRefusesWhatNoAuthenticatorWrites() {
        val cases = listOf(
            byteArrayOf(0x5f) to "indefinite length",
            byteArrayOf(0x5a, 0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()) to "a length beyond the input",
            byteArrayOf(0x9b.toByte(), 0x7f, 0, 0, 0, 0, 0, 0, 0) to "a huge array",
            byteArrayOf(0xa2.toByte(), 0x01, 0x01, 0x01, 0x02) to "a duplicate key",
            byteArrayOf(0x62, 0xc3.toByte(), 0x28) to "text that is not UTF-8",
            ByteArray(40) { 0x81.toByte() } to "nesting too deep",
            byteArrayOf(0x1c) to "a reserved value",
            byteArrayOf() to "nothing",
        )
        for ((bytes, what) in cases) assertFailsWith<CborException>(what) { read(bytes) }
    }

    @Test
    fun coseKeysOfEveryAlgorithmVerifyTheirSignatures() {
        for (algorithm in listOf(-7, -8, -257)) {
            val authenticator = SoftAuthenticator("kpui.test", "https://kpui.test", algorithm)
            val key = WebAuthn.coseKey(authenticator.coseKey())
            assertEquals(algorithm, key.algorithm)
            val answer = authenticator.signIn("Y2hhbGxlbmdl", userHandle = ByteArray(16))
            val response = Regex("\"(authenticatorData|clientDataJSON|signature)\":\"([^\"]+)\"").findAll(answer)
                .associate { it.groupValues[1] to WebAuthn.decode(it.groupValues[2]) }
            val signed = response.getValue("authenticatorData") + WebAuthn.sha256(response.getValue("clientDataJSON"))
            assertTrue(WebAuthn.verify(key, signed, response.getValue("signature")), "algorithm $algorithm")
            assertFalse(WebAuthn.verify(key, signed + 0.toByte(), response.getValue("signature")))
            assertFalse(WebAuthn.verify(key, signed, byteArrayOf(0x30, 0x00)), "a malformed signature is false, not an error")
        }
    }

    @Test
    fun coseKeysMustBeSound() {
        fun key(vararg entries: Pair<Long, Any>) = Cbor.encode(linkedMapOf(*entries))
        val bad = listOf(
            key(1L to 2L, 3L to -7L, -1L to 1L, -2L to ByteArray(32) { 1 }, -3L to ByteArray(32) { 2 }) to "a point off the curve",
            key(1L to 2L, 3L to -7L, -1L to 2L, -2L to ByteArray(48), -3L to ByteArray(48)) to "another curve",
            key(1L to 3L, 3L to -257L, -1L to ByteArray(128) { -1 }, -2L to byteArrayOf(1, 0, 1)) to "a 1024-bit RSA key",
            key(1L to 1L, 3L to -8L, -1L to 6L, -2L to ByteArray(31)) to "a short Ed25519 key",
            key(1L to 2L, 3L to -36L) to "ES512, which is not offered",
            key(1L to 1L, 3L to -7L, -1L to 6L, -2L to ByteArray(32)) to "a key type that does not fit the algorithm",
        )
        for ((bytes, what) in bad) assertFailsWith<WebAuthnException>(what) { WebAuthn.coseKey(bytes) }
    }

    @Test
    fun authenticatorDataIsReadExactly() {
        val authenticator = SoftAuthenticator("kpui.test", "https://kpui.test")
        val registration = authenticator.register("Y2hhbGxlbmdl", "AAAAAAAAAAAAAAAAAAAAAA")
        val attestation = WebAuthn.decode(Regex("\"attestationObject\":\"([^\"]+)\"").find(registration)!!.groupValues[1])
        val authData = WebAuthn.attestedData(attestation)
        val data = WebAuthn.authenticatorData(authData)
        assertContentEquals(authenticator.credentialId, data.credentialId)
        assertContentEquals(authenticator.coseKey(), data.publicKey)
        assertContentEquals(MessageDigest.getInstance("SHA-256").digest("kpui.test".toByteArray()), data.rpIdHash)
        assertTrue(data.userPresent && data.userVerified && data.backupEligible && data.backedUp)
        WebAuthn.checkAuthenticatorData(data, "kpui.test")
        assertFailsWith<WebAuthnException> { WebAuthn.checkAuthenticatorData(data, "other.test") }

        assertFailsWith<WebAuthnException>("trailing bytes") { WebAuthn.authenticatorData(authData + 0.toByte()) }
        assertFailsWith<WebAuthnException>("cut short") { WebAuthn.authenticatorData(authData.copyOf(authData.size - 1)) }
        assertFailsWith<WebAuthnException>("too short") { WebAuthn.authenticatorData(ByteArray(36)) }
        val plain = authData.copyOf(37).also { it[32] = 0x05 }
        assertNull(WebAuthn.authenticatorData(plain).credentialId)

        // Backed up without being eligible is a contradiction.
        val contradictory = authData.copyOf(37).also { it[32] = (0x01 or 0x04 or 0x10).toByte() }
        assertFailsWith<WebAuthnException> { WebAuthn.checkAuthenticatorData(WebAuthn.authenticatorData(contradictory), "kpui.test") }
    }

    @Test
    fun theAttestationObjectNeedsItsParts() {
        val authData = ByteArray(37)
        WebAuthn.attestedData(Cbor.encode(linkedMapOf("fmt" to "none", "attStmt" to emptyMap<String, Any>(), "authData" to authData)))
        assertFailsWith<WebAuthnException> { WebAuthn.attestedData(Cbor.encode(linkedMapOf("fmt" to "none", "authData" to authData))) }
        assertFailsWith<WebAuthnException> { WebAuthn.attestedData(Cbor.encode(listOf(1L))) }
        val out = ByteArrayOutputStream().apply { write(Cbor.encode(linkedMapOf("fmt" to "none", "attStmt" to emptyMap<String, Any>(), "authData" to authData))) }
        out.write(0)
        assertFailsWith<WebAuthnException>("trailing bytes") { WebAuthn.attestedData(out.toByteArray()) }
    }

    @Test
    fun clientDataNeedsItsFields() {
        val data = WebAuthn.clientData("""{"type":"webauthn.get","challenge":"abc","origin":"https://kpui.test","crossOrigin":true}""".toByteArray())
        assertEquals("abc", data.challenge)
        assertTrue(data.crossOrigin)
        assertFalse(WebAuthn.clientData("""{"type":"t","challenge":"c","origin":"o"}""".toByteArray()).crossOrigin)
        assertFailsWith<WebAuthnException> { WebAuthn.clientData("""{"type":"t","challenge":1,"origin":"o"}""".toByteArray()) }
        assertFailsWith<WebAuthnException> { WebAuthn.clientData("not json".toByteArray()) }
        assertFailsWith<WebAuthnException> { WebAuthn.clientData("[]".toByteArray()) }
    }

    @Test
    fun theRelyingPartyIsADomainWithOrigins() {
        val config = PasskeysConfig("kpui.example.org", androidApps = listOf(AndroidApp.parse("dev.kpui.app:" + List(32) { "0a" }.joinToString(":"))))
        assertEquals(setOf("https://kpui.example.org", "android:apk-key-hash:" + WebAuthn.encode(ByteArray(32) { 10 })), config.allowedOrigins)
        PasskeysConfig("localhost", origins = setOf("http://localhost:8080"))
        for (bad in listOf("https://kpui.example.org", "kpui.example.org:443", "KPUI.example.org", "", "a..b")) {
            assertFailsWith<IllegalArgumentException>(bad) { PasskeysConfig(bad) }
        }
        assertFailsWith<IllegalArgumentException> { PasskeysConfig("kpui.example.org", origins = setOf("http://kpui.example.org")) }
        assertFailsWith<IllegalArgumentException> { AndroidApp.parse("dev.kpui.app") }
        assertFailsWith<IllegalArgumentException> { AndroidApp.parse("dev.kpui.app:AB:CD") }
    }

    @Test
    fun challengesAreGoodOnceForTheirPurposeAndTime() {
        val clock = dev.kpui.backend.testing.TestClock()
        val challenges = Challenges(clock, capacity = 2)
        val a = challenges.issue("sign-in", null)!!
        val b = challenges.issue("register", null)!!
        assertNull(challenges.issue("sign-in", null), "full")
        assertNull(challenges.take(b, "sign-in"), "another purpose, and used up by trying")
        assertNull(challenges.take(b, "register"))
        assertTrue(challenges.take(a, "sign-in") != null)
        assertNull(challenges.take(a, "sign-in"), "good once")
        val c = challenges.issue("sign-in", null)!!
        clock.advance(Passkeys.CEREMONY)
        assertNull(challenges.take(c, "sign-in"), "expired")
        challenges.issue("sign-in", null)
        challenges.issue("sign-in", null)
        clock.advance(Passkeys.CEREMONY)
        assertTrue(challenges.issue("sign-in", null) != null, "expired ones make room")
    }
}
