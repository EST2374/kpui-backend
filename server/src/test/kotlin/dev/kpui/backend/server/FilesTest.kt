package dev.kpui.backend.server

import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.blobs.Upload
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.sync.SyncCodes
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Files (B8) through the sync engine: a file's content and its versions are blobs that its
 * entity refers to, so they stay while a version needs them and go once none does.
 */
class FilesTest {
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private suspend fun ServerTest.signIn(): SessionView {
        if (services.auth.findAccount("alice") == null) services.auth.createAccount("alice", "Alice", "alice-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"alice","password":"alice-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.upload(session: SessionView, text: String): String {
        val bytes = text.toByteArray()
        val hash = sha256(bytes)
        val upload = client.post("/api/v1/spaces/${session.account.personalSpaceId}/uploads") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"sha256":"$hash","size":${bytes.size}}""")
        }.body<Upload>()
        if (!upload.complete) {
            client.patch("/api/v1/uploads/${upload.id}") {
                bearerAuth(session.accessToken)
                header("Upload-Offset", "0")
                contentType(ContentType("application", "offset+octet-stream"))
                setBody(bytes)
            }
        }
        return hash
    }

    private suspend fun ServerTest.put(session: SessionView, collection: String, id: String, baseRev: Long?, payload: String, refs: List<String> = emptyList()): MutationResult =
        client.post("/api/v1/sync/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody(
                """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"${session.account.personalSpaceId}","collection":"$collection",
                   "id":"$id","op":"put","base_rev":${baseRev ?: "null"},"payload":$payload,"blob_refs":[${refs.joinToString { "\"$it\"" }}]}]}""",
            )
        }.body<PushResponse>().results.single()

    /** Whether the blob is stored, asked with a new session: the clock may have moved past the old one's. */
    private suspend fun ServerTest.stored(hash: String): Boolean {
        val session = signIn()
        return client.get("/api/v1/spaces/${session.account.personalSpaceId}/blobs/$hash") { bearerAuth(session.accessToken) }.status == HttpStatusCode.OK
    }

    @Test
    fun aFileInAFolderKeepsItsVersionsWhileTheyAreListed() = serverTest {
        val phone = signIn()
        val folder = UUID.randomUUID().toString()
        assertEquals(MutationResult.APPLIED, put(phone, "folders", folder, null, """{"name":"Documents","parent_id":null}""").status)

        val first = upload(phone, "first draft")
        val file = UUID.randomUUID().toString()
        val created = put(
            phone, "files", file, null,
            """{"name":"letter.txt","folder_id":"$folder","sha256":"$first","size":11,"media_type":"text/plain"}""", listOf(first),
        )
        assertEquals(MutationResult.APPLIED, created.status, created.problem?.toString())

        // New content: the old one becomes a version, and the entity still refers to it.
        val second = upload(phone, "second draft")
        val edited = put(
            phone, "files", file, created.rev,
            """{"name":"letter.txt","folder_id":"$folder","sha256":"$second","size":12,
               "versions":[{"sha256":"$first","size":11,"replaced_at":"2026-01-15T10:00:00Z"}]}""",
            listOf(second, first),
        )
        assertEquals(MutationResult.APPLIED, edited.status)
        clock.advance(Duration.ofDays(8))
        services.retention.runOnce()
        assertTrue(stored(first), "a listed version stays")

        // Later the client drops the version; a week after that its blob goes.
        val pruned = put(signIn(), "files", file, edited.rev, """{"name":"letter.txt","folder_id":"$folder","sha256":"$second","size":12,"versions":[]}""", listOf(second))
        assertEquals(MutationResult.APPLIED, pruned.status)
        clock.advance(Duration.ofDays(8))
        services.retention.runOnce()
        assertTrue(stored(second))
        assertEquals(false, stored(first))
    }

    @Test
    fun aFileNamingABlobThatIsNotThereIsRejected() = serverTest {
        val phone = signIn()
        val missing = "c".repeat(64)
        val result = put(phone, "files", UUID.randomUUID().toString(), null, """{"name":"x","sha256":"$missing","size":1}""", listOf(missing))
        assertEquals(MutationResult.REJECTED, result.status)
        assertEquals(SyncCodes.BLOB_MISSING, result.problem?.code)
    }

    @Test
    fun aBadNameIsRejected() = serverTest {
        val phone = signIn()
        val hash = upload(phone, "bytes")
        val result = put(phone, "files", UUID.randomUUID().toString(), null, """{"name":"a/b","sha256":"$hash","size":5}""", listOf(hash))
        assertEquals(MutationResult.REJECTED, result.status)
        assertEquals(SyncCodes.PAYLOAD_INVALID, result.problem?.code)
        assertEquals("name", result.problem?.errors?.single()?.field)
    }
}
