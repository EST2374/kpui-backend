package dev.kpui.backend.server

import dev.kpui.backend.auth.AndroidApp
import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.PasskeyList
import dev.kpui.backend.auth.PasskeyOptions
import dev.kpui.backend.auth.PasskeyView
import dev.kpui.backend.auth.PasskeysConfig
import dev.kpui.backend.auth.Passkeys
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.testing.SoftAuthenticator
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The relying party of the passkey tests. */
val TEST_PASSKEYS = PasskeysConfig(rpId = "kpui.test")

/** A software passkey for [TEST_PASSKEYS]. */
fun testAuthenticator(algorithm: Int = -7, counting: Boolean = false, synced: Boolean = true) =
    SoftAuthenticator("kpui.test", "https://kpui.test", algorithm, counting, synced)

/** The options of adding a passkey to [session]'s account, with its password. */
suspend fun ServerTest.passkeyOptions(session: SessionView, password: String = "${session.account.username}-password"): HttpResponse =
    client.post("/api/v1/account/passkeys/options") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"password":"$password"}""")
    }

/** Sends [credential] (a `RegistrationResponseJSON`) to add a passkey to [session]'s account. */
suspend fun ServerTest.createPasskey(session: SessionView, credential: String, name: String = "Phone"): HttpResponse =
    client.post("/api/v1/account/passkeys") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"name":"$name","credential":$credential}""")
    }

/** Adds [authenticator]'s passkey to [session]'s account. */
suspend fun ServerTest.addPasskey(session: SessionView, authenticator: SoftAuthenticator, name: String = "Phone"): PasskeyView {
    val options = passkeyOptions(session).body<PasskeyOptions>().publicKey
    val user = options["user"]!!.jsonObject["id"]!!.jsonPrimitive.content
    val response = createPasskey(session, authenticator.register(options.challenge(), user), name)
    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    return response.body()
}

private fun JsonObject.challenge(): String = this["challenge"]!!.jsonPrimitive.content

class PasskeysTest {
    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.login(username: String = "alice"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username.replaceFirstChar { it.uppercase() }, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"Laptop","platform":"linux"}}""")
        }.body()
    }

    private suspend fun ServerTest.signInChallenge(): String {
        // Past the limit of options per address, which these tests are not about.
        clock.advance(Duration.ofSeconds(2))
        val response = client.post("/api/v1/auth/passkey/options")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val options = response.body<PasskeyOptions>().publicKey
        assertEquals("kpui.test", options["rpId"]!!.jsonPrimitive.content)
        assertEquals(0, options["allowCredentials"]!!.jsonArray.size, "no username, so no credentials are named")
        return options.challenge()
    }

    private suspend fun ServerTest.signIn(credential: String, device: String = "Tablet"): HttpResponse = client.post("/api/v1/auth/passkey") {
        contentType(ContentType.Application.Json)
        setBody("""{"credential":$credential,"device":{"name":"$device","platform":"android"}}""")
    }

    private suspend fun ServerTest.passkeys(session: SessionView): List<PasskeyView> =
        client.get("/api/v1/account/passkeys") { bearerAuth(session.accessToken) }.body<PasskeyList>().items

    @Test
    fun aPasskeySignsInWithoutUsernameOrPassword() = serverTest(passkeys = TEST_PASSKEYS) {
        for (algorithm in listOf(-7, -8, -257)) {
            val alice = login()
            val authenticator = testAuthenticator(algorithm)
            val added = addPasskey(alice, authenticator, "Key $algorithm")
            assertEquals("Key $algorithm", added.name)
            assertTrue(added.synced)
            assertNull(added.lastUsedOn)

            val response = signIn(authenticator.signIn(signInChallenge()))
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val session = response.body<SessionView>()
            assertEquals(alice.account.id, session.account.id)
            assertEquals("Tablet", session.device.name)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/account") { bearerAuth(session.accessToken) }.status)
            assertEquals(clock.instant().toString().substring(0, 10), passkeys(alice).single { it.id == added.id }.lastUsedOn)
        }
    }

    @Test
    fun theOptionsAskForADiscoverableVerifiedPasskeyAndExcludeTheAccountsOnes() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val authenticator = testAuthenticator()
        addPasskey(alice, authenticator)
        val options = passkeyOptions(alice).body<PasskeyOptions>().publicKey
        assertEquals("kpui.test", options["rp"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("alice", options["user"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val selection = options["authenticatorSelection"]!!.jsonObject
        assertEquals("required", selection["residentKey"]!!.jsonPrimitive.content)
        assertEquals("required", selection["userVerification"]!!.jsonPrimitive.content)
        assertEquals("none", options["attestation"]!!.jsonPrimitive.content)
        val excluded = options["excludeCredentials"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf(SoftAuthenticator.encode(authenticator.credentialId)), excluded)
    }

    @Test
    fun addingAPasskeyTakesThePasswordAndAFreshChallengeOfTheAccount() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val bob = login("bob")
        val wrong = passkeyOptions(alice, "not-the-password")
        assertEquals(HttpStatusCode.Forbidden, wrong.status)
        assertEquals(AuthCodes.PASSWORD_MISMATCH, wrong.problem().code)

        val options = passkeyOptions(alice).body<PasskeyOptions>().publicKey
        val user = options["user"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val authenticator = testAuthenticator()
        // Bob cannot use Alice's challenge, and trying uses it up.
        val stolen = createPasskey(bob, authenticator.register(options.challenge(), user))
        assertEquals(HttpStatusCode.Forbidden, stolen.status)
        assertEquals(AuthCodes.PASSKEY_INVALID, stolen.problem().code)
        assertEquals(HttpStatusCode.Forbidden, createPasskey(alice, authenticator.register(options.challenge(), user)).status)

        // Expired after five minutes.
        val late = passkeyOptions(alice).body<PasskeyOptions>().publicKey
        clock.advance(Passkeys.CEREMONY.plusSeconds(1))
        assertEquals(HttpStatusCode.Forbidden, createPasskey(alice, authenticator.register(late.challenge(), user)).status)
        assertEquals(emptyList(), passkeys(alice))
    }

    @Test
    fun anAnswerThatDoesNotHoldAddsNothing() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val authenticator = testAuthenticator()
        val wrongs = listOf<(String, String) -> String>(
            { c, u -> authenticator.register(c, u, origin = "https://evil.test") },
            { c, u -> authenticator.register(c, u, rpId = "evil.test") },
            { c, u -> authenticator.register(c, u, type = "webauthn.get") },
            { c, u -> authenticator.register(c, u, userVerified = false) },
        )
        for (wrong in wrongs) {
            val options = passkeyOptions(alice).body<PasskeyOptions>().publicKey
            val response = createPasskey(alice, wrong(options.challenge(), options["user"]!!.jsonObject["id"]!!.jsonPrimitive.content))
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(AuthCodes.PASSKEY_INVALID, response.problem().code)
        }
        val malformed = createPasskey(alice, """{"id":"AA","rawId":"AA","type":"public-key","response":{"clientDataJSON":"not base64!"}}""")
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertEquals(ProblemCodes.REQUEST_INVALID, malformed.problem().code)
        assertEquals(emptyList(), passkeys(alice))
    }

    @Test
    fun aPasskeyIsAddedOnce() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val bob = login("bob")
        val authenticator = testAuthenticator()
        addPasskey(alice, authenticator)
        for (session in listOf(alice, bob)) {
            val options = passkeyOptions(session).body<PasskeyOptions>().publicKey
            val again = createPasskey(session, authenticator.register(options.challenge(), options["user"]!!.jsonObject["id"]!!.jsonPrimitive.content))
            assertEquals(HttpStatusCode.Conflict, again.status)
            assertEquals(AuthCodes.PASSKEY_EXISTS, again.problem().code)
        }
    }

    @Test
    fun signingInChecksEveryPartOfTheAnswer() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val authenticator = testAuthenticator()
        addPasskey(alice, authenticator)
        val stranger = testAuthenticator()
        val wrongs = listOf(
            stranger.signIn(signInChallenge(), userHandle = authenticator.userHandle),
            authenticator.signIn(signInChallenge(), tamper = true),
            authenticator.signIn(signInChallenge(), userHandle = ByteArray(16)),
            authenticator.signIn(signInChallenge(), origin = "https://evil.test"),
            authenticator.signIn(signInChallenge(), rpId = "evil.test"),
            authenticator.signIn(signInChallenge(), userVerified = false),
            authenticator.signIn(signInChallenge(), type = "webauthn.create"),
            authenticator.signIn("bm90LWEtY2hhbGxlbmdl"),
        )
        for (credential in wrongs) {
            val response = signIn(credential)
            assertEquals(HttpStatusCode.Unauthorized, response.status, credential)
            assertEquals(AuthCodes.PASSKEY_INVALID, response.problem().code)
        }
        assertEquals(HttpStatusCode.BadRequest, signIn(authenticator.signIn(signInChallenge(), userHandle = null)).status, "a discoverable passkey names its user")

        // A challenge is good once, also when the first answer to it was wrong, and for five minutes.
        val used = signInChallenge()
        assertEquals(HttpStatusCode.Unauthorized, signIn(authenticator.signIn(used, origin = "https://evil.test")).status)
        assertEquals(HttpStatusCode.Unauthorized, signIn(authenticator.signIn(used)).status)
        val answer = authenticator.signIn(signInChallenge())
        assertEquals(HttpStatusCode.OK, signIn(answer).status)
        assertEquals(HttpStatusCode.Unauthorized, signIn(answer).status)
        val late = authenticator.signIn(signInChallenge())
        clock.advance(Passkeys.CEREMONY.plusSeconds(1))
        assertEquals(HttpStatusCode.Unauthorized, signIn(late).status)
    }

    @Test
    fun aCounterThatGoesBackIsACopy() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val key = testAuthenticator(counting = true, synced = false)
        assertFalse(addPasskey(alice, key).synced)
        assertEquals(HttpStatusCode.OK, signIn(key.signIn(signInChallenge())).status)
        assertEquals(HttpStatusCode.OK, signIn(key.signIn(signInChallenge())).status)
        key.rewindCounter(2)
        assertEquals(HttpStatusCode.Unauthorized, signIn(key.signIn(signInChallenge())).status)
    }

    @Test
    fun passkeysAreRenamedAndRemoved() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val bob = login("bob")
        val authenticator = testAuthenticator()
        val passkey = addPasskey(alice, authenticator)

        val renamed = client.patch("/api/v1/account/passkeys/${passkey.id}") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Old phone"}""")
        }
        assertEquals("Old phone", renamed.body<PasskeyView>().name)
        assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/account/passkeys/${passkey.id}") { bearerAuth(bob.accessToken) }.status, "not Bob's")
        assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/account/passkeys/not-an-id") { bearerAuth(alice.accessToken) }.status)

        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/account/passkeys/${passkey.id}") { bearerAuth(alice.accessToken) }.status)
        assertEquals(emptyList(), passkeys(alice))
        assertEquals(HttpStatusCode.Unauthorized, signIn(authenticator.signIn(signInChallenge())).status)
    }

    @Test
    fun anAccountHasAtMostTwentyPasskeys() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        repeat(Passkeys.MAX_PASSKEYS) { addPasskey(alice, testAuthenticator(), "Key $it") }
        val more = passkeyOptions(alice)
        assertEquals(HttpStatusCode.Conflict, more.status)
        assertEquals(AuthCodes.TOO_MANY_PASSKEYS, more.problem().code)
    }

    @Test
    fun apiTokensCannotManagePasskeys() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = login()
        val token = client.post("/api/v1/tokens") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Script","scopes":["sync:read","sync:write"],"expires_in_days":30,"password":"alice-password"}""")
        }.body<NewApiToken>().token
        val response = client.get("/api/v1/account/passkeys") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals(AuthCodes.SCOPE_MISSING, response.problem().code)
    }

    @Test
    fun optionsForSigningInAreLimitedPerAddress() = serverTest(passkeys = TEST_PASSKEYS) {
        repeat(10) { assertEquals(HttpStatusCode.OK, client.post("/api/v1/auth/passkey/options").status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/api/v1/auth/passkey/options").status)
        clock.advance(Duration.ofSeconds(2))
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/auth/passkey/options").status)
    }

    @Test
    fun withoutADomainPasskeysAreOff() = serverTest {
        val alice = login()
        for (response in listOf(client.post("/api/v1/auth/passkey/options"), passkeyOptions(alice))) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals(AuthCodes.PASSKEYS_UNAVAILABLE, response.problem().code)
        }
        assertEquals(emptyList(), passkeys(alice))
        assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/assetlinks.json").status)
    }

    @Test
    fun assetLinksNameTheAndroidApps() = serverTest(
        passkeys = TEST_PASSKEYS.copy(androidApps = listOf(AndroidApp.parse("dev.kpui.app:" + List(32) { "AB" }.joinToString(":")))),
    ) {
        val response = client.get("/.well-known/assetlinks.json")
        assertEquals(HttpStatusCode.OK, response.status)
        val statement = response.body<JsonArray>().single().jsonObject
        assertEquals("delegate_permission/common.get_login_creds", statement["relation"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("dev.kpui.app", statement["target"]!!.jsonObject["package_name"]!!.jsonPrimitive.content)

        // The app's origin is accepted in the client data.
        val alice = login()
        val app = SoftAuthenticator("kpui.test", "android:apk-key-hash:" + SoftAuthenticator.encode(ByteArray(32) { 0xAB.toByte() }))
        addPasskey(alice, app)
        assertEquals(HttpStatusCode.OK, signIn(app.signIn(signInChallenge())).status)
    }
}
