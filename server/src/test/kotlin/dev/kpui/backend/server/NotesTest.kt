package dev.kpui.backend.server

import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.sync.ChangeBatch
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.sync.SyncCodes
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** Notes and tasks through the real server, with the collections it registers by default. */
class NotesTest {
    private suspend fun ServerTest.signIn(): SessionView {
        services.auth.createAccount("alice", "Alice", "alice-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"alice","password":"alice-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.push(session: SessionView, collection: String, payload: String): MutationResult =
        client.post("/api/v1/sync/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody(
                """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"${session.account.personalSpaceId}",
                   "collection":"$collection","id":"${UUID.randomUUID()}","op":"put","base_rev":null,"payload":$payload}]}""",
            )
        }.body<PushResponse>().results.single()

    @Test
    fun notesFoldersTasksAndListsSync() = serverTest {
        val session = signIn()
        val folder = push(session, "note_folders", """{"name":"Home","parent_id":null}""")
        val note = push(session, "notes", """{"title":"Shopping","body":"- milk\n- bread","tags":["home"],"pinned":true}""")
        val list = push(session, "task_lists", """{"name":"Errands","order":"a0"}""")
        val task = push(
            session, "tasks",
            """{"title":"Dentist","done":false,"due":{"date":"2026-12-24","time":"09:30","time_zone":"Europe/Vienna"},
               "reminders":["2026-12-24T07:30:00Z"],"checklist":[{"id":"${UUID.randomUUID()}","text":"Card","done":false}]}""",
        )
        assertEquals(List(4) { MutationResult.APPLIED }, listOf(folder, note, list, task).map { it.status })

        val pulled = client.get("/api/v1/sync/changes?collections=notes,tasks") { bearerAuth(session.accessToken) }.body<ChangeBatch>()
        assertEquals(listOf("notes", "tasks"), pulled.changes.map { it.collection })
        assertEquals("Shopping", pulled.changes.first().payload!!.jsonObject["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun anInvalidTaskIsRejectedWithItsField() = serverTest {
        val session = signIn()
        val result = push(session, "tasks", """{"title":"x","done":false,"due":{"date":"2026-12-24","time":"25:00"}}""")
        assertEquals(MutationResult.REJECTED, result.status)
        assertEquals(SyncCodes.PAYLOAD_INVALID, result.problem?.code)
        assertEquals(listOf("due.time"), result.problem?.errors?.map { it.field })
    }

    @Test
    fun aNoteMayHaveUpTo1MiB() = serverTest {
        val session = signIn()
        // The body's limit in characters lets a payload pass 1 MiB in bytes with umlauts.
        val fits = push(session, "notes", """{"title":"big","body":"${"x".repeat(1_000_000)}"}""")
        assertEquals(MutationResult.APPLIED, fits.status)
        val tooLarge = push(session, "notes", """{"title":"big","body":"${"ä".repeat(600_000)}"}""")
        assertEquals(SyncCodes.PAYLOAD_TOO_LARGE, tooLarge.problem?.code)
    }
}
