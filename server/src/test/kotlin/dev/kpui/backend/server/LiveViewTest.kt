package dev.kpui.backend.server

import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.testing.Contract
import io.ktor.client.call.body
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The live view: who may watch, what is shown of whom, and the page. */
class LiveViewTest {
    private fun liveTest(block: suspend ServerTest.() -> Unit) = serverTest(liveView = true, eventsHeartbeat = 200.milliseconds, block = block)

    /** Signs in without a request, so that the tests' own requests are the only ones. */
    private suspend fun ServerTest.signIn(username: String, device: String, role: String = "admin"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", role)
        return services.auth.login(username, "$username-password", DeviceInfo(device, "linux"))
    }

    private suspend fun ServerTest.get(path: String, session: SessionView?): HttpResponse =
        client.get(path) { session?.let { bearerAuth(it.accessToken) } }

    /** The first [count] requests that the stream tells [session] of. */
    private suspend fun ServerTest.requests(session: SessionView, count: Int, meanwhile: suspend () -> Unit = {}): List<RequestSummary> {
        val seen = mutableListOf<RequestSummary>()
        withTimeout(10.seconds) {
            builder.createClient { install(SSE) }.sse("/api/v1/server/requests", request = { bearerAuth(session.accessToken) }) {
                meanwhile()
                incoming.mapNotNull { it.data }.take(count).toList(mutableListOf()).forEach { data ->
                    assertEquals(emptyList(), Contract.problemsWithSchema("RequestSummary", data))
                    seen += KpuiJson.decodeFromString(RequestSummary.serializer(), data)
                }
            }
        }
        return seen
    }

    @Test
    fun anAdminSeesEarlierRequestsAndNewOnesAsTheyCome() = liveTest {
        val laptop = signIn("alice", "Laptop")
        val phone = signIn("alice", "Phone")
        get("/api/v1/spaces/${phone.account.personalSpaceId}/members", phone)
        val seen = requests(laptop, 2) { get("/healthz", null) }
        assertEquals(listOf("/api/v1/spaces/{space_id}/members", "/healthz"), seen.map { it.route })
        assertEquals(listOf("own", "nobody"), seen.map { it.from })
        assertEquals(listOf(phone.device.id, null), seen.map { it.deviceId })
        assertEquals(listOf(200, 200), seen.map { it.status })
        assertEquals(clock.instant().toString(), seen.first().at)
    }

    @Test
    fun anotherAccountsRequestsAreShownWithoutTheirDevice() = liveTest {
        val alice = signIn("alice", "Laptop")
        val bob = signIn("bob", "Phone", role = "member")
        get("/api/v1/devices", bob)
        val request = requests(alice, 1).single()
        assertEquals("other", request.from)
        assertNull(request.deviceId)
    }

    @Test
    fun nothingFromAUrlOrARefusedTokenIsShown() = liveTest {
        val alice = signIn("alice", "Laptop")
        plainClient.get("/api/v1/secret-path?token=secret-sync-token")
        client.get("/api/v1/devices?cursor=secret-cursor") { bearerAuth("secret-token") }
        val seen = requests(alice, 2)
        assertEquals(listOf("unmatched", "/api/v1/devices"), seen.map { it.route })
        assertEquals(listOf(404, 401), seen.map { it.status })
        assertFalse("secret" in seen.toString(), seen.toString())
        assertEquals(setOf("nobody"), seen.map { it.from }.toSet())
    }

    @Test
    fun onlyTheLastRequestsAreKept() = liveTest {
        val alice = signIn("alice", "Laptop")
        get("/api/v1/account", null)
        repeat(LiveView.KEPT) { get("/healthz", null) }
        assertEquals(setOf("/healthz"), requests(alice, LiveView.KEPT).map { it.route }.toSet())
    }

    @Test
    fun theStreamEndsWhenTheDeviceIsSignedOut() = liveTest {
        val alice = signIn("alice", "Laptop")
        get("/healthz", null)
        withTimeout(10.seconds) {
            builder.createClient { install(SSE) }.sse("/api/v1/server/requests", request = { bearerAuth(alice.accessToken) }) {
                incoming.first()
                services.auth.logout(services.auth.authenticate(alice.accessToken))
                incoming.collect { }
            }
        }
    }

    @Test
    fun theStatusNamesTheAdminsConnectedDevicesAndCountsTheOthers() = liveTest {
        val alice = signIn("alice", "Laptop")
        val phone = signIn("alice", "Phone")
        val bob = signIn("bob", "Phone", role = "member")
        val quiet = get("/api/v1/server/status", alice).body<ServerStatus>()
        assertEquals(clock.instant().toString(), quiet.startedAt)
        assertEquals(db.dialect.name.lowercase(), quiet.database)
        assertTrue(quiet.databaseBytes > 0 && quiet.memoryBytes > 0, quiet.toString())
        assertEquals(2, quiet.accounts)
        assertEquals(emptyList(), quiet.connectedDevices)
        assertEquals(0, quiet.connectedOthers)

        val events = builder.createClient { install(SSE) }
        withTimeout(10.seconds) {
            val streams = listOf(phone, bob).map { session ->
                launch { events.sse("/api/v1/events", request = { bearerAuth(session.accessToken) }) { incoming.collect { } } }
            }
            while (services.sync.openStreams().size < 2) delay(20)
            val busy = get("/api/v1/server/status", alice).body<ServerStatus>()
            assertEquals(listOf(phone.device.id), busy.connectedDevices)
            assertEquals(1, busy.connectedOthers)
            streams.forEach { it.cancel() }
        }
    }

    /** The page waits for the answer to begin before it pulls; a silent stream left it empty. */
    @Test
    fun bothStreamsSpeakAsSoonAsTheyOpen() = serverTest(liveView = true, eventsHeartbeat = 60.seconds) {
        val alice = signIn("alice", "Laptop")
        val events = builder.createClient { install(SSE) }
        for (path in listOf("/api/v1/events", "/api/v1/server/requests")) withTimeout(10.seconds) {
            events.sse(path, showCommentEvents = true, request = { bearerAuth(alice.accessToken) }) {
                assertEquals("keep-alive", incoming.first().comments)
            }
        }
    }

    @Test
    fun onlyAnAdminsDeviceMayWatch() = liveTest {
        val alice = signIn("alice", "Laptop")
        val bob = signIn("bob", "Phone", role = "member")
        val token = client.post("/api/v1/tokens") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Script","scopes":["sync:read"],"expires_in_days":30,"password":"alice-password"}""")
        }.let { """"token":"([^"]+)"""".toRegex().find(it.bodyAsText()) }
        for (path in listOf("/api/v1/server/status", "/api/v1/server/requests")) {
            assertEquals(HttpStatusCode.Unauthorized, get(path, null).status)
            val member = get(path, bob)
            assertEquals(HttpStatusCode.Forbidden, member.status)
            assertContains(member.bodyAsText(), "auth.admin_required")
            val script = client.get(path) { bearerAuth(assertNotNull(token).groupValues[1]) }
            assertEquals(HttpStatusCode.Forbidden, script.status)
            assertContains(script.bodyAsText(), "auth.scope_missing")
        }
    }

    @Test
    fun withoutTheSettingThereIsNothingToSee() = serverTest {
        val alice = signIn("alice", "Laptop")
        assertNull(services.live)
        assertEquals(HttpStatusCode.NotFound, get("/api/v1/server/status", alice).status)
        assertEquals(HttpStatusCode.NotFound, get("/api/v1/server/requests", alice).status)
        assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/server/backups") { bearerAuth(alice.accessToken) }.status)
        assertEquals(HttpStatusCode.NotFound, plainClient.get("/live").status)
    }

    @Test
    fun thePageRunsOnlyItsOwnFiles() = liveTest {
        val page = plainClient.get("/live")
        assertEquals("text/html; charset=UTF-8", page.headers[HttpHeaders.ContentType])
        val policy = assertNotNull(page.headers["Content-Security-Policy"])
        assertContains(policy, "default-src 'none'")
        assertContains(policy, "frame-ancestors 'none'")
        assertFalse("unsafe" in policy, policy)

        // Everything the page loads is served here, and it names nothing on another server.
        val html = page.bodyAsText()
        val files = """(?:src|href)="([^"]+)"""".toRegex().findAll(html).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("/live/icon.svg", "/live/live.css", "/live/live.js"), files)
        for (file in files) {
            val response = plainClient.get(file)
            assertEquals(HttpStatusCode.OK, response.status, file)
            val text = response.bodyAsText().replace("http://www.w3.org/2000/svg", "")
            assertFalse("http://" in text || "https://" in text, file)
        }
        // What people wrote must never be read as HTML; neither may an inline handler be needed.
        val script = plainClient.get("/live/live.js").bodyAsText()
        for (risky in listOf("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(")) assertFalse(risky in script, risky)
        assertFalse(""" (on[a-z]+|style)=""".toRegex().containsMatchIn(html))
    }

    /** Every path the page asks for is in the contract, so that a renamed route is noticed here. */
    @Test
    fun thePageUsesRoutesOfTheContract() = liveTest {
        val script = plainClient.get("/live/live.js").bodyAsText()
        // An id in a path is `${...}` there and `{...}` in the contract.
        val ids = """\$?\{[^}]*\}""".toRegex()
        val paths = """["`](/api/v1/(?:[a-z/]|(?<=/)\$\{[^}]*\})+)""".toRegex().findAll(script).map { it.groupValues[1].replace(ids, "{}") }.toSet()
        assertTrue(paths.size > 5, paths.toString())
        assertEquals(emptyList(), paths.filter { path -> Contract.operations.none { it.path.replace(ids, "{}") == path } })
        val named = """"([A-Z]+) (/[^"]+)":""".toRegex().findAll(script).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals(emptyList(), named.filter { (method, path) -> Contract.operations.none { it.method == method && it.path == path } })
    }
}
