package dev.kpui.backend.sync

import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The check of signatures over keys, against the example the contract gives client authors. */
class Ed25519Test {
    private val signer = "11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo" // RFC 8032, test 1
    private val device = "01937f6e-8a2b-7c4d-9e0f-112233445566"
    private val account = "01937f6e-0000-7000-8000-aabbccddeeff"
    private val encryptionKey = "hSDwCYkwp1R0i33ctD73Wg2_Og0mOBr066SpjqqbTmo"
    private val signingKey = "PUAXw-hDiVqStwqnTRt-vJyYLM8uxJaMwM1V8Sr0Zgw"

    /** Made with another implementation (OpenSSL), so that the two agree on bytes and encoding. */
    private val signature = "SIsptAvV2wkBtVfglJ3EpDLUt4O_uNskxp4qodBDEJaP33JMwe_8gLBi7yHXESulOAWgPHn-ZwZnpgnyAHOSCg"

    @Test
    fun theContractsExampleVerifies() {
        val message = Keys.signedMessage("device", device, account, encryptionKey, signingKey)
        assertEquals(
            "kpui-key-signature-v1\ndevice\n$device\n$account\n$encryptionKey\n$signingKey\n",
            message.toString(Charsets.UTF_8),
        )
        assertTrue(Ed25519.verify(signer, message, signature))
        // Anything else about the subject, and it is another message.
        assertFalse(Ed25519.verify(signer, Keys.signedMessage("recovery", device, account, encryptionKey, signingKey), signature))
        assertFalse(Ed25519.verify(signer, Keys.signedMessage("device", device, device, encryptionKey, signingKey), signature))
        assertFalse(Ed25519.verify(signer, Keys.signedMessage("device", device, account, signingKey, encryptionKey), signature))
        assertFalse(Ed25519.verify(signingKey, message, signature), "another key's")
        assertEquals("kpui-key-signature-v1\nrecovery\n$account\n$account\n$encryptionKey\n\n", Keys.signedMessage("recovery", account, account, encryptionKey, null).toString(Charsets.UTF_8))
    }

    @Test
    fun whatIsNotASignatureIsRefusedWithoutAnError() {
        val message = "m".toByteArray()
        assertFalse(Ed25519.verify(signer, message, "A".repeat(86)))
        assertFalse(Ed25519.verify(signer, message, "short"))
        assertFalse(Ed25519.verify(signer, message, "not base64 !!"))
        assertFalse(Ed25519.verify("short", message, signature))
        // 32 bytes that are no point of the curve, or one of small order.
        assertFalse(Ed25519.verify("_".repeat(42) + "8", message, signature))
        assertFalse(Ed25519.verify("A".repeat(43), message, signature))
    }

    @Test
    fun aFreshKeyPairSignsAndVerifies() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val public = Base64.getUrlEncoder().withoutPadding().encodeToString(pair.public.encoded.copyOfRange(12, 44))
        val message = Keys.signedMessage("device", device, account, encryptionKey, signingKey)
        val made = Signature.getInstance("Ed25519").run {
            initSign(pair.private)
            update(message)
            Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
        }
        assertTrue(Ed25519.verify(public, message, made))
        assertFalse(Ed25519.verify(public, message + 0, made))
    }
}
