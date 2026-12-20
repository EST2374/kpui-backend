package dev.kpui.backend.server

import com.sun.net.httpserver.HttpServer
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.push.PushConfig
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The server makes no outgoing request (docs/PRIVACY.md, rule 3; kpui#219, kpui#269): a whole
 * account's life, from the setup token to erasure, through every route and the retention job,
 * looks up no host name but the test database's. The one exception is the push endpoint a
 * device registered (B10): the server posts there, and nowhere else.
 */
class OutgoingConnectionsTest {
    private val allowed = setOf("localhost", "127.0.0.1", "::1")

    @Test
    fun anAccountsWholeLifeContactsNoOtherHost() = serverTest(pushConfig = PushConfig(allowedHosts = setOf("127.0.0.1"))) {
        val posted = AtomicInteger()
        val pushServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                posted.incrementAndGet()
                exchange.sendResponseHeaders(201, -1)
                exchange.close()
            }
            start()
        }
        // Any database connections are open before counting starts; their host is the test's.
        RecordingResolverProvider.lookups.clear()
        val setup = services.auth.renewSetupToken()!!
        val session = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"invite_token":"$setup","username":"alice","display_name":"Alice","password":"alice-password","device":{"name":"Phone","platform":"android"}}""")
        }.body<SessionView>()
        val token = session.accessToken
        // A second device of the account registers a push endpoint, on this machine.
        val phone = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"alice","password":"alice-password","device":{"name":"Tablet","platform":"android"}}""")
        }.body<SessionView>()
        assertEquals(
            HttpStatusCode.OK,
            client.put("/api/v1/devices/current/push") {
                bearerAuth(phone.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"endpoint":"http://127.0.0.1:${pushServer.address.port}/up1"}""")
            }.status,
        )
        client.post("/api/v1/sync/push") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(
                """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"${session.account.personalSpaceId}","collection":"tasks",
                   "id":"${UUID.randomUUID()}","op":"put","payload":{"title":"Call https://example.com","done":false,"reminders":["2026-01-16T08:00:00Z"]}}]}""",
            )
        }
        assertEquals(1, services.push.flush())
        assertEquals(1, posted.get(), "the one request the server makes: to the registered endpoint")
        pushServer.stop(0)
        for (path in listOf("/api/v1/account", "/api/v1/devices", "/api/v1/spaces", "/api/v1/sync/changes", "/api/v1/push/config", "/readyz")) {
            assertEquals(HttpStatusCode.OK, client.get(path) { bearerAuth(token) }.status, path)
        }
        val refreshed = client.post("/api/v1/auth/refresh") {
            contentType(ContentType.Application.Json)
            setBody("""{"refresh_token":"${session.refreshToken}"}""")
        }.body<SessionView>()
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/account/export") { bearerAuth(refreshed.accessToken) }.status)
        services.retention.runOnce()
        assertEquals(
            HttpStatusCode.NoContent,
            client.delete("/api/v1/account") {
                bearerAuth(refreshed.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"password":"alice-password"}""")
            }.status,
        )
        val others = RecordingResolverProvider.lookups.filter { it !in allowed }
        assertTrue(others.isEmpty(), "The server looked up other hosts: $others")
    }

    @Test
    fun theRecorderSeesLookups() {
        // Guards the test above: if the resolver were not installed, it would pass vacuously.
        runCatching { java.net.InetAddress.getByName("kpui-recorder-check.invalid") }
        assertTrue("kpui-recorder-check.invalid" in RecordingResolverProvider.lookups)
    }
}
