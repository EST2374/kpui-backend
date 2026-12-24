package dev.kpui.backend.server

import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Dialect
import dev.kpui.backend.db.ServerState
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AdminTest {
    private suspend fun ServerTest.admin(vararg args: String, input: String = ""): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = AdminCommand.run(services, args.toList(), input.reader().buffered(), PrintStream(out), PrintStream(err))
        return code to (out.toString() + err.toString())
    }

    @Test
    fun createUserReadsThePasswordFromStandardInput() = serverTest {
        val (code, output) = admin("create-user", "carol", "Carol", "--admin", input = "carol-password\n")
        assertEquals(0, code, output)
        assertEquals(Roles.ADMIN, assertNotNull(services.auth.findAccount("carol")).role)
        assertEquals(1, admin("create-user", "carol", "Carol", input = "carol-password\n").first, "the username is taken")
        assertEquals(1, admin("create-user", "Carol", "Carol", input = "carol-password\n").first, "taken in small letters too")
        assertEquals(1, admin("create-user", "dave", "Dave", input = "short\n").first, "the password is too short")
    }

    @Test
    fun aForgottenPasswordIsReplaced() = serverTest {
        admin("create-user", "carol", "Carol", input = "carol-password\n")
        val (code, output) = admin("reset-password", "Carol", input = "another-password\n")
        assertEquals(0, code, output)
        val device = DeviceInfo("Laptop", "linux")
        assertFailsWith<ProblemException> { services.auth.login("carol", "carol-password", device) }
        services.auth.login("carol", "another-password", device)
        assertEquals(1, admin("reset-password", "carol", input = "short\n").first)
        assertEquals(1, admin("reset-password", "dave", input = "another-password\n").first, "no such account")
        assertEquals(2, admin("reset-password", "carol").first, "no password")
        assertEquals(2, admin("reset-password", "carol", "--admin", input = "another-password\n").first)
    }

    @Test
    fun inviteAndMistakes() = serverTest {
        val (code, token) = admin("invite")
        assertEquals(0, code)
        assertEquals(43, token.trim().length, "256 bits as base64url")
        assertEquals(2, admin("invite", "--owner").first)
        assertEquals(2, admin("frobnicate").first)
    }

    @Test
    fun aBackupCopiesTheDatabaseAndARestoreRenewsTheEpoch() = serverTest {
        val epoch = ServerState.epoch(db)
        val target = Files.createTempDirectory("backup").resolve("kpui.db").toFile()
        val (code, output) = admin("backup", target.path)
        if (db.dialect == Dialect.SQLITE) {
            assertEquals(0, code, output)
            assertTrue(target.length() > 0)
            assertEquals(1, admin("backup", target.path).first, "never over an existing file")
        } else {
            assertEquals(1, code, "PostgreSQL is backed up with pg_dump")
        }
        assertEquals(0, admin("renew-epoch").first)
        assertTrue(ServerState.epoch(db) != epoch)
    }

    @Test
    fun theDevelopmentSeedRunsOnce() = serverTest {
        val file = Files.createTempFile("seed", ".conf").toFile().apply {
            writeText("""accounts = [ { username = alice, display-name = Alice, password = "alice-password", role = admin } ]""")
        }
        assertEquals(listOf("alice"), DevSeed.apply(services.auth, file))
        assertEquals(emptyList(), DevSeed.apply(services.auth, file))
        assertTrue(DevSeed.apply(services.auth, java.io.File("does-not-exist.conf")).isEmpty())
    }
}
