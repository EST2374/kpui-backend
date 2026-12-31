package dev.kpui.backend.server

import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.sync.ChangeBatch
import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.Collections
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.sync.SpacePage
import dev.kpui.backend.sync.SyncCodes
import io.ktor.client.call.body
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SyncTest {
    private val items = Collections(
        listOf(
            CollectionDefinition("test_items", maxPayloadBytes = 100_000) { payload ->
                val text = payload["text"]
                if (text is JsonPrimitive && text.isString) emptyList() else listOf(FieldError("text", "must be a string"))
            },
        ),
    )

    private fun syncTest(block: suspend ServerTest.() -> Unit) = serverTest(collections = items, eventsHeartbeat = 200.milliseconds, block = block)

    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Laptop"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"linux"}}""")
        }.body()
    }

    private suspend fun ServerTest.push(session: SessionView, json: String): HttpResponse = client.post("/api/v1/sync/push") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    private fun putJson(space: String, id: String, text: String, base: String = "null", mutationId: String = UUID.randomUUID().toString()) =
        """{"mutation_id":"$mutationId","space_id":"$space","collection":"test_items","id":"$id","op":"put","base_rev":$base,"payload":{"text":"$text"}}"""

    private suspend fun ServerTest.pull(session: SessionView, query: String = ""): ChangeBatch =
        client.get("/api/v1/sync/changes$query") { bearerAuth(session.accessToken) }.body()

    @Test
    fun pushAndPullThroughTheApi() = syncTest {
        val laptop = signIn(device = "Laptop")
        val phone = signIn(device = "Phone")
        val space = laptop.account.personalSpaceId
        val id = UUID.randomUUID().toString()

        val pushed = push(laptop, """{"mutations":[${putJson(space, id, "hello")}]}""").body<PushResponse>()
        assertEquals(MutationResult.APPLIED, pushed.results.single().status)

        val batch = pull(phone)
        assertEquals(listOf(id), batch.changes.map { it.id })
        assertFalse(batch.hasMore)
        assertTrue(pull(phone, "?token=${batch.token}").changes.isEmpty())
    }

    @Test
    fun conflictsAndRejectionsAreResultsNotErrors() = syncTest {
        val session = signIn()
        val space = session.account.personalSpaceId
        val id = UUID.randomUUID().toString()
        push(session, """{"mutations":[${putJson(space, id, "v1")}]}""")
        val results = push(
            session,
            """{"mutations":[${putJson(space, id, "stale")},
               {"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"test_items","id":"${UUID.randomUUID()}","op":"put","payload":{"text":3}},
               ${putJson(space, id, "forced", base = "\"*\"")}]}""",
        ).body<PushResponse>().results
        assertEquals(listOf(MutationResult.CONFLICT, MutationResult.REJECTED, MutationResult.APPLIED), results.map { it.status })
        assertEquals(1, results[0].current?.rev)
        assertEquals(SyncCodes.PAYLOAD_INVALID, results[1].problem?.code)
    }

    @Test
    fun aMalformedPushIsABadRequest() = syncTest {
        val session = signIn()
        val response = push(session, """{"mutations":[{"mutation_id":"x","space_id":"y","collection":"test_items","id":"z","op":"put"}]}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val problem = KpuiJson.decodeFromString(Problem.serializer(), response.bodyAsText())
        assertEquals(ProblemCodes.REQUEST_INVALID, problem.code)
        assertTrue(problem.errors!!.any { it.field == "mutations[0].payload" })
    }

    @Test
    fun aBodyThatIsNoPushIsABadRequestAndNothingOfItIsApplied() = syncTest {
        val session = signIn()
        val space = session.account.personalSpaceId
        fun put() = putJson(space, UUID.randomUUID().toString(), "x")
        suspend fun refused(body: String, type: ContentType? = ContentType.Application.Json) {
            val response = client.post("/api/v1/sync/push") {
                bearerAuth(session.accessToken)
                setBody(if (type == null) ByteArrayContent(body.toByteArray()) else TextContent(body, type))
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            val problem = KpuiJson.decodeFromString(Problem.serializer(), response.bodyAsText())
            assertEquals(ProblemCodes.REQUEST_INVALID, problem.code)
            assertNull(problem.errors, body)
        }
        for (body in listOf(
            "", "null", "[]", "{}", """{"mutations":null}""", """{"mutations":{}}""", """{"mutations":[1]}""",
            """{"mutations":[${put()},{"mutation_id":"x"}]}""", // a field is missing
            """{"mutations":[${put()},${put().replace("\"x\"", "\"x")}]}""", // a payload is broken
            """{"mutations":[${put()}]""", """{"mutations":[${put()}]}}""",
        )) refused(body)
        refused("""{"mutations":[${put()}]}""", ContentType.Text.Plain)
        refused("""{"mutations":[${put()}]}""", type = null)
        assertEquals(emptyList(), pull(session).changes)
        assertEquals(HttpStatusCode.OK, push(session, """ {"more":[{}], "mutations" : [ ${put()} ] } """).status)
        assertEquals(1, pull(session).changes.size)
    }

    @Test
    fun aPushMayBeLargerThanOtherRequests() = syncTest {
        val session = signIn()
        val space = session.account.personalSpaceId
        val big = (1..3).joinToString(",") { putJson(space, UUID.randomUUID().toString(), "x".repeat(60_000)) }
        val results = push(session, """{"mutations":[$big]}""").body<PushResponse>().results
        assertEquals(List(3) { MutationResult.APPLIED }, results.map { it.status })
    }

    @Test
    fun anUnknownCollectionInAPullIsABadRequest() = syncTest {
        val session = signIn()
        val response = client.get("/api/v1/sync/changes?collections=test_items,nope") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(SyncCodes.UNKNOWN_COLLECTION, KpuiJson.decodeFromString(Problem.serializer(), response.bodyAsText()).code)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/sync/changes?limit=1001") { bearerAuth(session.accessToken) }.status)
    }

    @Test
    fun theSpacesAreTheAccountsOwn() = syncTest {
        val alice = signIn("alice")
        signIn("bob")
        val spaces = client.get("/api/v1/spaces") { bearerAuth(alice.accessToken) }.body<SpacePage>()
        val personal = spaces.items.single()
        assertEquals(alice.account.personalSpaceId, personal.id)
        assertEquals("personal", personal.kind)
        assertEquals("owner", personal.role)
    }

    @Test
    fun theSyncRoutesNeedAToken() = syncTest {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/sync/changes").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/spaces").status)
    }

    @Test
    fun theEventsStreamAnnouncesChangesOfTheAccountsSpaces() = syncTest {
        val laptop = signIn("alice", "Laptop")
        val phone = signIn("alice", "Phone")
        val bob = signIn("bob")
        val events = builder.createClient { install(SSE) }
        withTimeout(10.seconds) {
            events.sse("/api/v1/events", request = { bearerAuth(phone.accessToken) }) {
                // Changes of another account's space never show; push them first and between.
                val pusher = launch {
                    while (true) {
                        push(bob, """{"mutations":[${putJson(bob.account.personalSpaceId, UUID.randomUUID().toString(), "bob")}]}""")
                        push(laptop, """{"mutations":[${putJson(laptop.account.personalSpaceId, UUID.randomUUID().toString(), "alice")}]}""")
                        delay(100)
                    }
                }
                val changed = incoming.first { it.event == "changed" }
                pusher.cancel()
                val data = assertNotNull(changed.data)
                assertTrue(""""space_id":"${laptop.account.personalSpaceId}"""" in data, data)
                assertTrue(""""seq":""" in data, data)
            }
        }
    }

    @Test
    fun theEventsStreamEndsWhenTheDeviceIsSignedOut() = syncTest {
        val laptop = signIn(device = "Laptop")
        val phone = signIn(device = "Phone")
        val events = builder.createClient { install(SSE) }
        withTimeout(10.seconds) {
            events.sse("/api/v1/events", request = { bearerAuth(phone.accessToken) }) {
                client.delete("/api/v1/devices/${phone.device.id}") { bearerAuth(laptop.accessToken) }
                // The stream ends at the next heartbeat; collecting returns instead of timing out.
                incoming.collect { }
            }
        }
    }
}
