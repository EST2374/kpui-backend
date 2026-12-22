package dev.kpui.backend.server

import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.Problem
import dev.kpui.backend.oidc.OidcClient
import dev.kpui.backend.oidc.OidcConfig
import dev.kpui.backend.oidc.RedirectView
import dev.kpui.backend.oidc.TokenResponse
import io.ktor.client.call.body
import io.ktor.client.request.basicAuth
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parameters
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The OpenID Connect provider (B15): a signed-in device gets its person a code for the relying
 * party, which redeems it for an ID token. The test plays both the app and the relying party.
 */
class OidcTest {
    private val issuer = "https://kpui.example.org"
    private val callback = "https://matrix.example.org/_tuwunel/sso/callback/matrix"
    private val secret = "a-secret-of-the-homeserver-0123456789"
    private val matrix = OidcClient("matrix", secret, setOf(callback))
    private val other = OidcClient("other", "another-secret-of-another-client-123", setOf("https://other.example.org/cb"))
    private val config = OidcConfig(issuer, listOf(matrix, other))

    private fun oidcTest(block: suspend ServerTest.() -> Unit) = serverTest(oidcConfig = config, block = block)

    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Phone"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, "Alice A.", "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"android"}}""")
        }.body()
    }

    /** The authorization request of the homeserver, as the app passes it on with its token. */
    private suspend fun ServerTest.authorize(token: String?, vararg change: Pair<String, String?>): HttpResponse {
        val query = linkedMapOf<String, String?>(
            "response_type" to "code", "client_id" to "matrix", "redirect_uri" to callback,
            "scope" to "openid profile", "state" to "state-1", "nonce" to "nonce-1",
        ).apply { putAll(change) }
        return client.get("/oidc/authorize") {
            token?.let { bearerAuth(it) }
            query.forEach { (name, value) -> value?.let { parameter(name, it) } }
        }
    }

    /** The code the app is told to carry to the relying party. */
    private suspend fun ServerTest.code(token: String, vararg change: Pair<String, String?>): String {
        val answer = authorize(token, *change)
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        return Url(answer.body<RedirectView>().redirectTo).parameters["code"] ?: error("no code in ${answer.bodyAsText()}")
    }

    /** The relying party redeems [code] with its secret in the Authorization header. */
    private suspend fun ServerTest.redeem(code: String, clientSecret: String = secret, redirectUri: String = callback, clientId: String = "matrix"): HttpResponse =
        client.submitForm(
            "/oidc/token",
            parameters {
                append("grant_type", "authorization_code")
                append("code", code)
                append("redirect_uri", redirectUri)
            },
        ) { basicAuth(clientId, clientSecret) }

    private suspend fun HttpResponse.error(): String = KpuiJson.parseToJsonElement(bodyAsText()).jsonObject.getValue("error").jsonPrimitive.content

    private fun decode(part: String): JsonObject = KpuiJson.parseToJsonElement(String(Base64.getUrlDecoder().decode(part))).jsonObject

    /** The claims of [idToken], after checking its signature against the key set as a relying party does. */
    private suspend fun ServerTest.verified(idToken: String): JsonObject {
        val (header, payload, signature) = idToken.split('.')
        val head = decode(header)
        assertEquals("RS256", head.getValue("alg").jsonPrimitive.content)
        val keys = client.get("/oidc/jwks").body<JsonObject>().getValue("keys").jsonArray.map { it.jsonObject }
        val jwk = keys.single { it.getValue("kid") == head.getValue("kid") }
        fun number(name: String) = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getValue(name).jsonPrimitive.content))
        val key = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(number("n"), number("e")))
        val fits = Signature.getInstance("SHA256withRSA").run {
            initVerify(key)
            update("$header.$payload".toByteArray())
            verify(Base64.getUrlDecoder().decode(signature))
        }
        assertTrue(fits, "the ID token's signature")
        return decode(payload)
    }

    @Test
    fun aServerWithoutAnIssuerIsNoProvider() = serverTest {
        val session = signIn()
        assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/openid-configuration").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/oidc/jwks").status)
        assertEquals(HttpStatusCode.NotFound, authorize(session.accessToken).status)
        assertEquals(HttpStatusCode.NotFound, redeem("code").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/oidc/userinfo") { bearerAuth("kpo_x") }.status)
    }

    @Test
    fun theMetadataNamesTheEndpointsUnderTheIssuer() = oidcTest {
        val metadata = client.get("/.well-known/openid-configuration").body<JsonObject>()
        fun text(name: String) = metadata.getValue(name).jsonPrimitive.content
        assertEquals(issuer, text("issuer"))
        assertEquals("$issuer/oidc/authorize", text("authorization_endpoint"))
        assertEquals("$issuer/oidc/token", text("token_endpoint"))
        assertEquals("$issuer/oidc/userinfo", text("userinfo_endpoint"))
        assertEquals("$issuer/oidc/jwks", text("jwks_uri"))
        assertEquals(listOf("code"), metadata.getValue("response_types_supported").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("RS256"), metadata.getValue("id_token_signing_alg_values_supported").jsonArray.map { it.jsonPrimitive.content })
        // Every endpoint it names is served.
        val served = builder.application.servedRoutes().map { it.path }.toSet()
        listOf("authorization_endpoint", "token_endpoint", "userinfo_endpoint", "revocation_endpoint", "jwks_uri").forEach {
            assertTrue(text(it).removePrefix(issuer) in served, it)
        }
    }

    @Test
    fun aDeviceSignsItsPersonInAtTheRelyingParty() = oidcTest {
        val session = signIn()
        val answer = authorize(session.accessToken)
        assertEquals("no-store", answer.headers[HttpHeaders.CacheControl])
        val redirect = Url(answer.body<RedirectView>().redirectTo)
        assertEquals(callback, redirect.toString().substringBefore('?'))
        assertEquals("state-1", redirect.parameters["state"])
        assertEquals(issuer, redirect.parameters["iss"])
        val code = redirect.parameters["code"]!!

        val redeemed = redeem(code)
        assertEquals(HttpStatusCode.OK, redeemed.status, redeemed.bodyAsText())
        assertEquals("no-store", redeemed.headers[HttpHeaders.CacheControl])
        val tokens = redeemed.body<TokenResponse>()
        assertEquals("Bearer", tokens.tokenType)
        assertEquals(300, tokens.expiresIn)
        assertEquals("openid profile", tokens.scope)

        val claims = verified(tokens.idToken)
        fun claim(name: String) = claims.getValue(name).jsonPrimitive.content
        assertEquals(issuer, claim("iss"))
        assertEquals("matrix", claim("aud"))
        assertEquals(session.account.id, claim("sub"))
        assertEquals("nonce-1", claim("nonce"))
        assertEquals("alice", claim("preferred_username"))
        assertEquals("Alice A.", claim("name"))
        assertEquals(clock.instant().epochSecond, claims.getValue("iat").jsonPrimitive.long)
        assertEquals(300, claims.getValue("exp").jsonPrimitive.long - claims.getValue("iat").jsonPrimitive.long)
        // Nothing else about the person: no email, no role, no device.
        assertEquals(setOf("iss", "aud", "iat", "exp", "nonce", "sub", "preferred_username", "name"), claims.keys)

        // The access token opens the userinfo endpoint, by both methods, and nothing of the API.
        val userinfo = client.get("/oidc/userinfo") { bearerAuth(tokens.accessToken) }.body<JsonObject>()
        assertEquals(mapOf("sub" to session.account.id, "preferred_username" to "alice", "name" to "Alice A."), userinfo.mapValues { it.value.jsonPrimitive.content })
        assertEquals(userinfo, client.post("/oidc/userinfo") { bearerAuth(tokens.accessToken) }.body<JsonObject>())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/account") { bearerAuth(tokens.accessToken) }.status)
        // Nor does the device's own token open userinfo, or none at all.
        val refused = client.get("/oidc/userinfo") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.Unauthorized, refused.status)
        assertEquals("invalid_token", refused.error())
        assertEquals("Bearer error=\"invalid_token\"", refused.headers[HttpHeaders.WWWAuthenticate])
        assertEquals(HttpStatusCode.Unauthorized, client.get("/oidc/userinfo").status)

        // Five minutes later the access token is over.
        clock.advance(Duration.ofSeconds(301))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/oidc/userinfo") { bearerAuth(tokens.accessToken) }.status)
    }

    @Test
    fun theSecretMayComeInTheFormAndTheVerifierMustFitTheChallenge() = oidcTest {
        val session = signIn()
        val verifier = "a-code-verifier-of-at-least-43-characters-0123456789"
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        suspend fun redeemWith(code: String, verifier: String?) = client.submitForm(
            "/oidc/token",
            parameters {
                append("grant_type", "authorization_code")
                append("code", code)
                append("redirect_uri", callback)
                append("client_id", "matrix")
                append("client_secret", secret)
                verifier?.let { append("code_verifier", it) }
            },
        )
        val pkce = arrayOf("code_challenge" to challenge, "code_challenge_method" to "S256")
        val good = redeemWith(code(session.accessToken, *pkce), verifier)
        assertEquals(HttpStatusCode.OK, good.status, good.bodyAsText())
        for (wrong in listOf(null, verifier.reversed(), "short")) {
            val refused = redeemWith(code(session.accessToken, *pkce), wrong)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertEquals("invalid_grant", refused.error())
        }
        // The plain method would let whoever sees the request redeem the code.
        val plain = Url(authorize(session.accessToken, "code_challenge" to verifier, "code_challenge_method" to "plain").body<RedirectView>().redirectTo)
        assertEquals("invalid_request", plain.parameters["error"])
        assertNull(plain.parameters["code"])
    }

    @Test
    fun aRequestTheServerRefusesIsAnsweredAtTheClientUnlessTheClientIsNotKnown() = oidcTest {
        val session = signIn()
        suspend fun refusal(vararg change: Pair<String, String?>): Url {
            val answer = authorize(session.accessToken, *change)
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            return Url(answer.body<RedirectView>().redirectTo).also {
                assertNull(it.parameters["code"])
                assertEquals("state-1", it.parameters["state"])
                assertTrue(it.toString().startsWith("$callback?"))
            }
        }
        assertEquals("unsupported_response_type", refusal("response_type" to "token").parameters["error"])
        assertEquals("unsupported_response_type", refusal("response_type" to null).parameters["error"])
        assertEquals("invalid_scope", refusal("scope" to "profile").parameters["error"])
        assertEquals("invalid_request", refusal("nonce" to "n".repeat(1025)).parameters["error"])

        // Nothing is sent to an address the server does not know.
        for (change in listOf("client_id" to "nobody", "client_id" to null, "redirect_uri" to "https://evil.example.org/cb", "redirect_uri" to "$callback/", "redirect_uri" to null)) {
            val answer = authorize(session.accessToken, change)
            assertEquals(HttpStatusCode.BadRequest, answer.status, change.toString())
            assertEquals(listOf(change.first), KpuiJson.decodeFromString(Problem.serializer(), answer.bodyAsText()).errors?.map { it.field })
        }
        // Nor to another client's address under this client's name, or the other way round.
        assertEquals(HttpStatusCode.BadRequest, authorize(session.accessToken, "client_id" to "other").status)
        assertEquals(HttpStatusCode.BadRequest, authorize(session.accessToken, "redirect_uri" to "https://other.example.org/cb").status)

        // Only a signed-in device stands for its person.
        assertEquals(HttpStatusCode.Unauthorized, authorize(null).status)
        val apiToken = client.post("/api/v1/tokens") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Backup","scopes":["sync:read","sync:write"],"expires_in_days":30,"password":"alice-password"}""")
        }.body<NewApiToken>().token
        assertEquals(HttpStatusCode.Forbidden, authorize(apiToken).status)
    }

    @Test
    fun aCodeIsGoodOnceForAMinuteAndOnlyForItsClient() = oidcTest {
        val session = signIn()

        // A wrong secret, an unknown client and no secret at all are the same answer.
        val code = code(session.accessToken)
        for ((id, value) in listOf("matrix" to "wrong-secret", "nobody" to secret, "matrix" to "")) {
            val refused = redeem(code, clientSecret = value, clientId = id)
            assertEquals(HttpStatusCode.Unauthorized, refused.status)
            assertEquals("invalid_client", refused.error())
            assertEquals("Basic realm=\"oidc\"", refused.headers[HttpHeaders.WWWAuthenticate])
        }
        // Another client, with its own right secret, learns nothing and uses nothing up.
        val foreign = redeem(code, clientSecret = "another-secret-of-another-client-123", clientId = "other", redirectUri = "https://other.example.org/cb")
        assertEquals("invalid_grant", foreign.error())
        // Another redirect URI than the request's.
        assertEquals("invalid_grant", redeem(code(session.accessToken), redirectUri = "$callback/").error())

        // The code still works for its client, once; the second attempt takes the token back.
        val tokens = redeem(code).body<TokenResponse>()
        assertEquals(HttpStatusCode.OK, client.get("/oidc/userinfo") { bearerAuth(tokens.accessToken) }.status)
        val replay = redeem(code)
        assertEquals(HttpStatusCode.BadRequest, replay.status)
        assertEquals("invalid_grant", replay.error())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/oidc/userinfo") { bearerAuth(tokens.accessToken) }.status)

        // After a minute a code is over.
        val late = code(session.accessToken)
        clock.advance(Duration.ofSeconds(61))
        assertEquals("invalid_grant", redeem(late).error())
        assertEquals("invalid_grant", redeem("no-such-code").error())

        val grant = client.submitForm("/oidc/token", parameters { append("grant_type", "refresh_token"); append("refresh_token", "x") }) { basicAuth("matrix", secret) }
        assertEquals("unsupported_grant_type", grant.error())
    }

    @Test
    fun aSignedOutDeviceAndAnErasedAccountStandForNobody() = oidcTest {
        val phone = signIn()
        val laptop = signIn(device = "Laptop")
        val code = code(laptop.accessToken)
        val tokens = redeem(code(laptop.accessToken)).body<TokenResponse>()

        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/devices/${laptop.device.id}") { bearerAuth(phone.accessToken) }.status)
        assertEquals("invalid_grant", redeem(code).error())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/oidc/userinfo") { bearerAuth(tokens.accessToken) }.status)

        val kept = redeem(code(phone.accessToken)).body<TokenResponse>()
        val erased = client.delete("/api/v1/account") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"alice-password"}""")
        }
        assertEquals(HttpStatusCode.NoContent, erased.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/oidc/userinfo") { bearerAuth(kept.accessToken) }.status)
    }

    @Test
    fun theRelyingPartyCanTakeItsTokenBack() = oidcTest {
        val session = signIn()
        suspend fun revoke(clientId: String?, clientSecret: String?, token: String?, bearer: String? = null) = client.submitForm(
            "/oidc/revoke",
            parameters {
                clientId?.let { append("client_id", it) }
                clientSecret?.let { append("client_secret", it) }
                token?.let { append("token", it) }
            },
        ) { bearer?.let { bearerAuth(it) } }
        suspend fun opens(token: String) = client.get("/oidc/userinfo") { bearerAuth(token) }.status == HttpStatusCode.OK
        val first = redeem(code(session.accessToken)).body<TokenResponse>().accessToken
        val second = redeem(code(session.accessToken)).body<TokenResponse>().accessToken

        // Not without the secret, and another client is told nothing and changes nothing.
        assertEquals("invalid_client", revoke("matrix", "wrong", first).error())
        assertEquals("invalid_client", revoke(null, null, null, bearer = first).error())
        assertEquals(HttpStatusCode.OK, revoke("other", other.secret, first).status)
        assertTrue(opens(first))

        assertEquals(HttpStatusCode.OK, revoke("matrix", secret, first).status)
        assertFalse(opens(first))
        assertTrue(opens(second), "the other token stays")
        assertEquals(HttpStatusCode.OK, revoke("matrix", secret, first).status, "a token that is over is no error")

        // As Tuwunel sends it, which wants to read JSON.
        val answer = revoke("matrix", secret, null, bearer = second)
        assertEquals("{}", answer.bodyAsText())
        assertFalse(opens(second))
        assertEquals("invalid_request", revoke("matrix", secret, null).error())
        // It takes back nothing of the API.
        assertEquals(HttpStatusCode.OK, revoke("matrix", secret, session.accessToken).status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/account") { bearerAuth(session.accessToken) }.status)
    }

    @Test
    fun theSigningKeyIsReplacedAfterItsLifetimeAndStaysListedForADay() = oidcTest {
        suspend fun kids() = client.get("/oidc/jwks").body<JsonObject>().getValue("keys").jsonArray.map { it.jsonObject.getValue("kid").jsonPrimitive.content }
        suspend fun signingKid(): String {
            val tokens = redeem(code(signIn().accessToken)).body<TokenResponse>()
            verified(tokens.idToken)
            return decode(tokens.idToken.substringBefore('.')).getValue("kid").jsonPrimitive.content
        }
        val first = signingKid()
        assertEquals(listOf(first), kids())
        assertEquals(first, signingKid(), "the key is kept")

        clock.advance(Duration.ofDays(90).plusHours(1))
        val second = signingKid()
        assertNotEquals(first, second)
        assertEquals(listOf(second, first), kids(), "the old key still verifies what it signed")

        clock.advance(Duration.ofDays(1))
        assertEquals(listOf(second), kids())
        services.retention.runOnce()
        val rows = db.read { connection -> connection.prepareStatement("SELECT COUNT(*) FROM oidc_keys").use { statement -> statement.executeQuery().use { it.next(); it.getInt(1) } } }
        assertEquals(1, rows)
        assertEquals(second, signingKid())
    }

    @Test
    fun theSettingsAreChecked() {
        assertFailsWith<IllegalArgumentException> { OidcConfig("https://kpui.example.org/", listOf(matrix)) }
        assertFailsWith<IllegalArgumentException> { OidcConfig("https://kpui.example.org/server", listOf(matrix)) }
        assertFailsWith<IllegalArgumentException> { OidcConfig("http://kpui.example.org", listOf(matrix)) }
        assertFailsWith<IllegalArgumentException> { OidcConfig(issuer, listOf(matrix, matrix)) }
        assertFailsWith<IllegalArgumentException> { OidcClient("matrix", "short", setOf(callback)) }
        assertFailsWith<IllegalArgumentException> { OidcClient("matrix", secret, emptySet()) }
        assertFailsWith<IllegalArgumentException> { OidcClient("matrix", secret, setOf("http://matrix.example.org/cb")) }
        assertFailsWith<IllegalArgumentException> { OidcClient("matrix", secret, setOf("$callback#fragment")) }
        assertFailsWith<IllegalArgumentException> { OidcClient("a client", secret, setOf(callback)) }
        // Hosts of the same network and localhost may speak plain HTTP.
        OidcConfig("http://server:8080", listOf(OidcClient("matrix", secret, setOf("http://matrix:8008/_tuwunel/sso/callback/matrix", "http://localhost:8008/cb"))))
        assertFalse(secret in matrix.toString(), "a client's secret stays out of logs")
    }
}
