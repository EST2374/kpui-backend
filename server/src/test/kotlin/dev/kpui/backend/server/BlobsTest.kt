package dev.kpui.backend.server

import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.blobs.BlobCodes
import dev.kpui.backend.blobs.BlobStore
import dev.kpui.backend.blobs.BlobsConfig
import dev.kpui.backend.blobs.FileBlobStore
import dev.kpui.backend.blobs.Storage
import dev.kpui.backend.blobs.Upload
import dev.kpui.backend.core.Problem
import dev.kpui.backend.db.queryList
import dev.kpui.backend.sync.ChangeBatch
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.sync.SyncCodes
import dev.kpui.backend.testing.TestDatabases
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlobsTest {
    private val offsetStream = ContentType("application", "offset+octet-stream")

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private suspend fun ServerTest.signIn(username: String = "alice"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    private val SessionView.space get() = account.personalSpaceId

    private suspend fun ServerTest.create(session: SessionView, hash: String, size: Long, space: String = session.space): HttpResponse =
        client.post("/api/v1/spaces/$space/uploads") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"sha256":"$hash","size":$size}""")
        }

    private suspend fun ServerTest.send(session: SessionView, id: String, offset: Long, bytes: ByteArray): HttpResponse =
        client.patch("/api/v1/uploads/$id") {
            bearerAuth(session.accessToken)
            header("Upload-Offset", offset.toString())
            contentType(offsetStream)
            setBody(bytes)
        }

    /** Uploads [bytes] in one chunk into the account's space and returns their hash. */
    private suspend fun ServerTest.upload(session: SessionView, bytes: ByteArray): String {
        val hash = sha256(bytes)
        val upload = create(session, hash, bytes.size.toLong()).body<Upload>()
        if (!upload.complete) assertTrue(send(session, upload.id!!, 0, bytes).body<Upload>().complete)
        return hash
    }

    private suspend fun ServerTest.download(session: SessionView, hash: String, space: String = session.space, range: String? = null): HttpResponse =
        client.get("/api/v1/spaces/$space/blobs/$hash") {
            bearerAuth(session.accessToken)
            range?.let { header(HttpHeaders.Range, it) }
        }

    private suspend fun ServerTest.push(session: SessionView, mutation: String): MutationResult = client.post("/api/v1/sync/push") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"mutations":[$mutation]}""")
    }.body<PushResponse>().results.single()

    private fun noteWith(session: SessionView, mutationId: String, id: String, refs: List<String>, baseRev: Long? = null) =
        """{"mutation_id":"$mutationId","space_id":"${session.space}","collection":"notes","id":"$id","op":"put",
           "base_rev":${baseRev ?: "null"},"payload":{"title":"With files","body":""},"blob_refs":[${refs.joinToString { "\"$it\"" }}]}"""

    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    @Test
    fun anUploadGoesUpInChunksResumesAndIsReadInRanges() = serverTest {
        val alice = signIn()
        val bytes = Random(7).nextBytes(200_000)
        val hash = sha256(bytes)

        val created = create(alice, hash, bytes.size.toLong())
        assertEquals(HttpStatusCode.Created, created.status)
        val upload = created.body<Upload>()
        assertEquals(0, upload.offset)
        val id = upload.id!!

        assertEquals(100_000, send(alice, id, 0, bytes.copyOfRange(0, 100_000)).body<Upload>().offset)
        // The connection broke; the device asks where the upload stands.
        val standing = client.get("/api/v1/uploads/$id") { bearerAuth(alice.accessToken) }
        assertEquals("100000", standing.headers["Upload-Offset"])
        assertEquals(100_000, standing.body<Upload>().offset)
        // Another device announcing the same bytes joins the same upload.
        assertEquals(HttpStatusCode.OK, create(alice, hash, bytes.size.toLong()).status)

        val wrong = send(alice, id, 0, bytes.copyOfRange(0, 10))
        assertEquals(HttpStatusCode.Conflict, wrong.status)
        assertEquals(BlobCodes.OFFSET_MISMATCH, wrong.problem().code)
        assertEquals("100000", wrong.headers["Upload-Offset"])

        val tooMuch = send(alice, id, 100_000, Random(8).nextBytes(100_001))
        assertEquals(HttpStatusCode.PayloadTooLarge, tooMuch.status)
        assertEquals(100_000, client.get("/api/v1/uploads/$id") { bearerAuth(alice.accessToken) }.body<Upload>().offset, "a refused chunk leaves nothing")

        val done = send(alice, id, 100_000, bytes.copyOfRange(100_000, bytes.size)).body<Upload>()
        assertTrue(done.complete)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/uploads/$id") { bearerAuth(alice.accessToken) }.status)

        val whole = download(alice, hash)
        assertEquals(HttpStatusCode.OK, whole.status)
        assertContentEquals(bytes, whole.bodyAsBytes())
        assertEquals("\"$hash\"", whole.headers[HttpHeaders.ETag])
        assertEquals("bytes", whole.headers[HttpHeaders.AcceptRanges])

        val part = download(alice, hash, range = "bytes=10-19")
        assertEquals(HttpStatusCode.PartialContent, part.status)
        assertEquals("bytes 10-19/200000", part.headers[HttpHeaders.ContentRange])
        assertContentEquals(bytes.copyOfRange(10, 20), part.bodyAsBytes())
        assertContentEquals(bytes.copyOfRange(199_900, 200_000), download(alice, hash, range = "bytes=-100").bodyAsBytes())

        val beyond = download(alice, hash, range = "bytes=200000-")
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, beyond.status)
        assertEquals("bytes */200000", beyond.headers[HttpHeaders.ContentRange])

        val cached = client.get("/api/v1/spaces/${alice.space}/blobs/$hash") {
            bearerAuth(alice.accessToken)
            header(HttpHeaders.IfNoneMatch, "\"$hash\"")
        }
        assertEquals(HttpStatusCode.NotModified, cached.status)

        // The space has the blob now: nothing to send again.
        val again = create(alice, hash, bytes.size.toLong())
        assertEquals(HttpStatusCode.OK, again.status)
        assertEquals(Upload(spaceId = alice.space, sha256 = hash, size = 200_000, offset = 200_000, complete = true), again.body<Upload>())
    }

    @Test
    fun bytesThatDoNotMatchTheHashAreDiscarded() = serverTest {
        val alice = signIn()
        val upload = create(alice, sha256("the announced bytes".toByteArray()), 19).body<Upload>()
        val wrong = send(alice, upload.id!!, 0, "other bytes, 19 ch.".toByteArray())
        assertEquals(HttpStatusCode.UnprocessableEntity, wrong.status)
        assertEquals(BlobCodes.CHECKSUM_MISMATCH, wrong.problem().code)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/uploads/${upload.id}") { bearerAuth(alice.accessToken) }.status)
    }

    @Test
    fun anEmptyBlobIsCompleteWithItsOnlyChunk() = serverTest {
        val alice = signIn()
        val hash = upload(alice, ByteArray(0))
        val whole = download(alice, hash)
        assertEquals(HttpStatusCode.OK, whole.status)
        assertEquals(0, whole.bodyAsBytes().size)
    }

    @Test
    fun anUploadThatStallsIsAnsweredWhileItsBodyIsStillOpen() = TestDatabases.open().use { db ->
        val services = Services(
            db, passwords = Passwords.forTests(), blobStore = FileBlobStore(Files.createTempDirectory("kpui-blobs")),
            uploadsDir = Files.createTempDirectory("kpui-uploads"), blobsConfig = BlobsConfig(uploadIdle = Duration.ofSeconds(1)),
        )
        val (token, principal, id) = runBlocking {
            services.auth.createAccount("alice", "Alice", "alice-password", Roles.MEMBER)
            val session = services.auth.login("alice", "alice-password", DeviceInfo("Phone", "android"))
            val principal = Principal(UUID.fromString(session.account.id), UUID.fromString(session.device.id))
            Triple(session.accessToken, principal, services.blobs.createUpload(principal, session.account.personalSpaceId, sha256(ByteArray(100_000)), 100_000).first.id!!)
        }
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val server = httpServer(services, "127.0.0.1", port, homeNetwork = null).start()
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 15_000
                socket.getOutputStream().write(
                    ("PATCH /api/v1/uploads/$id HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $token\r\nUpload-Offset: 0\r\n" +
                        "Content-Type: application/offset+octet-stream\r\nContent-Length: 100000\r\n\r\n").toByteArray() + ByteArray(50_000),
                )
                val answer = StringBuilder()
                while ("request.invalid" !in answer) {
                    val byte = socket.getInputStream().read()
                    if (byte < 0) break
                    answer.append(byte.toChar())
                }
                assertTrue(answer.startsWith("HTTP/1.1 400 "), "$answer")
                assertTrue("request.invalid" in answer, "$answer")
                assertTrue("connection: close" in answer.toString().lowercase(), "the client sends nothing else here: $answer")
            }
            assertEquals(50_000, runBlocking { services.blobs.upload(principal, id).offset }, "what arrived is kept")
            // A chunk over the limit is refused before any of it is read.
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 15_000
                socket.getOutputStream().write(
                    ("PATCH /api/v1/uploads/$id HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $token\r\nUpload-Offset: 50000\r\n" +
                        "Content-Type: application/offset+octet-stream\r\nContent-Length: ${64L * 1024 * 1024 + 1}\r\n\r\n").toByteArray(),
                )
                assertEquals("HTTP/1.1 413 ", String(socket.getInputStream().readNBytes(13)))
            }
        } finally {
            server.stop(0, 1_000)
        }
    }

    @Test
    fun anUploadCanBeCancelled() = serverTest {
        val alice = signIn()
        val upload = create(alice, sha256(ByteArray(10)), 10).body<Upload>()
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/uploads/${upload.id}") { bearerAuth(alice.accessToken) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/uploads/${upload.id}") { bearerAuth(alice.accessToken) }.status)
        assertEquals(0, client.get("/api/v1/account/storage") { bearerAuth(alice.accessToken) }.body<Storage>().pendingBytes)
    }

    @Test
    fun blobsStayInTheirSpace() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val bytes = "Alice's photo".toByteArray()
        val hash = upload(alice, bytes)

        assertEquals(HttpStatusCode.Forbidden, download(bob, hash, space = alice.space).status)
        assertEquals(SyncCodes.NO_ACCESS, create(bob, hash, bytes.size.toLong(), space = alice.space).problem().code)
        val upload = create(alice, sha256(ByteArray(3)), 3).body<Upload>()
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/uploads/${upload.id}") { bearerAuth(bob.accessToken) }.status)
        // Bob's space does not learn that Alice has the same bytes: he uploads them himself.
        assertEquals(HttpStatusCode.Created, create(bob, hash, bytes.size.toLong()).status)
        assertEquals(HttpStatusCode.NotFound, download(bob, hash).status)
    }

    @Test
    fun entitiesReferToUploadedBlobsAndUnreferencedOnesGoAfterTheGracePeriod() = serverTest {
        var alice = signIn()
        val photo = upload(alice, "photo".toByteArray())
        val thumbnail = sha256("thumbnail".toByteArray())
        val noteId = UUID.randomUUID().toString()
        val mutationId = UUID.randomUUID().toString()

        val early = push(alice, noteWith(alice, mutationId, noteId, listOf(photo, thumbnail)))
        assertEquals(MutationResult.REJECTED, early.status)
        assertEquals(SyncCodes.BLOB_MISSING, early.problem?.code)
        assertEquals("blob_refs[1]", early.problem?.errors?.single()?.field)

        upload(alice, "thumbnail".toByteArray())
        val stray = upload(alice, "never referred to".toByteArray())
        // The same mutation again: a missing blob is not remembered as the answer.
        val applied = push(alice, noteWith(alice, mutationId, noteId, listOf(photo, thumbnail)))
        assertEquals(MutationResult.APPLIED, applied.status)
        val pulled = client.get("/api/v1/sync/changes") { bearerAuth(alice.accessToken) }.body<ChangeBatch>()
        assertEquals(listOf(photo, thumbnail), pulled.changes.single().blobRefs)

        clock.advance(Duration.ofDays(8))
        alice = signIn()
        assertEquals(1, services.retention.runOnce().blobs, "only the stray upload is past its grace period")
        assertEquals(HttpStatusCode.NotFound, download(alice, stray).status)
        assertEquals(HttpStatusCode.OK, download(alice, photo).status)

        // The note drops the thumbnail, then is deleted: the blobs go after their grace period.
        assertEquals(MutationResult.APPLIED, push(alice, noteWith(alice, UUID.randomUUID().toString(), noteId, listOf(photo), applied.rev)).status)
        clock.advance(Duration.ofDays(1))
        alice = signIn()
        val deleted = push(
            alice,
            """{"mutation_id":"${UUID.randomUUID()}","space_id":"${alice.space}","collection":"notes","id":"$noteId","op":"delete","base_rev":${applied.rev!! + 1}}""",
        )
        assertEquals(MutationResult.APPLIED, deleted.status)
        clock.advance(Duration.ofDays(6).plusHours(12))
        assertEquals(1, services.retention.runOnce().blobs, "the thumbnail, unreferenced 7.5 days ago")
        alice = signIn()
        assertEquals(HttpStatusCode.OK, download(alice, photo).status, "the photo has a day of grace left")
        clock.advance(Duration.ofDays(1))
        alice = signIn()
        assertEquals(1, services.retention.runOnce().blobs)
        assertEquals(HttpStatusCode.NotFound, download(alice, photo).status)
    }

    @Test
    fun referringAgainWithinTheGracePeriodKeepsTheBlob() = serverTest {
        var alice = signIn()
        val photo = upload(alice, "photo".toByteArray())
        val noteId = UUID.randomUUID().toString()
        val first = push(alice, noteWith(alice, UUID.randomUUID().toString(), noteId, listOf(photo)))
        push(alice, noteWith(alice, UUID.randomUUID().toString(), noteId, emptyList(), first.rev))
        clock.advance(Duration.ofDays(3))
        alice = signIn()
        // Undo: another note takes the photo.
        assertEquals(MutationResult.APPLIED, push(alice, noteWith(alice, UUID.randomUUID().toString(), UUID.randomUUID().toString(), listOf(photo))).status)
        clock.advance(Duration.ofDays(30))
        alice = signIn()
        assertEquals(0, services.retention.runOnce().blobs)
        assertEquals(HttpStatusCode.OK, download(alice, photo).status)
    }

    @Test
    fun theQuotaCountsStoredAndAnnouncedBytes() = serverTest(blobsConfig = BlobsConfig(maxBlobSize = 800, quotaPerAccount = 1000)) {
        val alice = signIn()
        val stored = upload(alice, ByteArray(400) { 1 })
        assertEquals(HttpStatusCode.Created, create(alice, sha256(ByteArray(500) { 2 }), 500).status)
        val over = create(alice, sha256(ByteArray(101) { 3 }), 101)
        assertEquals(HttpStatusCode.InsufficientStorage, over.status)
        assertEquals(BlobCodes.QUOTA_EXCEEDED, over.problem().code)
        assertEquals(Storage(usedBytes = 400, pendingBytes = 500, quotaBytes = 1000), client.get("/api/v1/account/storage") { bearerAuth(alice.accessToken) }.body())
        val large = create(alice, sha256(ByteArray(801)), 801)
        assertEquals(HttpStatusCode.PayloadTooLarge, large.status)
        assertEquals(BlobCodes.TOO_LARGE, large.problem().code)
        // The blob that is stored already costs nothing again.
        assertEquals(HttpStatusCode.OK, create(alice, stored, 400).status)
    }

    @Test
    fun idleUploadsExpire() = serverTest {
        var alice = signIn()
        val upload = create(alice, sha256(ByteArray(10)), 10).body<Upload>()
        send(alice, upload.id!!, 0, ByteArray(4))
        clock.advance(Duration.ofHours(23))
        assertEquals(0, services.retention.runOnce().uploads, "a chunk 23 hours ago keeps it")
        clock.advance(Duration.ofHours(2))
        assertEquals(1, services.retention.runOnce().uploads)
        alice = signIn()
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/uploads/${upload.id}") { bearerAuth(alice.accessToken) }.status)
    }

    @Test
    fun theExportHasTheBlobsAndErasureDeletesThem() = serverTest {
        val alice = signIn()
        val bytes = Random(3).nextBytes(5000)
        val hash = upload(alice, bytes)
        val open = create(alice, sha256(ByteArray(9)), 9).body<Upload>()
        send(alice, open.id!!, 0, ByteArray(4))

        val export = client.post("/api/v1/account/export") { bearerAuth(alice.accessToken) }.bodyAsBytes()
        val files = buildMap {
            ZipInputStream(ByteArrayInputStream(export)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }
        assertContentEquals(bytes, files["blobs/${alice.space}/$hash"])
        assertTrue(String(files.getValue("blobs/${alice.space}.json")).contains(hash))

        assertEquals(
            HttpStatusCode.NoContent,
            client.delete("/api/v1/account") {
                bearerAuth(alice.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"password":"alice-password"}""")
            }.status,
        )
        assertFailsWith<NoSuchFileException> { services.blobs.open(alice.space, hash, 0, 1).use { it.readBytes() } }
        assertNull(db.read { c -> c.prepareStatement("SELECT 1 FROM uploads").use { s -> s.executeQuery().use { if (it.next()) 1 else null } } })
    }

    private suspend fun ServerTest.erase(session: SessionView): HttpResponse = client.delete("/api/v1/account") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"password":"${session.account.username}-password"}""")
    }

    /** The spaces whose bytes the server still has to delete. */
    private suspend fun ServerTest.stillToDelete(): List<String> =
        db.read { connection -> connection.queryList("SELECT space_id FROM erased_spaces") { it.getString(1) } }

    /** A store like S3 in what matters here: it may not answer, and a blob takes a while to arrive. */
    private class DistantStore(private val files: BlobStore = FileBlobStore(Files.createTempDirectory("kpui-distant"))) : BlobStore by files {
        var reachable = true

        /** While set, a blob is sent off, [sent] completes, and it arrives once [arrive] does. */
        var slow = false
        val sent = CompletableDeferred<Unit>()
        val arrive = CompletableDeferred<Unit>()

        override suspend fun put(spaceId: String, hash: String, file: Path) {
            if (!slow) return files.put(spaceId, hash, file)
            val onItsWay = Files.createTempFile("kpui-distant", ".blob")
            Files.write(onItsWay, Files.readAllBytes(file))
            sent.complete(Unit)
            arrive.await()
            files.put(spaceId, hash, onItsWay)
        }

        override suspend fun deleteSpace(spaceId: String) {
            if (!reachable) throw IOException("The store does not answer")
            files.deleteSpace(spaceId)
        }

        suspend fun holds(spaceId: String, hash: String): Boolean = try {
            files.open(spaceId, hash, 0, 1).close()
            true
        } catch (_: NoSuchFileException) {
            false
        }
    }

    @Test
    fun whatTheStoreCouldNotDeleteGoesWithTheRetentionJob() {
        val store = DistantStore()
        serverTest(blobStore = store) {
            val alice = signIn("alice")
            val bob = signIn("bob")
            val hers = upload(alice, "Alice's photo".toByteArray())
            val his = upload(bob, "Bob's photo".toByteArray())

            store.reachable = false
            assertEquals(HttpStatusCode.NoContent, erase(alice).status)
            assertTrue(store.holds(alice.space, hers), "the store did not answer")
            assertEquals(listOf(alice.space), stillToDelete())
            assertEquals(0, services.retention.runOnce().erasedSpaces, "it still does not")
            assertEquals(listOf(alice.space), stillToDelete())

            store.reachable = true
            assertEquals(1, services.retention.runOnce().erasedSpaces)
            assertFalse(store.holds(alice.space, hers))
            assertEquals(emptyList(), stillToDelete())
            assertEquals(0, services.retention.runOnce().erasedSpaces, "nothing is left to do")
            assertTrue(store.holds(bob.space, his), "nobody else's files are touched")
        }
    }

    @Test
    fun anUploadThatEndsDuringTheErasureLeavesNothingInTheStore() {
        val store = DistantStore()
        serverTest(blobStore = store) {
            val alice = signIn()
            val bytes = "a photo on its way".toByteArray()
            val hash = sha256(bytes)
            val upload = create(alice, hash, bytes.size.toLong()).body<Upload>()
            store.slow = true
            coroutineScope {
                val answer = async { send(alice, upload.id!!, 0, bytes) }
                store.sent.await()
                assertEquals(HttpStatusCode.NoContent, erase(alice).status)
                assertEquals(listOf(alice.space), stillToDelete(), "noted until the last blob on its way has arrived")
                store.arrive.complete(Unit)
                assertEquals(HttpStatusCode.NotFound, answer.await().status)
            }
            assertFalse(store.holds(alice.space, hash))
            assertEquals(emptyList(), stillToDelete())
        }
    }
}
