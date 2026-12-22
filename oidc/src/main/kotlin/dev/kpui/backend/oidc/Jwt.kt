package dev.kpui.backend.oidc

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * Signed JSON Web Tokens (RFC 7515, 7519) and keys (RFC 7517) for the ID tokens of [Oidc], with
 * the JDK alone. RS256 only: it is the one algorithm every OpenID Connect relying party must
 * accept.
 */
internal object Jwt {
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun base64Url(bytes: ByteArray): String = encoder.encodeToString(bytes)

    /** [claims] as a compact JWS signed with [key], whose id in the key set is [kid]. */
    fun sign(claims: JsonObject, kid: String, key: PrivateKey): String {
        val header = buildJsonObject {
            put("alg", "RS256")
            put("typ", "JWT")
            put("kid", kid)
        }
        val signed = base64Url(header.toString().toByteArray()) + "." + base64Url(claims.toString().toByteArray())
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update(signed.toByteArray(Charsets.US_ASCII))
            sign()
        }
        return signed + "." + base64Url(signature)
    }

    /** [key] as a JSON Web Key for verifying signatures. */
    fun jwk(key: RSAPublicKey, kid: String): JsonObject = buildJsonObject {
        put("kty", "RSA")
        put("use", "sig")
        put("alg", "RS256")
        put("kid", kid)
        put("n", unsigned(key.modulus))
        put("e", unsigned(key.publicExponent))
    }

    /** The thumbprint of [key] (RFC 7638): the same for the same key, whoever computes it. */
    fun thumbprint(key: RSAPublicKey): String {
        val canonical = """{"e":"${unsigned(key.publicExponent)}","kty":"RSA","n":"${unsigned(key.modulus)}"}"""
        return base64Url(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.US_ASCII)))
    }

    /** A number as JWKs write it: big-endian without a sign byte, base64url. */
    private fun unsigned(number: BigInteger): String {
        val bytes = number.toByteArray()
        return base64Url(if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes)
    }
}
