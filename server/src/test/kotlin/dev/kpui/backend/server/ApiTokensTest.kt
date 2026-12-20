package dev.kpui.backend.server

import dev.kpui.backend.auth.ApiTokenList
import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.DevicePage
import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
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

class ApiTokensTest {
    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Laptop"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"linux"}}""")
        }.body()
    }

    private suspend fun ServerTest.create(
        token: String,
        scopes: String = """["sync:read"]""",
        days: Int = 30,
        password: String = "alice-password",
        name: String = "Backup",
    ): HttpResponse = client.post("/api/v1/tokens") {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody("""{"name":"$name","scopes":$scopes,"expires_in_days":$days,"password":"$password"}""")
    }

    private suspend fun ServerTest.newToken(session: SessionView, scopes: String = """["sync:read"]""", days: Int = 30): NewApiToken {
        val response = create(session.accessToken, scopes, days)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun ServerTest.note(token: String, space: String): HttpResponse = client.post("/api/v1/sync/push") {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(
            """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"notes",
               "id":"${UUID.randomUUID()}","op":"put","payload":{"title":"From a script","body":""}}]}""",
        )
    }

    @Test
    fun aTokenIsMadeWithThePasswordAndShownOnce() = serverTest {
        val laptop = signIn()
        val wrong = create(laptop.accessToken, password = "not-the-password")
        assertEquals(HttpStatusCode.Forbidden, wrong.status)
        assertEquals(AuthCodes.PASSWORD_MISMATCH, wrong.problem().code)

        val made = newToken(laptop, """["sync:write","sync:read"]""", days = 90)
        assertTrue(made.token.startsWith("kpui_pat_"))
        assertEquals(listOf("sync:read", "sync:write"), made.apiToken.scopes)
        assertEquals("2026-04-15T10:00:00Z", made.apiToken.expiresAt)
        val listed = client.get("/api/v1/tokens") { bearerAuth(laptop.accessToken) }
        assertEquals(listOf(made.apiToken), listed.body<ApiTokenList>().items)
        assertFalse(made.token in listed.bodyAsText(), "the token itself is shown once")
        // Not a device: the account's devices are the laptop alone.
        assertEquals(listOf("Laptop"), client.get("/api/v1/devices") { bearerAuth(laptop.accessToken) }.body<DevicePage>().items.map { it.name })
    }

    @Test
    fun scopesAndExpiryAreChecked() = serverTest {
        val laptop = signIn()
        for ((scopes, days) in listOf("[]" to 30, """["admin"]""" to 30, """["sync:read"]""" to 0, """["sync:read"]""" to 366)) {
            val response = create(laptop.accessToken, scopes, days)
            assertEquals(HttpStatusCode.BadRequest, response.status, "$scopes for $days days")
            assertEquals(ProblemCodes.REQUEST_INVALID, response.problem().code)
        }
    }

    @Test
    fun aReadingTokenReadsButChangesNothingAndManagesNothing() = serverTest {
        val laptop = signIn()
        val reader = newToken(laptop).token
        val space = laptop.account.personalSpaceId

        assertEquals(HttpStatusCode.OK, client.get("/api/v1/account") { bearerAuth(reader) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/sync/changes") { bearerAuth(reader) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/spaces/$space") { bearerAuth(reader) }.status)

        val denied = listOf(
            note(reader, space),
            client.get("/api/v1/devices") { bearerAuth(reader) },
            client.get("/api/v1/tokens") { bearerAuth(reader) },
            create(reader),
            client.post("/api/v1/devices/link") { bearerAuth(reader) },
            client.post("/api/v1/account/export") { bearerAuth(reader) },
            client.get("/api/v1/push/config") { bearerAuth(reader) },
            client.post("/api/v1/auth/logout") { bearerAuth(reader) },
        )
        for (response in denied) {
            assertEquals(HttpStatusCode.Forbidden, response.status, response.call.request.url.toString())
            assertEquals(AuthCodes.SCOPE_MISSING, response.problem().code)
            assertTrue("insufficient_scope" in response.headers[HttpHeaders.WWWAuthenticate].orEmpty())
        }
    }

    @Test
    fun aWritingTokenPushesChanges() = serverTest {
        val laptop = signIn()
        val writer = newToken(laptop, """["sync:write"]""").token
        val response = note(writer, laptop.account.personalSpaceId)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertTrue("\"applied\"" in response.bodyAsText())
        val changes = client.get("/api/v1/sync/changes") { bearerAuth(laptop.accessToken) }.bodyAsText()
        assertTrue("From a script" in changes)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/sync/changes") { bearerAuth(writer) }.status, "writing is not reading")
    }

    @Test
    fun aTokenEndsWhenItExpiresOrIsDeleted() = serverTest {
        val short = newToken(signIn(), days = 1)
        val long = newToken(signIn())

        clock.advance(Duration.ofDays(1))
        val laptop = signIn()
        val expired = client.get("/api/v1/account") { bearerAuth(short.token) }
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
        assertEquals(AuthCodes.TOKEN_EXPIRED, expired.problem().code)

        assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/devices/${long.apiToken.id}") { bearerAuth(laptop.accessToken) }.status, "a token is no device")
        assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/tokens/${laptop.device.id}") { bearerAuth(laptop.accessToken) }.status, "a device is no token")
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/tokens/${long.apiToken.id}") { bearerAuth(laptop.accessToken) }.status)
        val deleted = client.get("/api/v1/account") { bearerAuth(long.token) }
        assertEquals(HttpStatusCode.Unauthorized, deleted.status)
        assertEquals(AuthCodes.SESSION_REVOKED, deleted.problem().code)
        assertEquals(listOf(short.apiToken.id), client.get("/api/v1/tokens") { bearerAuth(laptop.accessToken) }.body<ApiTokenList>().items.map { it.id })

        // Another account's token is not found, not deletable.
        val bob = signIn("bob")
        assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/tokens/${short.apiToken.id}") { bearerAuth(bob.accessToken) }.status)
    }

    @Test
    fun anAccountHasFiftyTokensAtMost() = serverTest {
        val laptop = signIn()
        val tokens = (1..50).map { newToken(laptop) }
        val response = create(laptop.accessToken)
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals(AuthCodes.TOO_MANY_TOKENS, response.problem().code)
        client.delete("/api/v1/tokens/${tokens.first().apiToken.id}") { bearerAuth(laptop.accessToken) }
        assertEquals(HttpStatusCode.Created, create(laptop.accessToken).status)
    }

    @Test
    fun wrongPasswordsForTokensCountAsFailedSignIns() = serverTest {
        val laptop = signIn()
        repeat(6) { assertEquals(HttpStatusCode.Forbidden, create(laptop.accessToken, password = "guess-$it").status) }
        assertEquals(HttpStatusCode.TooManyRequests, create(laptop.accessToken).status)
    }

    @Test
    fun theExportListsTokensWithoutThemAndRetentionRemovesExpiredOnes() = serverTest {
        val laptop = signIn()
        val made = newToken(laptop, days = 1)
        val export = client.post("/api/v1/account/export") { bearerAuth(laptop.accessToken) }
        val account = ZipInputStream(ByteArrayInputStream(export.bodyAsBytes())).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name == "account.json" }
            zip.readBytes().decodeToString()
        }
        assertTrue("\"api_tokens\"" in account && "Backup" in account, account)
        assertFalse(made.token in account)

        clock.advance(Duration.ofDays(32))
        services.retention.runOnce()
        assertTrue(client.get("/api/v1/tokens") { bearerAuth(signIn(device = "Phone").accessToken) }.body<ApiTokenList>().items.isEmpty())
    }
}
