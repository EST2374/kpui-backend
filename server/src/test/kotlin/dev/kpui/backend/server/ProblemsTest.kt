package dev.kpui.backend.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.testing.TestDatabases
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProblemsTest {
    private suspend fun HttpResponse.problem(): Problem {
        assertEquals("application/problem+json", headers[HttpHeaders.ContentType]?.substringBefore(';'))
        return KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())
    }

    @Test
    fun anUnknownRouteIsAProblem() = serverTest {
        val response = plainClient.get("/api/v1/nowhere")
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals(ProblemCodes.NOT_FOUND, response.problem().code)
    }

    @Test
    fun aWrongMethodIsAProblem() = serverTest {
        val response = plainClient.delete("/healthz")
        assertEquals(response.status.value, response.problem().status)
        assertEquals(
            if (response.status == HttpStatusCode.MethodNotAllowed) ProblemCodes.METHOD_NOT_ALLOWED else ProblemCodes.NOT_FOUND,
            response.problem().code,
        )
    }

    @Test
    fun aBodyTheRouteDoesNotReadIsTheCallersMistake() = serverTest {
        val login = """{"email":"a@example.org","password":"x"}"""
        val asked = listOf(
            plainClient.post("/api/v1/auth/login"),
            plainClient.post("/api/v1/auth/login") { setBody(login) },
            plainClient.post("/api/v1/auth/login") { contentType(ContentType.Text.Plain); setBody(login) },
            plainClient.post("/api/v1/auth/login") { contentType(ContentType.Application.FormUrlEncoded); setBody("email=a") },
            plainClient.post("/api/v1/auth/register"),
            plainClient.post("/api/v1/feedback") { contentType(ContentType.Text.Plain); setBody("hello") },
            plainClient.post("/oidc/token"),
        )
        for (response in asked) {
            assertEquals(HttpStatusCode.BadRequest, response.status, "${response.call.request.url}")
            assertEquals(ProblemCodes.REQUEST_INVALID, response.problem().code)
        }
        // A body that is too large is still told apart.
        val large = plainClient.post("/api/v1/auth/login") { contentType(ContentType.Application.Json); setBody("\"" + "a".repeat(200_000) + "\"") }
        assertEquals(HttpStatusCode.PayloadTooLarge, large.status)
    }

    /** PostgreSQL stores no such text, and SQLite would: both refuse it before the database sees it. */
    @Test
    fun aTextWithANulCharacterIsRefused() = serverTest {
        val nul = """a\u0000b"""
        val device = """{"name":"Phone","platform":"android"}"""
        val unnamed = """{"name":"$nul","platform":"android"}"""
        suspend fun refuses(field: String, response: HttpResponse) {
            assertEquals(HttpStatusCode.BadRequest, response.status, field)
            val problem = response.problem()
            assertEquals(ProblemCodes.REQUEST_INVALID, problem.code)
            assertEquals(listOf(field), problem.errors?.map { it.field })
        }

        // Without signing in.
        suspend fun post(path: String, body: String, token: String? = null) = client.post("/api/v1$path") {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        refuses("username", post("/auth/login", """{"username":"$nul","password":"a-password","device":$device}"""))
        refuses("device.name", post("/auth/login", """{"username":"alice","password":"a-password","device":$unnamed}"""))
        refuses("display_name", post("/auth/register", """{"invite_token":"x","username":"eve","display_name":"$nul","password":"long-enough-password","device":$device}"""))
        refuses("device.name", post("/auth/link", """{"code":"x","device":$unnamed}"""))

        // And with it.
        services.auth.createAccount("alice", "Alice", "alice-password", "member")
        val session = services.auth.login("alice", "alice-password", DeviceInfo("Phone", "android"))
        val (token, space) = session.accessToken to session.account.personalSpaceId
        refuses("name", post("/spaces", """{"name":"$nul"}""", token))
        refuses("name", post("/tokens", """{"name":"$nul","scopes":["sync:read"],"expires_in_days":1,"password":"alice-password"}""", token))
        val renamed = client.patch("/api/v1/devices/${session.device.id}") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"$nul"}""")
        }
        refuses("name", renamed)
        val mutation = """{"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"notes","id":"${UUID.randomUUID()}","op":"put","payload_format":"e2ee-v1","key_id":"$nul","payload":"eA"}"""
        refuses("mutations[0].key_id", post("/sync/push", """{"mutations":[$mutation]}""", token))
        assertEquals(HttpStatusCode.NotFound, post("/spaces/$space/keys/a%00b/envelopes", """{"envelopes":[]}""", token).status, "no key has such an id")

        // Inside of a payload, which is stored as JSON, it is content like any other.
        val note = """{"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"notes","id":"${UUID.randomUUID()}","op":"put","payload":{"title":"$nul","body":""}}"""
        assertTrue("\"applied\"" in post("/sync/push", """{"mutations":[$note]}""", token).bodyAsText())
    }

    @Test
    fun aFailureAnswersWithoutItsInternals() {
        TestDatabases.open().use { db ->
            testApplication {
                application {
                    kpuiModule(Services(db))
                    routing { get("/test/failure") { error("SELECT secret FROM somewhere") } }
                }
                val response = client.get("/test/failure")
                assertEquals(HttpStatusCode.InternalServerError, response.status)
                val text = response.bodyAsText()
                assertFalse("secret" in text, text)
                assertEquals(ProblemCodes.INTERNAL, KpuiJson.decodeFromString(Problem.serializer(), text).code)
            }
        }
    }

    /** A phone does this whenever its app is closed: the event stream just ends, in the middle. */
    @Test
    fun aClientThatGoesAwayIsNoFailure() {
        val problems = LoggerFactory.getLogger("dev.kpui.backend.server.Problems") as Logger
        val requests = LoggerFactory.getLogger("dev.kpui.backend.requests") as Logger
        val logged = Collections.synchronizedList(ArrayList<ILoggingEvent>())
        val appender = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) { logged += event }
        }.apply { start() }
        listOf(problems, requests).forEach { it.addAppender(appender) }
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        try {
            TestDatabases.open().use { db ->
                val services = Services(db, passwords = Passwords.forTests())
                val token = runBlocking {
                    services.auth.createAccount("alice", "Alice", "alice-password", "member")
                    services.auth.login("alice", "alice-password", DeviceInfo("Phone", "android")).accessToken
                }
                val server = httpServer(services, "127.0.0.1", port, homeNetwork = null).start()
                try {
                    fun ask(request: String, body: String = "") = Socket("127.0.0.1", port).also {
                        it.getOutputStream().write(
                            "$request HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $token\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray(),
                        )
                        it.getInputStream().read()
                    }
                    ask("GET /api/v1/events").apply { setSoLinger(true, 0) }.close()
                    fun streamEnded() = synchronized(logged) { logged.any { event -> event.keyValuePairs.orEmpty().any { it.value == "/api/v1/events" } } }
                    val until = System.nanoTime() + 10_000_000_000
                    // Something to tell the stream, so that the server notices before the next heartbeat.
                    while (!streamEnded() && System.nanoTime() < until) {
                        ask("POST /api/v1/spaces", """{"name":"Family"}""").close()
                        Thread.sleep(50)
                    }
                    assertTrue(streamEnded(), "the server never noticed")
                    assertEquals(emptyList(), synchronized(logged) { logged.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { "$it" } })
                } finally {
                    server.stop(0, 0)
                }
            }
        } finally {
            listOf(problems, requests).forEach { it.detachAppender(appender) }
        }
    }
}
