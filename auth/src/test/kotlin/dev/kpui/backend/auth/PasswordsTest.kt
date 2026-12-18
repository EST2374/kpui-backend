package dev.kpui.backend.auth

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PasswordsTest {
    private val passwords = Passwords.forTests()

    @Test
    fun aHashChecksItsPasswordOnly() = runBlocking {
        val hash = passwords.hash("correct horse battery staple")
        assertTrue(hash.startsWith("\$argon2id\$v=19\$m=64,t=1,p=1\$"))
        assertTrue(passwords.verify("correct horse battery staple", hash))
        assertFalse(passwords.verify("correct horse battery stapler", hash))
    }

    @Test
    fun theSamePasswordHashesDifferently() = runBlocking {
        assertNotEquals(passwords.hash("same"), passwords.hash("same"), "a random salt per hash")
    }

    @Test
    fun hashesKeepTheirOwnParameters() = runBlocking {
        // Raising the cost later must not lock out accounts hashed with the old one.
        val old = Passwords(memoryKiB = 128, iterations = 2, parallelism = 1).hash("password")
        assertTrue(passwords.verify("password", old))
    }

    @Test
    fun noHashOrABrokenOneMatchesNothing() = runBlocking {
        assertFalse(passwords.verify("anything", null))
        assertFalse(passwords.verify("anything", "plain text"))
        assertFalse(passwords.verify("anything", "\$argon2id\$v=19\$m=64,t=1,p=1\$!!\$!!"))
    }
}
