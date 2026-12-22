package dev.kpui.backend.server

import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.chat.ChatCodes
import dev.kpui.backend.chat.ChatConfig
import dev.kpui.backend.chat.ChatConfigView
import dev.kpui.backend.chat.Erasure
import dev.kpui.backend.chat.Homeserver
import dev.kpui.backend.core.Problem
import dev.kpui.backend.db.queryList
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
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parameters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Matrix homeserver beside the server (B15), played by a fake: the names accounts have there
 * and their erasure. `MatrixTest` (`./gradlew :server:matrixTest`) does the same with a real one.
 */
class ChatTest {
    private val callback = "http://matrix:8008/_tuwunel/sso/callback/matrix"
    private val secret = "a-secret-of-the-homeserver-0123456789"
    private val oidc = OidcConfig("https://kpui.example.org", listOf(OidcClient("matrix", secret, setOf(callback))))
    private val chat = ChatConfig("https://matrix.example.org", "http://matrix:8008", "example.org", "as-token-as-token-as-token-as-token", "matrix")

    /** Notes whom it was asked to erase and answers [answer]. */
    private class FakeHomeserver(var answer: Erasure = Erasure.DONE) : Homeserver {
        val asked = mutableListOf<String>()
        override suspend fun erase(userId: String): Erasure = answer.also { asked += userId }
    }

    private fun chatTest(homeserver: Homeserver = FakeHomeserver(), block: suspend ServerTest.() -> Unit) =
        serverTest(oidcConfig = oidc, chatConfig = chat, homeserver = homeserver, block = block)

    private suspend fun ServerTest.signIn(username: String): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    /** The name the homeserver is told when [session]'s person signs in there. */
    private suspend fun ServerTest.matrixName(session: SessionView): String {
        val redirect = client.get("/oidc/authorize") {
            bearerAuth(session.accessToken)
            mapOf("response_type" to "code", "client_id" to "matrix", "redirect_uri" to callback, "scope" to "openid").forEach { (name, value) -> parameter(name, value) }
        }.body<RedirectView>().redirectTo
        val tokens = client.submitForm(
            "/oidc/token",
            parameters {
                append("grant_type", "authorization_code")
                append("code", Url(redirect).parameters["code"]!!)
                append("redirect_uri", callback)
            },
        ) { basicAuth("matrix", secret) }.body<TokenResponse>()
        val claims = client.get("/oidc/userinfo") { bearerAuth(tokens.accessToken) }.body<JsonObject>()
        return claims.getValue("preferred_username").jsonPrimitive.content
    }

    private suspend fun ServerTest.erase(session: SessionView, username: String) {
        val answer = client.delete("/api/v1/account") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"$username-password"}""")
        }
        assertEquals(HttpStatusCode.NoContent, answer.status)
    }

    /** The names given so far that still wait for the homeserver. */
    private suspend fun ServerTest.pending(): List<String> = db.read { connection ->
        connection.queryList("SELECT localpart FROM chat_names WHERE account_id IS NULL AND erased_at IS NULL ORDER BY localpart") { it.getString(1) }
    }

    @Test
    fun theAppIsToldWhereTheHomeserverIs() = chatTest {
        val session = signIn("alice")
        val config = client.get("/api/v1/chat/config") { bearerAuth(session.accessToken) }
        assertEquals(ChatConfigView("https://matrix.example.org", "example.org", "matrix", "dev.kpui.chat:/signed-in"), config.body<ChatConfigView>())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/chat/config").status)
    }

    @Test
    fun aServerWithoutAHomeserverHasNoChat() = serverTest(oidcConfig = oidc) {
        val session = signIn("alice")
        val answer = client.get("/api/v1/chat/config") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.NotFound, answer.status)
        assertEquals(ChatCodes.UNAVAILABLE, KpuiJson.decodeFromString(Problem.serializer(), answer.bodyAsText()).code)
        // Another relying party gets the username, and nothing is written down.
        assertEquals("alice", matrixName(session))
        erase(session, "alice")
        assertEquals(emptyList(), pending())
        assertEquals(0, services.chat.eraseGone())
    }

    @Test
    fun aNameIsKeptAndNeverPassesToAnotherPerson() = chatTest {
        val first = signIn("alice")
        assertEquals("alice", matrixName(first))
        assertEquals("alice", matrixName(signIn("alice")), "from every device")
        erase(first, "alice")

        // Someone else takes the username: a new Matrix user, not the earlier one.
        val second = signIn("alice")
        assertEquals("alice-2", matrixName(second))
        assertEquals("alice-2", matrixName(second))
        erase(second, "alice")
        // Another account's real name is no obstacle either.
        assertEquals("alice-3", matrixName(signIn("alice-3")))
        assertEquals("alice-4", matrixName(signIn("alice")))
    }

    @Test
    fun signingInOnTwoDevicesAtOnceGivesOneName() = chatTest {
        val id = UUID.fromString(signIn("alice").account.id)
        val names = coroutineScope { List(8) { async { services.chat.nameOf(id, "alice") } }.awaitAll() }
        assertEquals(List(8) { "alice" }, names)
        assertNull(services.chat.nameOf(UUID.randomUUID(), "nobody"), "an account that is gone gets no name")
    }

    @Test
    fun anErasedAccountIsErasedAtTheHomeserverOnceThatAnswers() {
        val homeserver = FakeHomeserver(Erasure.FAILED)
        chatTest(homeserver) {
            val alice = signIn("alice")
            matrixName(alice)
            matrixName(signIn("bob"))
            assertEquals(0, services.chat.eraseGone())
            assertEquals(emptyList(), homeserver.asked, "nobody is gone")

            // The homeserver is down: the account is erased here all the same.
            erase(alice, "alice")
            assertEquals(0, services.chat.eraseGone())
            assertEquals(listOf("alice"), pending())

            homeserver.answer = Erasure.DONE
            assertEquals(1, services.chat.eraseGone())
            assertEquals(listOf("@alice:example.org", "@alice:example.org"), homeserver.asked)
            assertEquals(emptyList(), pending())
            assertEquals(0, services.chat.eraseGone(), "done once")
        }
    }

    @Test
    fun aUserTheHomeserverDoesNotKnowMayStillAppearForAWhile() {
        val homeserver = FakeHomeserver(Erasure.UNKNOWN)
        chatTest(homeserver) {
            val alice = signIn("alice")
            matrixName(alice)
            erase(alice, "alice")
            assertEquals(0, services.chat.eraseGone())
            assertEquals(listOf("alice"), pending())
            clock.advance(Duration.ofMinutes(11))
            assertEquals(1, services.chat.eraseGone())
            assertEquals(emptyList(), pending())
        }
    }

    @Test
    fun theJobRunsAsSoonAsAnAccountIsErased() {
        val asked = CompletableDeferred<String>()
        chatTest({ userId -> Erasure.DONE.also { asked.complete(userId) } }) {
            val alice = signIn("alice")
            matrixName(alice)
            coroutineScope {
                val job = services.chat.start(this)!!
                erase(alice, "alice")
                // Its next round is ten minutes away.
                assertEquals("@alice:example.org", withTimeout(10_000) { asked.await() })
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun theExportNamesTheMatrixId() = chatTest {
        suspend fun files(session: SessionView): Map<String, String> = buildMap {
            ZipInputStream(ByteArrayInputStream(client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }.bodyAsBytes())).use { zip ->
                while (true) put((zip.nextEntry ?: break).name, zip.readBytes().decodeToString())
            }
        }
        val alice = signIn("alice")
        assertTrue("chat.json" !in files(alice), "never signed in at the homeserver")
        matrixName(alice)
        val export = KpuiJson.parseToJsonElement(files(alice).getValue("chat.json")).jsonObject
        assertEquals("@alice:example.org", export.getValue("user_id").jsonPrimitive.content)
        assertEquals("https://matrix.example.org", export.getValue("homeserver").jsonPrimitive.content)
    }
}
