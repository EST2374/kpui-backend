package dev.kpui.backend.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Hashes and checks passwords with Argon2id (RFC 9106), stored as PHC strings
 * (`$argon2id$v=19$m=19456,t=2,p=1$<salt>$<hash>`), so that the parameters can be raised later
 * without invalidating old hashes.
 *
 * The defaults are OWASP's minimum for Argon2id (19 MiB, two passes, one lane): about 30 ms on
 * a small server, which bounds what a sign-in costs it. Tests use [forTests].
 */
public class Passwords(
    private val memoryKiB: Int = 19 * 1024,
    private val iterations: Int = 2,
    private val parallelism: Int = 1,
    private val random: SecureRandom = SecureRandom(),
) {
    /**
     * A hash of nothing in particular, checked when a username is unknown, so that a sign-in
     * takes as long for an unknown username as for a wrong password and does not reveal which
     * accounts exist.
     */
    private val decoy: String by lazy { hashBlocking("decoy-" + random.nextLong()) }

    /** The PHC string of [password], with a new random salt. */
    public suspend fun hash(password: String): String = withContext(Dispatchers.Default) { hashBlocking(password) }

    /** Whether [password] matches [stored]; null [stored] checks against a decoy and is false. */
    public suspend fun verify(password: String, stored: String?): Boolean = withContext(Dispatchers.Default) {
        if (stored == null) {
            verifyBlocking(password, decoy)
            false
        } else {
            verifyBlocking(password, stored)
        }
    }

    private fun hashBlocking(password: String): String {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val hash = derive(password, salt, memoryKiB, iterations, parallelism, HASH_BYTES)
        return "\$argon2id\$v=19\$m=$memoryKiB,t=$iterations,p=$parallelism\$${b64(salt)}\$${b64(hash)}"
    }

    private fun verifyBlocking(password: String, stored: String): Boolean {
        val parts = stored.split('$')
        // ["", "argon2id", "v=19", "m=..,t=..,p=..", salt, hash]
        if (parts.size != 6 || parts[1] != "argon2id" || parts[2] != "v=19") return false
        val params = parts[3].split(',').associate { it.substringBefore('=') to it.substringAfter('=').toIntOrNull() }
        val m = params["m"] ?: return false
        val t = params["t"] ?: return false
        val p = params["p"] ?: return false
        val salt = unb64(parts[4]) ?: return false
        val expected = unb64(parts[5]) ?: return false
        val actual = derive(password, salt, m, t, p, expected.size)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun derive(password: String, salt: ByteArray, m: Int, t: Int, p: Int, length: Int): ByteArray {
        val parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(m)
            .withIterations(t)
            .withParallelism(p)
            .withSalt(salt)
            .build()
        val out = ByteArray(length)
        Argon2BytesGenerator().apply { init(parameters) }.generateBytes(password.toByteArray(Charsets.UTF_8), out)
        return out
    }

    private fun b64(bytes: ByteArray) = Base64.getEncoder().withoutPadding().encodeToString(bytes)

    private fun unb64(text: String): ByteArray? = try {
        Base64.getDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    public companion object {
        private const val SALT_BYTES = 16
        private const val HASH_BYTES = 32

        /** Cheap parameters for tests, where hundreds of sign-ins must not take minutes. */
        public fun forTests(): Passwords = Passwords(memoryKiB = 64, iterations = 1, parallelism = 1)
    }
}
