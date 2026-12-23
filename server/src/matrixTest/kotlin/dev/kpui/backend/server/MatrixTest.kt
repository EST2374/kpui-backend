package dev.kpui.backend.server

import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.chat.ChatConfig
import dev.kpui.backend.oidc.OidcClient
import dev.kpui.backend.oidc.OidcConfig
import dev.kpui.backend.testing.TestDatabases
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The real homeserver with the configuration that is deployed (`deploy/matrix/tuwunel.toml` and
 * the image of `deploy/compose.matrix.yaml`), and this server beside it: people sign in there
 * with their accounts here, talk to each other, and are erased there with their accounts. Not
 * part of `verify`, since it needs Docker and pulls an image: `./gradlew :server:matrixTest`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MatrixTest {
    private val secret = "a-secret-of-the-homeserver-0123456789"
    private val token = "as-token-as-token-as-token-as-token"
    private val port = ServerSocket(0).use { it.localPort }
    private val db = TestDatabases.open()
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    /** The deployed image, so that raising its version there is what this test tests. */
    private val image = File(System.getProperty("kpui.deploy"), "compose.matrix.yaml").readLines()
        .first { "image: jevolk/tuwunel" in it }.substringAfter("image: ").trim()

    private val homeserver: GenericContainer<*> = GenericContainer(image)
        .withCopyFileToContainer(MountableFile.forHostPath(File(System.getProperty("kpui.deploy"), "matrix/tuwunel.toml").path), "/etc/tuwunel.toml")
        .withExtraHost("kpui", "host-gateway")
        .withEnv(
            mapOf(
                "TUWUNEL_CONFIG" to "/etc/tuwunel.toml",
                "TUWUNEL_SERVER_NAME" to "example.org",
                "TUWUNEL_IDENTITY_PROVIDER__0__BRAND" to "kpui",
                "TUWUNEL_IDENTITY_PROVIDER__0__CLIENT_ID" to "matrix",
                "TUWUNEL_IDENTITY_PROVIDER__0__CLIENT_SECRET" to secret,
                "TUWUNEL_IDENTITY_PROVIDER__0__ISSUER_URL" to "http://kpui:$port",
                "TUWUNEL_IDENTITY_PROVIDER__0__CALLBACK_URL" to CALLBACK,
                "TUWUNEL_IDENTITY_PROVIDER__0__TRUSTED" to "false",
                "TUWUNEL_IDENTITY_PROVIDER__0__UNIQUE_ID_FALLBACKS" to "false",
                "TUWUNEL_APPSERVICE__KPUI__AS_TOKEN" to token,
                "TUWUNEL_APPSERVICE__KPUI__HS_TOKEN" to "hs-token-hs-token-hs-token-hs-token",
                "TUWUNEL_APPSERVICE__KPUI__SENDER_LOCALPART" to "_kpui-backend",
                // As behind Caddy: apps come with this header, kpui-backend comes without.
                "TUWUNEL_HTTP__IP_SOURCE" to "rightmost_x_forwarded_for",
            ),
        )
        .withExposedPorts(8008)
        .waitingFor(Wait.forHttp("/_matrix/client/versions").forPort(8008))

    private lateinit var services: Services
    private val server by lazy { embeddedServer(Netty, port = port, host = "0.0.0.0") { kpuiModule(services) } }
    private val matrix by lazy { "http://localhost:${homeserver.getMappedPort(8008)}" }

    @BeforeAll
    fun start() {
        homeserver.start()
        services = Services(
            db, passwords = Passwords.forTests(),
            oidcConfig = OidcConfig("http://kpui:$port", listOf(OidcClient("matrix", secret, setOf(CALLBACK)))),
            chatConfig = ChatConfig(matrix, matrix, "example.org", token, "matrix"),
        )
        server.start(wait = false)
    }

    @AfterAll
    fun stop() {
        server.stop(0, 1000)
        homeserver.stop()
        db.close()
    }

    private class Answer(val status: Int, val headers: java.net.http.HttpHeaders, val text: String) {
        val json: JsonObject get() = KpuiJson.parseToJsonElement(text).jsonObject
        fun field(name: String): String = json.getValue(name).jsonPrimitive.content
    }

    private fun request(method: String, url: String, token: String? = null, body: String? = null, cookie: String? = null): Answer {
        val request = HttpRequest.newBuilder(URI(url))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
            .header("Content-Type", "application/json").header("X-Forwarded-For", "192.0.2.7")
        token?.let { request.header("Authorization", "Bearer $it") }
        cookie?.let { request.header("Cookie", it) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return Answer(response.statusCode(), response.headers(), response.body())
    }

    private fun Answer.ok(): Answer = also { assertEquals(200, it.status, it.text) }
    private fun Answer.location(): String = headers.firstValue("Location").orElseThrow { AssertionError("no redirect: $status $text") }
    private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
    private fun query(url: String, name: String) =
        URI(url).rawQuery.split('&').first { it.startsWith("$name=") }.substringAfter('=').let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }

    /** An account here and a device of it: its access token. */
    private fun account(username: String): String {
        runBlocking { if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username.replaceFirstChar(Char::uppercase), "$username-password", Roles.MEMBER) }
        return request("POST", "http://localhost:$port/api/v1/auth/login", body = """{"username":"$username","password":"$username-password","device":{"name":"Phone","platform":"android"}}""").ok().field("access_token")
    }

    /** What the chat app does with the device's token: the homeserver's answer to the login (contract, tag `oidc`). */
    private fun login(kpuiToken: String): Answer {
        val config = request("GET", "http://localhost:$port/api/v1/chat/config", kpuiToken).ok()
        val start = request(
            "GET", config.field("homeserver") + "/_matrix/client/v3/login/sso/redirect/${config.field("identity_provider")}?redirectUrl=${encode(config.field("redirect_url"))}",
        )
        val cookie = start.headers.firstValue("Set-Cookie").orElseThrow().substringBefore(';')
        // `kpui` is this machine to the homeserver only; an app would follow the address as it is.
        val authorize = request("GET", start.location().replace("http://kpui:", "http://localhost:"), kpuiToken).ok()
        val end = request("GET", authorize.field("redirect_to").replace("http://matrix:8008", matrix), cookie = cookie)
        // A name the homeserver refuses is refused here.
        if (end.status !in 300..399) return end
        assertTrue(end.location().startsWith(config.field("redirect_url") + "?"), end.location())
        return request("POST", "$matrix/_matrix/client/v3/login", body = """{"type":"m.login.token","token":"${query(end.location(), "loginToken")}"}""")
    }

    private fun client(method: String, path: String, token: String, body: String? = null) = request(method, "$matrix/_matrix/client/v3$path", token, body)

    /** A new encrypted conversation of the user with [token], with [invited] in it. */
    private fun room(token: String, vararg invited: String): String =
        client("POST", "/createRoom", token, """{"preset":"trusted_private_chat","invite":[${invited.joinToString { "\"$it\"" }}]}""").ok().field("room_id")

    private fun say(token: String, room: String, text: String) =
        client("PUT", "/rooms/${encode(room)}/send/m.room.message/${UUID.randomUUID()}", token, """{"msgtype":"m.text","body":"$text"}""").ok()

    private fun heard(token: String, room: String): List<String> =
        client("GET", "/rooms/${encode(room)}/messages?dir=b&limit=50", token).ok().json.getValue("chunk").jsonArray.map { it.jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "m.room.message" }
            .mapNotNull { it.getValue("content").jsonObject["body"]?.jsonPrimitive?.content }

    private fun admin(method: String, path: String) = request(method, "$matrix/_synapse/admin$path", token)

    @Test
    fun twoAccountsTalkAndAnErasedOneIsErasedThereToo() {
        val annasDevice = account("anna")
        val anna = login(annasDevice).ok()
        val ben = login(account("ben")).ok()
        assertEquals("@anna:example.org", anna.field("user_id"))
        assertEquals("@ben:example.org", ben.field("user_id"))
        val (annasToken, bensToken) = anna.field("access_token") to ben.field("access_token")
        assertEquals("Anna", client("GET", "/profile/${encode("@anna:example.org")}", bensToken).ok().field("displayname"))

        val room = room(annasToken, "@ben:example.org")
        client("POST", "/rooms/${encode(room)}/join", bensToken, "{}").ok()
        say(annasToken, room, "Hello Ben")
        assertEquals(listOf("Hello Ben"), heard(bensToken, room))
        // Encrypted, though nobody asked for it.
        assertEquals("m.megolm.v1.aes-sha2", client("GET", "/rooms/${encode(room)}/state/m.room.encryption", bensToken).ok().field("algorithm"))
        val alone = room(annasToken)
        val picture = http.send(
            HttpRequest.newBuilder(URI("$matrix/_matrix/media/v3/upload?filename=a.png")).header("Authorization", "Bearer $annasToken").header("X-Forwarded-For", "192.0.2.7")
                .header("Content-Type", "image/png").POST(HttpRequest.BodyPublishers.ofString("not really a picture")).build(),
            HttpResponse.BodyHandlers.ofString(),
        ).let { Answer(it.statusCode(), it.headers(), it.body()) }.ok().field("content_uri").removePrefix("mxc://")
        val download = "$matrix/_matrix/client/v1/media/download/$picture"
        request("GET", download, bensToken).ok()

        assertEquals(204, request("DELETE", "http://localhost:$port/api/v1/account", annasDevice, """{"password":"anna-password"}""").status)
        assertEquals(1, runBlocking { services.chat.eraseGone() })

        assertEquals(401, client("GET", "/account/whoami", annasToken).status, "her Matrix devices are signed out")
        val user = admin("GET", "/v2/users/${encode("@anna:example.org")}").ok()
        assertEquals("true", user.field("deactivated"))
        assertEquals("true", user.field("erased"))
        assertEquals(404, request("GET", download, bensToken).status, "her files are deleted")
        assertEquals(404, admin("GET", "/v1/rooms/${encode(alone)}").status, "a room without anybody is deleted")
        // What she wrote to Ben is his too (docs/PRIVACY.md).
        assertEquals(listOf("Hello Ben"), heard(bensToken, room))
        say(bensToken, room, "Bye")
        // Again is no failure: the job may have been stopped before it wrote down that it was done.
        runBlocking { db.write { it.createStatement().use { statement -> statement.executeUpdate("UPDATE chat_names SET erased_at = NULL WHERE localpart = 'anna'") } } }
        assertEquals(1, runBlocking { services.chat.eraseGone() })

        // The username is free again, and the next Anna is somebody else at the homeserver.
        val next = login(account("anna")).ok()
        assertEquals("@anna-2:example.org", next.field("user_id"))
        assertTrue(client("GET", "/joined_rooms", next.field("access_token")).ok().json.getValue("joined_rooms").jsonArray.isEmpty())
    }

    @Test
    fun nobodyElseGetsInAndNobodyIsAnAdmin() {
        val carla = login(account("carla")).ok().field("access_token")
        assertEquals(403, request("GET", "$matrix/_synapse/admin/v2/users/${encode("@carla:example.org")}", carla).status)
        assertEquals(403, client("POST", "/join/${encode("#matrix:matrix.org")}", carla, "{}").status, "no federation")
        assertTrue(request("GET", "$matrix/_matrix/federation/v1/version").status in setOf(403, 404))

        val registered = request("POST", "$matrix/_matrix/client/v3/register", body = """{"username":"eve","password":"eve-password","auth":{"type":"m.login.dummy"}}""")
        assertEquals(403, registered.status, registered.text)
        val flows = request("GET", "$matrix/_matrix/client/v3/login").ok().json.getValue("flows").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content }
        assertFalse("m.login.password" in flows, flows.toString())
        assertNotNull(flows.singleOrNull { it == "m.login.sso" }, flows.toString())
        val warnings = homeserver.logs.lines().filter { " ERROR " in it }
        assertEquals(emptyList(), warnings, "the homeserver logs no errors")
    }

    private companion object {
        const val CALLBACK = "http://matrix:8008/_tuwunel/sso/callback/matrix"
    }
}
