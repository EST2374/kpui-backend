package dev.kpui.backend.server

import dev.kpui.backend.auth.SessionView
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The server makes no outgoing request (docs/PRIVACY.md, rule 3; kpui#219, kpui#269): a whole
 * account's life, from the setup token to erasure, through every route and the retention job,
 * looks up no host name but the test database's. Push endpoints (B10) will be the one exception.
 */
class OutgoingConnectionsTest {
    private val allowed = setOf("localhost", "127.0.0.1", "::1")

    @Test
    fun anAccountsWholeLifeContactsNoOtherHost() = serverTest {
        // Any database connections are open before counting starts; their host is the test's.
        RecordingResolverProvider.lookups.clear()
        val setup = services.auth.renewSetupToken()!!
        val session = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"invite_token":"$setup","username":"alice","display_name":"Alice","password":"alice-password","device":{"name":"Phone","platform":"android"}}""")
        }.body<SessionView>()
        val token = session.accessToken
        client.post("/api/v1/sync/push") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(
                """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"${session.account.personalSpaceId}","collection":"tasks",
                   "id":"${UUID.randomUUID()}","op":"put","payload":{"title":"Call https://example.com","done":false,"reminders":["2026-01-16T08:00:00Z"]}}]}""",
            )
        }
        for (path in listOf("/api/v1/account", "/api/v1/devices", "/api/v1/spaces", "/api/v1/sync/changes", "/readyz")) {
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
