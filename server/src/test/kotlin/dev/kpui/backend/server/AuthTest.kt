package dev.kpui.backend.server

import dev.kpui.backend.auth.AccountView
import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.DevicePage
import dev.kpui.backend.auth.DeviceView
import dev.kpui.backend.auth.InviteList
import dev.kpui.backend.auth.InviteView
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.auth.Tokens
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.db.queryList
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Duration
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthTest {
    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.post(path: String, json: String, token: String? = null): HttpResponse =
        client.post(path) {
            contentType(ContentType.Application.Json)
            token?.let { bearerAuth(it) }
            setBody(json)
        }

    private suspend fun ServerTest.login(username: String, password: String, device: String = "Laptop"): HttpResponse =
        post("/api/v1/auth/login", """{"username":"$username","password":"$password","device":{"name":"$device","platform":"linux"}}""")

    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Laptop", role: String = Roles.MEMBER): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username.replaceFirstChar { it.uppercase() }, "$username-password", role)
        val response = login(username, "$username-password", device)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    @Test
    fun theSetupTokenMakesTheFirstAccountAnAdmin() = serverTest {
        val setup = assertNotNull(services.auth.renewSetupToken())
        val response = post(
            "/api/v1/auth/register",
            """{"invite_token":"$setup","username":"admin","display_name":"Admin","password":"long-enough-password","device":{"name":"Laptop","platform":"linux"}}""",
        )
        assertEquals(HttpStatusCode.Created, response.status)
        val session = response.body<SessionView>()
        assertEquals(Roles.ADMIN, session.account.role)
        assertTrue(session.device.current)
        assertNull(services.auth.renewSetupToken(), "no setup token once an account exists")

        val again = post(
            "/api/v1/auth/register",
            """{"invite_token":"$setup","username":"other","display_name":"Other","password":"long-enough-password","device":{"name":"Phone","platform":"android"}}""",
        )
        assertEquals(HttpStatusCode.Forbidden, again.status)
        assertEquals(AuthCodes.INVITE_INVALID, again.problem().code)
    }

    @Test
    fun anInviteRegistersAMemberOnce() = serverTest {
        val invite = services.auth.createInvite()
        val body = """{"invite_token":"$invite","username":"bob","display_name":"Bob","password":"long-enough-password","device":{"name":"Phone","platform":"android"}}"""
        val response = post("/api/v1/auth/register", body)
        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals(Roles.MEMBER, response.body<SessionView>().account.role)
        assertEquals(AuthCodes.INVITE_INVALID, post("/api/v1/auth/register", body).problem().code)

        val second = services.auth.createInvite()
        val taken = post("/api/v1/auth/register", body.replace(invite, second))
        assertEquals(HttpStatusCode.Conflict, taken.status)
        assertEquals(AuthCodes.USERNAME_TAKEN, taken.problem().code)
    }

    @Test
    fun anAdminInvitesFromAnApp() = serverTest {
        suspend fun ask(token: String?) = client.post("/api/v1/invites") { token?.let { bearerAuth(it) } }
        val admin = signIn("alice", role = Roles.ADMIN)
        val answer = ask(admin.accessToken)
        assertEquals(HttpStatusCode.Created, answer.status, answer.bodyAsText())
        val invite = answer.body<InviteView>()
        assertEquals((clock.instant() + Duration.ofDays(7)).toString(), invite.expiresAt)
        assertFalse(invite.token in invite.toString())

        fun body(token: String, name: String) =
            """{"invite_token":"$token","username":"$name","display_name":"Bob","password":"long-enough-password","device":{"name":"Phone","platform":"android"}}"""
        val bob = post("/api/v1/auth/register", body(invite.token, "bob")).body<SessionView>()
        assertEquals(Roles.MEMBER, bob.account.role, "an invited account does not manage the server")

        val member = ask(bob.accessToken)
        assertEquals(HttpStatusCode.Forbidden, member.status)
        assertEquals(AuthCodes.ADMIN_REQUIRED, member.problem().code)
        assertEquals(HttpStatusCode.Unauthorized, ask(null).status)

        val late = ask(admin.accessToken).body<InviteView>()
        clock.advance(Duration.ofDays(7))
        assertEquals(AuthCodes.INVITE_INVALID, post("/api/v1/auth/register", body(late.token, "carol")).problem().code)
    }

    @Test
    fun anAdminSeesAndWithdrawsOpenInvites() = serverTest {
        val admin = signIn("alice", role = Roles.ADMIN)
        suspend fun list(token: String = admin.accessToken) = client.get("/api/v1/invites") { bearerAuth(token) }
        suspend fun open() = list().body<InviteList>().items
        suspend fun withdraw(id: String, token: String = admin.accessToken) = client.delete("/api/v1/invites/$id") { bearerAuth(token) }
        fun body(token: String, name: String) =
            """{"invite_token":"$token","username":"$name","display_name":"Bob","password":"long-enough-password","device":{"name":"Phone","platform":"android"}}"""
        assertEquals(emptyList(), open())

        val first = client.post("/api/v1/invites") { bearerAuth(admin.accessToken) }.body<InviteView>()
        clock.advance(Duration.ofMinutes(1))
        val fromTheCommandLine = services.auth.createInvite(Roles.ADMIN)
        val listed = open()
        assertEquals(listOf(first.id to "alice", listed[1].id to null), listed.map { it.id to it.createdBy })
        assertEquals(listOf(Roles.MEMBER, Roles.ADMIN), listed.map { it.role })
        assertEquals(first.expiresAt, listed[0].expiresAt)
        val text = list().bodyAsText()
        for (token in listOf(first.token, fromTheCommandLine)) assertFalse(token in text || Tokens.hash(token) in text, "the list tells no secret")

        assertEquals(HttpStatusCode.NoContent, withdraw(first.id).status)
        assertEquals(HttpStatusCode.NotFound, withdraw(first.id).status)
        assertEquals(HttpStatusCode.NotFound, withdraw("nonsense").status)
        assertEquals(AuthCodes.INVITE_INVALID, post("/api/v1/auth/register", body(first.token, "bob")).problem().code)

        val used = client.post("/api/v1/invites") { bearerAuth(admin.accessToken) }.body<InviteView>()
        val bob = post("/api/v1/auth/register", body(used.token, "bob")).body<SessionView>()
        assertEquals(listOf(listed[1]), open(), "a used one is gone")
        assertEquals(HttpStatusCode.NotFound, withdraw(used.id).status)
        assertEquals(AuthCodes.ADMIN_REQUIRED, list(bob.accessToken).problem().code)
        assertEquals(AuthCodes.ADMIN_REQUIRED, withdraw(listed[1].id, bob.accessToken).problem().code)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/invites").status)

        clock.advance(Duration.ofDays(7))
        assertEquals(emptyList(), list(signIn("alice").accessToken).body<InviteList>().items, "nor does an expired one show")
    }

    @Test
    fun oneInviteMakesOneAccountHoweverManyAskAtOnce() = serverTest {
        val invite = services.auth.createInvite()
        val answers = coroutineScope {
            List(4) { n ->
                async(Dispatchers.IO) {
                    post(
                        "/api/v1/auth/register",
                        """{"invite_token":"$invite","username":"bob$n","display_name":"Bob","password":"long-enough-password","device":{"name":"Phone","platform":"android"}}""",
                    ).status
                }
            }.awaitAll()
        }
        assertEquals(1, answers.count { it == HttpStatusCode.Created }, "$answers")
    }

    private suspend fun ServerTest.changePassword(session: SessionView, old: String, new: String, more: String = "") =
        client.post("/api/v1/account/password") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"$old","new_password":"$new"$more}""")
        }

    private suspend fun ServerTest.stillIn(session: SessionView): Boolean =
        client.get("/api/v1/account") { bearerAuth(session.accessToken) }.status == HttpStatusCode.OK

    @Test
    fun aChangedPasswordReplacesTheOldOne() = serverTest {
        val laptop = signIn()
        val phone = signIn(device = "Phone")
        val wrong = changePassword(laptop, "not-the-password", "a-better-password")
        assertEquals(HttpStatusCode.Forbidden, wrong.status)
        assertEquals(AuthCodes.PASSWORD_MISMATCH, wrong.problem().code)
        val short = changePassword(laptop, "alice-password", "short")
        assertEquals(HttpStatusCode.BadRequest, short.status)
        assertEquals(listOf("new_password"), short.problem().errors!!.map { it.field })

        assertEquals(HttpStatusCode.NoContent, changePassword(laptop, "alice-password", "a-better-password").status)
        assertEquals(HttpStatusCode.Unauthorized, login("alice", "alice-password").status)
        assertEquals(HttpStatusCode.OK, login("alice", "a-better-password").status)
        assertTrue(stillIn(laptop) && stillIn(phone), "devices stay signed in")
    }

    @Test
    fun aChangedPasswordCanSignTheOtherDevicesOut() = serverTest {
        val laptop = signIn()
        val phone = signIn(device = "Phone")
        val bob = signIn("bob")
        assertEquals(HttpStatusCode.NoContent, changePassword(laptop, "alice-password", "a-better-password", ""","sign_out_others":true""").status)
        assertTrue(stillIn(laptop))
        assertFalse(stillIn(phone))
        assertTrue(stillIn(bob), "nobody else's")
        val renewed = post("/api/v1/auth/refresh", """{"refresh_token":"${phone.refreshToken}"}""")
        assertEquals(AuthCodes.SESSION_REVOKED, renewed.problem().code)
    }

    @Test
    fun guessingThePasswordByChangingItIsLimited() = serverTest {
        val session = signIn()
        val answers = List(12) { changePassword(session, "guess-number-$it", "a-better-password").status }
        assertEquals(HttpStatusCode.Forbidden, answers.first())
        assertEquals(HttpStatusCode.TooManyRequests, answers.last())
    }

    @Test
    fun capitalLettersInAUsernameAreSmallOnes() = serverTest {
        suspend fun register(username: String) = post(
            "/api/v1/auth/register",
            """{"invite_token":"${services.auth.createInvite()}","username":"$username","display_name":"EST","password":"long-enough-password","device":{"name":"Laptop","platform":"linux"}}""",
        )
        val response = register("EST_2374")
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        assertEquals("est_2374", response.body<SessionView>().account.username)
        assertEquals(AuthCodes.USERNAME_TAKEN, register("Est_2374").problem().code)

        for (typed in listOf("est_2374", "EST_2374", "Est_2374")) {
            assertEquals(HttpStatusCode.OK, login(typed, "long-enough-password").status, typed)
        }
    }

    @Test
    fun anInviteExpires() = serverTest {
        val invite = services.auth.createInvite()
        clock.advance(Duration.ofDays(8))
        val response = post(
            "/api/v1/auth/register",
            """{"invite_token":"$invite","username":"bob","display_name":"Bob","password":"long-enough-password","device":{"name":"Phone","platform":"android"}}""",
        )
        assertEquals(AuthCodes.INVITE_INVALID, response.problem().code)
    }

    @Test
    fun registeringChecksEveryField() = serverTest {
        val response = post(
            "/api/v1/auth/register",
            """{"invite_token":"x","username":"No Spaces","display_name":"","password":"short","device":{"name":"Phone","platform":"amiga"}}""",
        )
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val problem = response.problem()
        assertEquals(ProblemCodes.REQUEST_INVALID, problem.code)
        assertEquals(setOf("username", "display_name", "password", "device.platform"), problem.errors!!.map { it.field }.toSet())
    }

    @Test
    fun aMissingFieldIsAnInvalidRequest() = serverTest {
        val response = post("/api/v1/auth/login", """{"username":"alice"}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(ProblemCodes.REQUEST_INVALID, response.problem().code)
    }

    @Test
    fun signingInGivesTokensThatOpenTheAccount() = serverTest {
        val session = signIn()
        assertEquals("alice", session.account.username)
        assertNotEquals(session.accessToken, session.refreshToken)

        val account = client.get("/api/v1/account") { bearerAuth(session.accessToken) }.body<AccountView>()
        assertEquals(session.account, account)

        val current = client.get("/api/v1/devices/current") { bearerAuth(session.accessToken) }.body<DeviceView>()
        assertEquals("Laptop", current.name)
        assertEquals("2026-01-15", current.lastSeenOn)
        assertTrue(current.current)
    }

    @Test
    fun aWrongPasswordAndAnUnknownUserLookTheSame() = serverTest {
        signIn()
        val wrong = login("alice", "not-the-password")
        val unknown = login("nobody", "not-the-password")
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertEquals(HttpStatusCode.Unauthorized, unknown.status)
        assertEquals(wrong.problem(), unknown.problem())
        assertEquals(AuthCodes.INVALID_CREDENTIALS, wrong.problem().code)
    }

    @Test
    fun routesNeedAValidToken() = serverTest {
        val none = client.get("/api/v1/account")
        assertEquals(HttpStatusCode.Unauthorized, none.status)
        assertEquals("Bearer", none.headers[HttpHeaders.WWWAuthenticate])
        val forged = client.get("/api/v1/account") { bearerAuth("not-a-token") }
        assertEquals(AuthCodes.INVALID_CREDENTIALS, forged.problem().code)
    }

    @Test
    fun anAccessTokenExpiresAndARefreshRenewsIt() = serverTest {
        val session = signIn()
        clock.advance(Duration.ofMinutes(61))
        val expired = client.get("/api/v1/account") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
        assertEquals(AuthCodes.TOKEN_EXPIRED, expired.problem().code)

        val renewed = post("/api/v1/auth/refresh", """{"refresh_token":"${session.refreshToken}"}""").body<SessionView>()
        assertNotEquals(session.refreshToken, renewed.refreshToken, "the refresh token rotates")
        assertEquals(session.device.id, renewed.device.id)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/account") { bearerAuth(renewed.accessToken) }.status)
    }

    @Test
    fun reusingARefreshTokenRevokesTheSession() = serverTest {
        val session = signIn()
        val renewed = post("/api/v1/auth/refresh", """{"refresh_token":"${session.refreshToken}"}""").body<SessionView>()

        val reused = post("/api/v1/auth/refresh", """{"refresh_token":"${session.refreshToken}"}""")
        assertEquals(HttpStatusCode.Unauthorized, reused.status)
        assertEquals(AuthCodes.SESSION_REVOKED, reused.problem().code)

        // Both the copy and the legitimate device are out: the server cannot tell them apart.
        assertEquals(AuthCodes.SESSION_REVOKED, client.get("/api/v1/account") { bearerAuth(renewed.accessToken) }.problem().code)
        assertEquals(AuthCodes.SESSION_REVOKED, post("/api/v1/auth/refresh", """{"refresh_token":"${renewed.refreshToken}"}""").problem().code)
    }

    @Test
    fun aRefreshIsKeptAsItsDayAndForAsLongAsATokenIsValid() = serverTest {
        val session = signIn()
        suspend fun days() = db.read { connection -> connection.queryList("SELECT used_at FROM used_refresh_tokens") { it.getLong(1) } }
        clock.advance(Duration.ofHours(1))
        val at = clock.instant()
        post("/api/v1/auth/refresh", """{"refresh_token":"${session.refreshToken}"}""")
        val midnight = at.truncatedTo(ChronoUnit.DAYS)
        assertNotEquals(midnight, at, "the test's clock does not stand at midnight")
        assertEquals(listOf(midnight.toEpochMilli()), days())

        clock.advance(Duration.ofDays(90))
        services.auth.purgeExpired(clock.instant().minus(Duration.ofDays(365)))
        assertEquals(1, days().size, "90 days later to the hour a copy would still be noticed")
        clock.advance(Duration.ofDays(1))
        services.auth.purgeExpired(clock.instant().minus(Duration.ofDays(365)))
        assertEquals(emptyList(), days())
    }

    @Test
    fun aRefreshTokenExpires() = serverTest {
        val session = signIn()
        clock.advance(Duration.ofDays(91))
        assertEquals(AuthCodes.TOKEN_EXPIRED, post("/api/v1/auth/refresh", """{"refresh_token":"${session.refreshToken}"}""").problem().code)
    }

    @Test
    fun signingOutEndsBothTokens() = serverTest {
        val session = signIn()
        assertEquals(HttpStatusCode.NoContent, post("/api/v1/auth/logout", "", session.accessToken).status)
        assertEquals(AuthCodes.SESSION_REVOKED, client.get("/api/v1/account") { bearerAuth(session.accessToken) }.problem().code)
        assertEquals(AuthCodes.SESSION_REVOKED, post("/api/v1/auth/refresh", """{"refresh_token":"${session.refreshToken}"}""").problem().code)
    }

    @Test
    fun revokingADeviceEndsItsAccessAtOnce() = serverTest {
        val laptop = signIn(device = "Laptop")
        clock.advance(Duration.ofMillis(1))
        val phone = signIn(device = "Phone")

        val devices = client.get("/api/v1/devices") { bearerAuth(laptop.accessToken) }.body<DevicePage>()
        assertEquals(listOf("Laptop", "Phone"), devices.items.map { it.name })
        assertEquals(listOf(true, false), devices.items.map { it.current })

        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/devices/${phone.device.id}") { bearerAuth(laptop.accessToken) }.status)
        assertEquals(AuthCodes.SESSION_REVOKED, client.get("/api/v1/account") { bearerAuth(phone.accessToken) }.problem().code)
        assertEquals(listOf("Laptop"), client.get("/api/v1/devices") { bearerAuth(laptop.accessToken) }.body<DevicePage>().items.map { it.name })
    }

    @Test
    fun anotherAccountsDeviceIsNotFound() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val response = client.delete("/api/v1/devices/${bob.device.id}") { bearerAuth(alice.accessToken) }
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/account") { bearerAuth(bob.accessToken) }.status)
        val renamed = client.patch("/api/v1/devices/${bob.device.id}") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Mine now"}""")
        }
        assertEquals(HttpStatusCode.NotFound, renamed.status)
    }

    @Test
    fun aDeviceCanBeRenamed() = serverTest {
        val session = signIn()
        val renamed = client.patch("/api/v1/devices/${session.device.id}") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Work laptop"}""")
        }.body<DeviceView>()
        assertEquals("Work laptop", renamed.name)
        assertTrue(renamed.current)
    }

    @Test
    fun devicesComeInPages() = serverTest {
        // Devices are listed by id, which orders them by the millisecond they signed in.
        val sessions = (1..5).map {
            clock.advance(Duration.ofMillis(1))
            signIn(device = "Device $it")
        }
        val token = sessions.first().accessToken
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = client.get("/api/v1/devices?limit=2" + (cursor?.let { "&cursor=$it" } ?: "")) { bearerAuth(token) }.body<DevicePage>()
            assertTrue(page.items.size <= 2)
            seen += page.items.map { it.name }
            cursor = page.nextCursor
        } while (cursor != null)
        assertEquals((1..5).map { "Device $it" }, seen)

        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/devices?limit=0") { bearerAuth(token) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/devices?cursor=nonsense") { bearerAuth(token) }.status)
    }

    @Test
    fun theDayADeviceWasLastSeenMoves() = serverTest {
        val session = signIn()
        clock.advance(Duration.ofMinutes(50))
        clock.advance(Duration.ofHours(23))
        val renewed = post("/api/v1/auth/refresh", """{"refresh_token":"${session.refreshToken}"}""").body<SessionView>()
        assertEquals("2026-01-16", renewed.device.lastSeenOn)
        clock.advance(Duration.ofMinutes(30))
        val current = client.get("/api/v1/devices/current") { bearerAuth(renewed.accessToken) }.body<DeviceView>()
        assertEquals("2026-01-16", current.lastSeenOn)
    }

    @Test
    fun guessingPasswordsGetsSlower() = serverTest {
        signIn()
        repeat(5) { assertEquals(HttpStatusCode.Unauthorized, login("alice", "guess-$it").status) }
        val sixth = login("alice", "guess-6")
        assertEquals(HttpStatusCode.Unauthorized, sixth.status, "five failures are free")
        val blocked = login("alice", "alice-password")
        assertEquals(HttpStatusCode.TooManyRequests, blocked.status, "the right password waits too")
        assertEquals("1", blocked.headers[HttpHeaders.RetryAfter])
        assertEquals(ProblemCodes.RATE_LIMITED, blocked.problem().code)

        clock.advance(Duration.ofSeconds(1))
        assertEquals(HttpStatusCode.Unauthorized, login("alice", "guess-7").status)
        assertEquals("2", login("alice", "guess-8").headers[HttpHeaders.RetryAfter], "the delay doubles")
        clock.advance(Duration.ofSeconds(2))
        assertEquals(HttpStatusCode.OK, login("alice", "alice-password").status)
        assertEquals(HttpStatusCode.Unauthorized, login("alice", "guess-9").status, "a success starts over")
    }

    @Test
    fun guessesAtTheSameMomentAreLimitedLikeOnesAfterEachOther() = serverTest {
        val session = signIn()
        suspend fun atOnce(guess: suspend (Int) -> HttpResponse) =
            coroutineScope { List(100) { async(Dispatchers.IO) { guess(it).status } }.awaitAll() }.groupingBy { it }.eachCount()

        val logins = atOnce { login("alice", "guess-$it") }
        assertEquals(setOf(HttpStatusCode.Unauthorized, HttpStatusCode.TooManyRequests), logins.keys)
        assertTrue(logins.getValue(HttpStatusCode.Unauthorized) <= 6, "$logins")

        // The routes that ask for the password again share the count of the account.
        clock.advance(Duration.ofMinutes(16))
        val changes = atOnce { changePassword(session, "guess-$it", "another-long-password") }
        assertEquals(setOf(HttpStatusCode.Forbidden, HttpStatusCode.TooManyRequests), changes.keys)
        assertTrue(changes.getValue(HttpStatusCode.Forbidden) <= 6, "$changes")
        login("alice", "one-more-guess")
        assertEquals(HttpStatusCode.TooManyRequests, login("alice", "alice-password").status)
    }

    @Test
    fun guessingInvitesIsLimitedPerAddress() = serverTest(trustForwardedHeaders = true) {
        suspend fun register(address: String) = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.XForwardedFor, "203.0.113.9, $address")
            setBody("""{"invite_token":"guess","username":"eve","display_name":"Eve","password":"long-enough-password","device":{"name":"x","platform":"other"}}""")
        }
        repeat(11) { assertEquals(HttpStatusCode.Forbidden, register("198.51.100.1").status) }
        assertEquals(HttpStatusCode.TooManyRequests, register("198.51.100.1").status)
        assertEquals(HttpStatusCode.Forbidden, register("198.51.100.2").status, "another client is not affected")
        // One customer has a whole /64 of IPv6 addresses.
        repeat(11) { assertEquals(HttpStatusCode.Forbidden, register("2001:db8:0:1::${it + 1}").status) }
        assertEquals(HttpStatusCode.TooManyRequests, register("2001:db8:0:1::ffff").status)
        assertEquals(HttpStatusCode.Forbidden, register("2001:db8:0:2::1").status, "the next network is another client")
    }

    @Test
    fun tokensAndPasswordsNeverAppearInTheDatabase() = serverTest {
        val session = signIn()
        val dump = db.read { connection ->
            buildString {
                for (table in listOf("accounts", "sessions", "used_refresh_tokens", "invites")) {
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT * FROM $table").use { rows ->
                            while (rows.next()) for (i in 1..rows.metaData.columnCount) append(rows.getString(i)).append(' ')
                        }
                    }
                }
            }
        }
        assertFalse(session.accessToken in dump)
        assertFalse(session.refreshToken in dump)
        assertFalse("alice-password" in dump)
    }

    @Test
    fun aTooLargeBodyIsRefused() = serverTest {
        val response = plainClient.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"${"a".repeat(100_000)}","password":"x","device":{"name":"x","platform":"other"}}""")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        assertEquals(ProblemCodes.REQUEST_TOO_LARGE, response.problem().code)
    }
}
