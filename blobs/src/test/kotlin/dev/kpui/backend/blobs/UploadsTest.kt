package dev.kpui.backend.blobs

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.testing.TestClock
import dev.kpui.backend.testing.TestDatabases
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.Timer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.schedule
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Uploads whose bytes come slowly, not at all, or twice; what they are over HTTP is in the server's `BlobsTest`. */
class UploadsTest {
    private class Fixture(val db: Database, val blobs: Blobs, val principal: Principal, val space: String) : AutoCloseable {
        private val open = CopyOnWriteArrayList<ByteChannel>()

        // Requests that did hold threads could not be cancelled, and the test would hang instead of
        // failing: after a while their connections break.
        private val end = Timer(true).apply { schedule(30_000, 1_000) { open.forEach { it.cancel(IOException("the test took too long")) } } }

        override fun close() = end.cancel()

        suspend fun create(bytes: ByteArray): String = blobs.createUpload(principal, space, sha256(bytes), bytes.size.toLong()).first.id!!

        suspend fun offsetOf(id: String): Long = blobs.upload(principal, id).offset

        /** Sends [first] to upload [id] and leaves the request open, returned when the server has the bytes. */
        suspend fun leaveOpen(scope: CoroutineScope, id: String, first: ByteArray): Pair<ByteChannel, Deferred<Result<Upload>>> {
            val body = ByteChannel().also(open::add)
            val request = scope.async { runCatching { blobs.append(principal, id, 0, body) } }
            body.writeFully(first)
            body.flush()
            while (request.isActive && offsetOf(id) < first.size) delay(5)
            return body to request
        }
    }

    private fun uploads(idle: Duration, block: suspend CoroutineScope.(Fixture) -> Unit) = TestDatabases.open().use { db ->
        runBlocking(Dispatchers.Default) {
            val clock = TestClock()
            val auth = Auth(db, clock, Passwords.forTests())
            auth.createAccount("alice", "Alice", "alice-password", Roles.MEMBER)
            val session = auth.login("alice", "alice-password", DeviceInfo("Phone", "android"))
            val blobs = Blobs(
                db, FileBlobStore(Files.createTempDirectory("kpui-blobs")), Files.createTempDirectory("kpui-uploads"), clock,
                BlobsConfig(uploadIdle = idle),
            )
            val principal = Principal(UUID.fromString(session.account.id), UUID.fromString(session.device.id))
            Fixture(db, blobs, principal, session.account.personalSpaceId).use { block(it) }
        }
    }

    @Test
    fun uploadsThatStallHoldNeitherThreadsNorLocksAndEnd() = uploads(idle = Duration.ofSeconds(6)) { fixture ->
        // As many as it takes for one on every lock, and more than Dispatchers.IO has threads.
        val stalled = ArrayList<String>()
        while (stalled.size < 100 || stalled.map { Math.floorMod(it.hashCode(), 64) }.toSet().size < 64) {
            stalled += fixture.create(Random(stalled.size).nextBytes(10))
        }
        val requests = stalled.map { fixture.leaveOpen(this, it, byteArrayOf(1)).second }

        withTimeout(1.seconds) {
            fixture.db.read { connection -> connection.queryOne("SELECT COUNT(*) FROM uploads") { it.getInt(1) } }
            withContext(Dispatchers.IO) { }
        }
        // Somebody else's upload goes through meanwhile, whichever lock it falls on.
        val bytes = "a photo".toByteArray()
        val done = withTimeout(5.seconds) { fixture.blobs.append(fixture.principal, fixture.create(bytes), 0, ByteReadChannel(bytes)) }
        assertTrue(done.complete)
        assertTrue(requests.any { it.isActive }, "the others were still waiting")

        val problems = withTimeout(20.seconds) { requests.awaitAll() }.map { assertFailsWith<ProblemException> { it.getOrThrow() }.problem }
        assertEquals(setOf(400 to ProblemCodes.REQUEST_INVALID), problems.map { it.status to it.code }.toSet())
        assertEquals(1, fixture.offsetOf(stalled.first()), "what arrived is kept")
    }

    @Test
    fun aSlowUploadIsNotGivenUp() = uploads(idle = Duration.ofSeconds(2)) { fixture ->
        val bytes = Random(1).nextBytes(12)
        val id = fixture.create(bytes)
        val body = ByteChannel()
        val request = async { fixture.blobs.append(fixture.principal, id, 0, body) }
        // Three seconds in all, longer than the server waits for the next bytes.
        for (byte in bytes) {
            body.writeFully(byteArrayOf(byte))
            body.flush()
            delay(250)
        }
        body.close()
        assertTrue(request.await().complete)
        assertContentEquals(bytes, fixture.blobs.open(fixture.space, sha256(bytes), 0, bytes.size.toLong()).use { it.readBytes() })
    }

    @Test
    fun aDeviceThatComesBackContinuesWhileItsOldRequestIsStillOpen() = uploads(idle = Duration.ofMinutes(1)) { fixture ->
        val bytes = Random(2).nextBytes(100_000)
        val id = fixture.create(bytes)
        val (oldBody, old) = fixture.leaveOpen(this, id, bytes.copyOf(40_000))

        // The phone changed networks; the server has not noticed yet.
        val done = withTimeout(5.seconds) { fixture.blobs.append(fixture.principal, id, 40_000, ByteReadChannel(bytes.copyOfRange(40_000, bytes.size))) }
        assertTrue(done.complete)

        oldBody.writeFully(bytes.copyOfRange(40_000, 50_000))
        oldBody.flush()
        val refused = withTimeout(5.seconds) { assertFailsWith<ProblemException> { old.await().getOrThrow() } }
        assertEquals(404, refused.problem.status, "the upload is over")
        assertContentEquals(bytes, fixture.blobs.open(fixture.space, sha256(bytes), 0, bytes.size.toLong()).use { it.readBytes() })
    }

    @Test
    fun ofTwoRequestsForTheSameBytesOneIsToldWhereTheUploadStands() = uploads(idle = Duration.ofMinutes(1)) { fixture ->
        val bytes = Random(3).nextBytes(1000)
        val id = fixture.create(bytes)
        val (oldBody, old) = fixture.leaveOpen(this, id, bytes.copyOf(100))
        assertEquals(300, fixture.blobs.append(fixture.principal, id, 100, ByteReadChannel(bytes.copyOfRange(100, 300))).offset)

        oldBody.writeFully(bytes.copyOfRange(100, 200))
        oldBody.flush()
        val refused = withTimeout(5.seconds) { assertFailsWith<ProblemException> { old.await().getOrThrow() } }
        assertEquals(BlobCodes.OFFSET_MISMATCH, refused.problem.code)
        assertEquals("300", refused.headers[Blobs.UPLOAD_OFFSET])
        assertTrue(fixture.blobs.append(fixture.principal, id, 300, ByteReadChannel(bytes.copyOfRange(300, 1000))).complete)
    }

    @Test
    fun aChunkHasItsLimitAlsoWhenItDoesNotSayHowLongItIs() = uploads(idle = Duration.ofMinutes(1)) { fixture ->
        val bytes = ByteArray(UPLOAD_CHUNK_LIMIT.toInt() + 100_000)
        val id = fixture.create(bytes)
        assertFailsWith<PayloadTooLargeException> { fixture.blobs.append(fixture.principal, id, 0, ByteReadChannel(bytes)) }
        val offset = fixture.offsetOf(id)
        assertTrue(offset in UPLOAD_CHUNK_LIMIT - 64 * 1024..UPLOAD_CHUNK_LIMIT, "$offset")
        assertTrue(fixture.blobs.append(fixture.principal, id, offset, ByteReadChannel(bytes.copyOfRange(offset.toInt(), bytes.size))).complete)
    }

    @Test
    fun aConnectionThatBreaksKeepsWhatArrived() = uploads(idle = Duration.ofMinutes(1)) { fixture ->
        val bytes = Random(4).nextBytes(1000)
        val id = fixture.create(bytes)
        val (body, request) = fixture.leaveOpen(this, id, bytes.copyOf(400))
        body.close(IOException("the connection broke"))
        withTimeout(5.seconds) { assertFailsWith<IOException> { request.await().getOrThrow() } }
        assertEquals(400, fixture.offsetOf(id))
        assertTrue(fixture.blobs.append(fixture.principal, id, 400, ByteReadChannel(bytes.copyOfRange(400, 1000))).complete)
    }

    private companion object {
        fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
