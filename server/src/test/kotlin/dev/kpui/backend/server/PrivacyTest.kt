package dev.kpui.backend.server

import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.auth.Totp
import dev.kpui.backend.auth.TotpSetup
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.testing.SoftAuthenticator
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivacyTest {
    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Phone"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.note(session: SessionView, title: String): MutationResult = client.post("/api/v1/sync/push") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody(
            """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"${session.account.personalSpaceId}",
               "collection":"notes","id":"${UUID.randomUUID()}","op":"put","payload":{"title":"$title","body":"secret body"}}]}""",
        )
    }.body<PushResponse>().results.single()

    private suspend fun ServerTest.erase(session: SessionView, password: String): HttpResponse = client.delete("/api/v1/account") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"password":"$password"}""")
    }

    private fun unzip(bytes: ByteArray): Map<String, String> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes().decodeToString())
            }
        }
    }

    @Test
    fun theExportHasEverythingOfTheAccount() = serverTest(passkeys = TEST_PASSKEYS) {
        val session = signIn()
        signIn(device = "Laptop")
        note(session, "Groceries")
        val authenticator = testAuthenticator()
        addPasskey(session, authenticator, "Security key")
        val response = client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers[HttpHeaders.ContentDisposition]!!.contains("kpui-export-2026-01-15.zip"))
        val files = unzip(response.bodyAsBytes())
        assertEquals(
            setOf("README.txt", "account.json", "spaces.json", "entities/${session.account.personalSpaceId}.json", "mutation-results.json"),
            files.keys,
        )
        val account = files.getValue("account.json")
        assertTrue("\"username\": \"alice\"" in account, account)
        assertTrue("Laptop" in account && "Phone" in account)
        assertTrue("Security key" in account, "the passkeys")
        assertFalse(SoftAuthenticator.encode(authenticator.coseKey()) in account, "without their keys")
        assertFalse("password" in account.lowercase().replace("password_hash", "?"), "no password hash")
        assertFalse(session.accessToken in files.values.joinToString(), "no tokens")
        assertTrue("Groceries" in files.getValue("entities/${session.account.personalSpaceId}.json"))
    }

    @Test
    fun exportsAreLimitedPerDevice() = serverTest {
        val session = signIn()
        repeat(3) { assertEquals(HttpStatusCode.OK, client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }.status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }.status)
        clock.advance(Duration.ofMinutes(1))
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }.status)
    }

    @Test
    fun erasureRemovesTheAccountAndItsDataAtOnce() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = signIn("alice")
        val alicePhone = signIn("alice", "Laptop")
        val bob = signIn("bob")
        note(alice, "Alice's")
        note(bob, "Bob's")
        // A script's token and an open device link of Alice's go with her too.
        client.post("/api/v1/tokens") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Backup","scopes":["sync:read"],"expires_in_days":30,"password":"alice-password"}""")
        }
        client.post("/api/v1/devices/link") { bearerAuth(alice.accessToken) }
        addPasskey(alice, testAuthenticator())
        val totp = client.post("/api/v1/account/totp") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"alice-password"}""")
        }.body<TotpSetup>()
        client.post("/api/v1/account/totp/confirm") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${Totp.code(totp.secret, Totp.step(clock.instant().epochSecond))}"}""")
        }

        val wrong = erase(alice, "not-the-password")
        assertEquals(HttpStatusCode.Forbidden, wrong.status)
        assertEquals(AuthCodes.PASSWORD_MISMATCH, KpuiJson.decodeFromString(Problem.serializer(), wrong.bodyAsText()).code)

        assertEquals(HttpStatusCode.NoContent, erase(alice, "alice-password").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/account") { bearerAuth(alicePhone.accessToken) }.status, "every device is out")
        val left = db.read { connection ->
            listOf("accounts", "sessions", "spaces", "space_members", "entities", "mutation_results", "device_links", "totp", "recovery_codes", "passkeys").associateWith { table ->
                connection.queryOne("SELECT COUNT(*) FROM $table") { it.getInt(1) }
            }
        }
        // Only Bob is left: his account, session, space, membership, note and its result.
        assertEquals(mapOf("accounts" to 1, "sessions" to 1, "spaces" to 1, "space_members" to 1, "entities" to 1, "mutation_results" to 1, "device_links" to 0, "totp" to 0, "recovery_codes" to 0, "passkeys" to 0), left)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/account") { bearerAuth(bob.accessToken) }.status)
    }

    @Test
    fun guessingThePasswordOnErasureIsLimited() = serverTest {
        val session = signIn()
        repeat(6) { assertEquals(HttpStatusCode.Forbidden, erase(session, "guess-$it").status) }
        val blocked = erase(session, "alice-password")
        assertEquals(HttpStatusCode.TooManyRequests, blocked.status)
        assertEquals(ProblemCodes.RATE_LIMITED, KpuiJson.decodeFromString(Problem.serializer(), blocked.bodyAsText()).code)
    }
}
