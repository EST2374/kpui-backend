package dev.kpui.backend.server

import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.RecoveryCodes
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.auth.Totp
import dev.kpui.backend.auth.TotpSetup
import dev.kpui.backend.auth.TotpStatus
import dev.kpui.backend.core.Problem
import dev.kpui.backend.db.queryOne
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TotpTest {
    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.login(code: String? = null, password: String = "alice-password"): HttpResponse {
        if (services.auth.findAccount("alice") == null) services.auth.createAccount("alice", "Alice", "alice-password", Roles.MEMBER)
        val totp = code?.let { ""","totp_code":"$it"""" } ?: ""
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"alice","password":"$password","device":{"name":"Laptop","platform":"linux"}$totp}""")
        }
    }

    private suspend fun ServerTest.withPassword(path: String, session: SessionView, password: String = "alice-password", delete: Boolean = false): HttpResponse {
        val build: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"$password"}""")
        }
        return if (delete) client.delete(path, build) else client.post(path, build)
    }

    private fun ServerTest.codeNow(secret: String): String = Totp.code(secret, Totp.step(clock.instant().epochSecond))

    private suspend fun ServerTest.confirm(session: SessionView, code: String): HttpResponse = client.post("/api/v1/account/totp/confirm") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"code":"$code"}""")
    }

    /** Signs Alice in, turns TOTP on and returns the session, the secret and the recovery codes. */
    private suspend fun ServerTest.enable(): Triple<SessionView, String, List<String>> {
        val session = login().body<SessionView>()
        val setup = withPassword("/api/v1/account/totp", session)
        assertEquals(HttpStatusCode.Created, setup.status, setup.bodyAsText())
        val secret = setup.body<TotpSetup>().secret
        val confirmed = confirm(session, codeNow(secret))
        assertEquals(HttpStatusCode.OK, confirmed.status, confirmed.bodyAsText())
        // The code used to confirm is spent: the next sign-in needs the next step's code.
        clock.advance(Duration.ofSeconds(30))
        return Triple(session, secret, confirmed.body<RecoveryCodes>().codes)
    }

    @Test
    fun aLostAuthenticatorAppIsTurnedOffOnTheCommandLine() = serverTest {
        enable()
        services.auth.resetPassword("alice", "another-password", totpOff = false)
        assertEquals(AuthCodes.TOTP_REQUIRED, login(password = "another-password").problem().code, "the code is still wanted")
        services.auth.resetPassword("alice", "alice-password", totpOff = true)
        val session = login().body<SessionView>()
        val status = client.get("/api/v1/account/totp") { bearerAuth(session.accessToken) }.body<TotpStatus>()
        assertFalse(status.enabled)
        assertEquals(0, status.recoveryCodesLeft)
    }

    @Test
    fun settingUpTakesThePasswordAndTheFirstCode() = serverTest {
        val session = login().body<SessionView>()
        assertEquals(HttpStatusCode.Forbidden, withPassword("/api/v1/account/totp", session, "wrong").status)
        val setup = withPassword("/api/v1/account/totp", session).body<TotpSetup>()
        assertTrue(setup.otpauthUri.startsWith("otpauth://totp/kpui%3Aalice?secret=${setup.secret}"))

        val wrong = confirm(session, "000000".takeIf { it != codeNow(setup.secret) } ?: "111111")
        assertEquals(HttpStatusCode.Forbidden, wrong.status)
        assertEquals(AuthCodes.TOTP_INVALID, wrong.problem().code)
        assertFalse(client.get("/api/v1/account/totp") { bearerAuth(session.accessToken) }.body<TotpStatus>().enabled, "pending until confirmed")
        assertEquals(HttpStatusCode.OK, login().status, "a pending setup asks for no code")

        val codes = confirm(session, codeNow(setup.secret)).body<RecoveryCodes>().codes
        assertEquals(10, codes.size)
        assertTrue(codes.all { Regex("^[a-z2-7]{4}(-[a-z2-7]{4}){3}$").matches(it) }, codes.toString())
        val status = client.get("/api/v1/account/totp") { bearerAuth(session.accessToken) }.body<TotpStatus>()
        assertEquals(TotpStatus(true, "2026-01-15T10:00:00Z", 10), status)

        val again = withPassword("/api/v1/account/totp", session)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals(AuthCodes.TOTP_ENABLED, again.problem().code)
    }

    @Test
    fun signingInAsksForTheCodeAfterThePassword() = serverTest {
        val (_, secret, _) = enable()

        val wrongPassword = login(password = "not-the-password")
        assertEquals(AuthCodes.INVALID_CREDENTIALS, wrongPassword.problem().code, "nothing about TOTP before the password")
        val missing = login()
        assertEquals(HttpStatusCode.Unauthorized, missing.status)
        assertEquals(AuthCodes.TOTP_REQUIRED, missing.problem().code)

        val code = codeNow(secret)
        assertEquals(HttpStatusCode.OK, login(code).status)
        val replayed = login(code)
        assertEquals(HttpStatusCode.Unauthorized, replayed.status)
        assertEquals(AuthCodes.TOTP_INVALID, replayed.problem().code, "a code is good once")

        clock.advance(Duration.ofSeconds(30))
        assertEquals(HttpStatusCode.OK, login(codeNow(secret)).status)
    }

    @Test
    fun aRecoveryCodeSignsInOnce() = serverTest {
        val (session, _, codes) = enable()
        assertEquals(HttpStatusCode.OK, login(codes[0].uppercase().replace("-", " ")).status, "any grouping and case")
        assertEquals(AuthCodes.TOTP_INVALID, login(codes[0]).problem().code)
        assertEquals(9, client.get("/api/v1/account/totp") { bearerAuth(session.accessToken) }.body<TotpStatus>().recoveryCodesLeft)

        val renewed = withPassword("/api/v1/account/totp/recovery-codes", session).body<RecoveryCodes>().codes
        assertEquals(AuthCodes.TOTP_INVALID, login(codes[1]).problem().code, "the old codes are gone")
        assertEquals(HttpStatusCode.OK, login(renewed[1]).status)
    }

    @Test
    fun wrongCodesCountAsFailedSignInsButAskingDoesNot() = serverTest {
        val (_, secret, _) = enable()
        repeat(10) { assertEquals(AuthCodes.TOTP_REQUIRED, login().problem().code) }
        repeat(6) { assertEquals(AuthCodes.TOTP_INVALID, login("00000$it").problem().code) }
        assertEquals(HttpStatusCode.TooManyRequests, login(codeNow(secret)).status)
    }

    @Test
    fun turningItOffTakesThePasswordAndRemovesEverything() = serverTest {
        val (session, _, _) = enable()
        assertEquals(HttpStatusCode.Forbidden, withPassword("/api/v1/account/totp", session, "wrong", delete = true).status)
        assertEquals(HttpStatusCode.NoContent, withPassword("/api/v1/account/totp", session, delete = true).status)
        assertEquals(HttpStatusCode.OK, login().status)
        assertEquals(HttpStatusCode.NotFound, withPassword("/api/v1/account/totp", session, delete = true).status)
        val left = db.read { connection ->
            (connection.queryOne("SELECT COUNT(*) FROM totp") { it.getInt(1) } ?: 0) +
                (connection.queryOne("SELECT COUNT(*) FROM recovery_codes") { it.getInt(1) } ?: 0)
        }
        assertEquals(0, left)
    }
}
