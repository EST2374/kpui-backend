package dev.kpui.backend.blobs

import dev.kpui.backend.auth.Principal
import dev.kpui.backend.core.Ids
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import dev.kpui.backend.sync.BlobLinks
import dev.kpui.backend.sync.SyncCodes
import io.ktor.http.HttpHeaders
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** The limits of blobs and uploads. */
public data class BlobsConfig(
    /** The largest blob; S3 takes at most 5 GiB in one request. */
    val maxBlobSize: Long = 4L * 1024 * 1024 * 1024,
    /** What the spaces an account owns may hold in all, uploads in progress included; null: no limit. */
    val quotaPerAccount: Long? = null,
    /** How long an upload that receives nothing is kept. */
    val uploadTtl: Duration = Duration.ofHours(24),
    /** How long the server waits for the next bytes of a chunk before it gives the request up. */
    val uploadIdle: Duration = Duration.ofSeconds(60),
)

/**
 * Blobs (docs/architecture.md, "Blobs, files and photos"): the bytes of files and photos in a
 * [BlobStore], named by their SHA-256 within a space; uploads in the style of tus 1.0 (create,
 * append at an offset, ask for the offset, checked against the hash at the end); ranged
 * downloads; the references from entities ([BlobLinks]); quotas per account; and the
 * retention of blobs nothing refers to any more.
 *
 * Uploads in progress are files under [uploadsDir] (`<space id>/<upload id>`), whose length is
 * the offset: a chunk cut off midway keeps what arrived, and the client continues from there.
 */
public class Blobs(
    private val db: Database,
    private val store: BlobStore,
    private val uploadsDir: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val config: BlobsConfig = BlobsConfig(),
) : BlobLinks {
    private val ids = Ids(clock)
    private val log = LoggerFactory.getLogger(Blobs::class.java)

    // One server process serves an installation, so locks in memory are enough: bytes of the same
    // upload are appended one after the other, and storing a blob never races its deletion. Many
    // uploads share a lock, so none is held while the server waits for a client.
    // Two sets, because finishing an upload takes its blob's lock while holding the upload's.
    private val uploadLocks = Array(64) { Mutex() }
    private val blobLocks = Array(64) { Mutex() }

    // How many blobs are being stored in each space right now, for erasure (see [storingIn]).
    private val storing = ConcurrentHashMap<String, Int>()

    private fun lockFor(uploadId: String) = uploadLocks[Math.floorMod(uploadId.hashCode(), uploadLocks.size)]

    private fun blobLock(spaceId: String, hash: String) = blobLocks[Math.floorMod((spaceId + hash).hashCode(), blobLocks.size)]

    init {
        Files.createDirectories(uploadsDir)
    }

    // ---- uploads ----

    /**
     * Starts the upload of blob [hash] ([size] bytes) into [spaceId], or returns where it stands:
     * complete if the space has the blob already, the open upload if one exists (from this or
     * another device). The boolean is true when a new upload was made.
     */
    public suspend fun createUpload(principal: Principal, spaceId: String, hash: String, size: Long): Pair<Upload, Boolean> {
        if (size > config.maxBlobSize) {
            throw ProblemException(Problem(title = "Blob too large", status = 413, code = BlobCodes.TOO_LARGE, detail = "A blob may have at most ${config.maxBlobSize} bytes."))
        }
        val result = db.write { connection ->
            requireRole(connection, principal, spaceId, WRITERS)
            connection.queryOne("SELECT size FROM blobs WHERE space_id = ? AND hash = ?", spaceId, hash) { it.getLong(1) }?.let { stored ->
                return@write Upload(spaceId = spaceId, sha256 = hash, size = stored, offset = stored, complete = true) to false
            }
            connection.queryOne("SELECT * FROM uploads WHERE space_id = ? AND hash = ?", spaceId, hash) { uploadRow(it) }?.let { open ->
                // Another device announced the same bytes with another size: one of them is wrong.
                if (open.size != size) throw ProblemException(Problem(title = "Upload exists", status = 409, code = BlobCodes.OFFSET_MISMATCH, detail = "An upload of this blob with another size is in progress."))
                return@write open to false
            }
            config.quotaPerAccount?.let { quota ->
                val owner = ownerOf(connection, spaceId)
                val taken = owner?.let { usage(connection, it) }?.let { it.first + it.second } ?: 0
                if (taken + size > quota) {
                    throw ProblemException(
                        Problem(title = "Quota exceeded", status = 507, code = BlobCodes.QUOTA_EXCEEDED, detail = "The space's owner has ${quota - taken} of $quota bytes left."),
                    )
                }
            }
            val id = ids.next().toString()
            val now = clock.millis()
            connection.update(
                "INSERT INTO uploads (id, space_id, account_id, hash, size, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, spaceId, principal.accountId.toString(), hash, size, now, now + config.uploadTtl.toMillis(),
            )
            Upload(id, spaceId, hash, size, 0, false, Instant.ofEpochMilli(now + config.uploadTtl.toMillis()).toString()) to true
        }
        val upload = result.first
        if (result.second) withContext(Dispatchers.IO) {
            val file = fileOf(upload.spaceId, upload.id!!)
            Files.createDirectories(file.parent)
            Files.deleteIfExists(file)
            Files.createFile(file)
        }
        return upload.withOffset() to result.second
    }

    /** Where upload [id] stands. */
    public suspend fun upload(principal: Principal, id: String): Upload = db.read { connection ->
        val upload = findUpload(connection, id)
        requireRole(connection, principal, upload.spaceId, WRITERS)
        upload
    }.withOffset()

    /**
     * Appends [body] to upload [id] at [offset], which must be where the upload stands. When the
     * last byte arrives, the bytes are checked against the hash and stored as the blob. It takes at
     * most [UPLOAD_CHUNK_LIMIT] bytes.
     *
     * While no bytes come, neither a thread nor a lock is held, and after
     * [BlobsConfig.uploadIdle] the request ends; what arrived is kept, as after a lost connection.
     * Two requests that append to one upload cannot mix their bytes: the one that finds the
     * upload elsewhere than it left it ends with the same problem as a wrong [offset].
     */
    public suspend fun append(principal: Principal, id: String, offset: Long, body: ByteReadChannel): Upload {
        val upload = lockFor(id).withLock {
            upload(principal, id).also { upload ->
                if (offset != upload.offset) throw wrongOffset(upload)
                withContext(Dispatchers.IO) { fileOf(upload.spaceId, id).let { if (!it.exists()) Files.createFile(it) } }
            }
        }
        val file = fileOf(upload.spaceId, id)
        var at = offset
        while (true) {
            val bytes = body.arrived() ?: break
            // For a body that did not say how long it is; what the limit left room for is kept.
            if (at + bytes.size - offset > UPLOAD_CHUNK_LIMIT) throw PayloadTooLargeException(UPLOAD_CHUNK_LIMIT)
            whereLeft(principal, upload, at) {
                if (at + bytes.size > upload.size) {
                    withContext(Dispatchers.IO) { Files.newByteChannel(file, StandardOpenOption.WRITE).use { it.truncate(offset) } }
                    throw ProblemException(Problem(title = "Chunk too large", status = 413, code = ProblemCodes.REQUEST_TOO_LARGE, detail = "The upload takes ${upload.size - offset} more bytes."))
                }
                withContext(Dispatchers.IO) { Files.newOutputStream(file, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { it.write(bytes) } }
            }
            at += bytes.size
        }
        return whereLeft(principal, upload, at) {
            val expires = clock.millis() + config.uploadTtl.toMillis()
            db.write { it.update("UPDATE uploads SET expires_at = ? WHERE id = ?", expires, id) }
            if (at < upload.size) upload.copy(offset = at, expiresAt = Instant.ofEpochMilli(expires).toString()) else finish(upload, file)
        }
    }

    /**
     * The bytes that have arrived, at most [WRITE_SIZE] of them, or null at the end; waits for the
     * first of them. None for [BlobsConfig.uploadIdle] is a 400 problem. The array is made only
     * once there is something to put into it, so a request that waits costs next to nothing.
     */
    private suspend fun ByteReadChannel.arrived(): ByteArray? {
        val more = withTimeoutOrNull(config.uploadIdle.toMillis()) { awaitContent() } ?: throw ProblemException(
            Problem(
                title = "Upload stalled",
                status = 400,
                code = ProblemCodes.REQUEST_INVALID,
                detail = "No bytes came for ${config.uploadIdle.toSeconds()} seconds. What arrived is kept; ask for the offset and continue there.",
            ),
            // The rest of the chunk may still come on this connection, so it takes no other request.
            headers = mapOf(HttpHeaders.Connection to "close"),
        )
        if (!more) return null
        var bytes = ByteArray(0)
        readAvailable(1) { source -> source.readByteArray(minOf(source.size, WRITE_SIZE).toInt()).also { bytes = it }.size }
        return bytes
    }

    /** Runs [block] under the lock of [upload] if it still stands [at], where this request left it. */
    private suspend fun <T> whereLeft(principal: Principal, upload: Upload, at: Long, block: suspend () -> T): T = lockFor(upload.id!!).withLock {
        val file = fileOf(upload.spaceId, upload.id)
        val stands = withContext(Dispatchers.IO) { file.exists() && file.fileSize() == at }
        // Another request sent these bytes meanwhile, or finished the upload or cancelled it (then this is a 404).
        if (!stands) throw wrongOffset(upload(principal, upload.id))
        block()
    }

    private fun wrongOffset(upload: Upload) = ProblemException(
        Problem(title = "Wrong offset", status = 409, code = BlobCodes.OFFSET_MISMATCH, detail = "The upload stands at ${upload.offset}."),
        headers = mapOf(UPLOAD_OFFSET to upload.offset.toString()),
    )

    private suspend fun finish(upload: Upload, file: Path): Upload {
        val actual = withContext(Dispatchers.IO) { sha256Of(file) }
        if (actual != upload.sha256) {
            db.write { it.update("DELETE FROM uploads WHERE id = ?", upload.id) }
            withContext(Dispatchers.IO) { file.deleteIfExists() }
            throw ProblemException(
                Problem(title = "Checksum mismatch", status = 422, code = BlobCodes.CHECKSUM_MISMATCH, detail = "The bytes do not have the announced SHA-256; the upload was discarded."),
            )
        }
        blobLock(upload.spaceId, upload.sha256).withLock {
            storingIn(upload.spaceId) {
                store.put(upload.spaceId, upload.sha256, file)
                db.write { connection ->
                    val exists = connection.queryOne("SELECT 1 FROM blobs WHERE space_id = ? AND hash = ?", upload.spaceId, upload.sha256) { true } ?: false
                    if (!exists) {
                        val now = clock.millis()
                        // Unreferenced until an entity names it; the client pushes that entity next.
                        connection.update(
                            "INSERT INTO blobs (space_id, hash, size, created_at, unreferenced_since) VALUES (?, ?, ?, ?, ?)",
                            upload.spaceId, upload.sha256, upload.size, now, now,
                        )
                    }
                    connection.update("DELETE FROM uploads WHERE id = ?", upload.id)
                }
            }
        }
        withContext(Dispatchers.IO) { file.deleteIfExists() }
        return upload.copy(offset = upload.size, complete = true, expiresAt = null)
    }

    /**
     * Runs [block], which stores a blob's bytes in [spaceId] and then its row. The two are not one
     * step, so the space can be deleted in between, and bytes that arrive after the store deleted
     * the space would stay in it. So while this runs, [forgetSpaces] leaves its note in place, and
     * what is noted once the block is through is deleted here. A space that is gone is a 404.
     */
    private suspend fun <T> storingIn(spaceId: String, block: suspend () -> T): T {
        // Counted before the space is looked up: a deletion this does not see yet sees the count.
        storing.merge(spaceId, 1, Int::plus)
        try {
            if (isGone(spaceId)) throw notFound("The space is gone.")
            return block()
        } catch (e: Exception) {
            if (e is CancellationException || e is ProblemException || !isGone(spaceId)) throw e
            throw notFound("The space is gone.")
        } finally {
            storing.computeIfPresent(spaceId) { _, count -> if (count > 1) count - 1 else null }
            // Also when the client went away meanwhile.
            withContext(NonCancellable) { if (isGone(spaceId)) forgetSpaces(listOf(spaceId)) }
        }
    }

    /** Whether [spaceId] was deleted; false when the database does not say, as the note stays then. */
    private suspend fun isGone(spaceId: String): Boolean = try {
        db.read { connection -> connection.queryOne("SELECT 1 FROM spaces WHERE id = ?", spaceId) { true } } == null
    } catch (e: SQLException) {
        log.warn("Whether a space still exists could not be read", e)
        false
    }

    /** Cancels upload [id] and drops what it received. */
    public suspend fun cancel(principal: Principal, id: String): Unit = lockFor(id).withLock {
        val upload = upload(principal, id)
        db.write { it.update("DELETE FROM uploads WHERE id = ?", id) }
        withContext(Dispatchers.IO) { fileOf(upload.spaceId, id).deleteIfExists() }
    }

    private fun fileOf(spaceId: String, uploadId: String): Path = uploadsDir.resolve(spaceId).resolve(uploadId)

    private suspend fun Upload.withOffset(): Upload {
        if (complete) return this
        val file = fileOf(spaceId, id!!)
        return copy(offset = withContext(Dispatchers.IO) { if (file.exists()) file.fileSize() else 0 })
    }

    private fun findUpload(connection: Connection, id: String): Upload =
        connection.queryOne("SELECT * FROM uploads WHERE id = ?", id) { uploadRow(it) } ?: throw notFound("No such upload.")

    private fun uploadRow(row: java.sql.ResultSet) = Upload(
        id = row.getString("id"),
        spaceId = row.getString("space_id"),
        sha256 = row.getString("hash"),
        size = row.getLong("size"),
        offset = 0,
        complete = false,
        expiresAt = Instant.ofEpochMilli(row.getLong("expires_at")).toString(),
    )

    // ---- blobs the server makes ----

    /** Throws unless [principal] may write blobs into [spaceId] (owner or editor). */
    public suspend fun requireWriter(principal: Principal, spaceId: String): Unit = db.read { connection ->
        requireRole(connection, principal, spaceId, WRITERS)
    }

    /**
     * Stores [bytes] that the server made for [principal] (a thumbnail) as a blob of [spaceId],
     * and returns its SHA-256. Like an upload it counts against the owner's quota and stays
     * unreferenced, so it is collected after the grace period unless an entity names it.
     */
    public suspend fun storeBytes(principal: Principal, spaceId: String, bytes: ByteArray): String {
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val size = bytes.size.toLong()
        return blobLock(spaceId, hash).withLock {
            val stored = db.read { connection ->
                requireRole(connection, principal, spaceId, WRITERS)
                val exists = connection.queryOne("SELECT 1 FROM blobs WHERE space_id = ? AND hash = ?", spaceId, hash) { true } ?: false
                if (!exists) {
                    config.quotaPerAccount?.let { quota ->
                        val taken = ownerOf(connection, spaceId)?.let { usage(connection, it) }?.let { it.first + it.second } ?: 0
                        if (taken + size > quota) {
                            throw ProblemException(
                                Problem(title = "Quota exceeded", status = 507, code = BlobCodes.QUOTA_EXCEEDED, detail = "The space's owner has ${quota - taken} of $quota bytes left."),
                            )
                        }
                    }
                }
                exists
            }
            if (stored) {
                // Made again for a client that will name it: give it the whole grace period anew.
                val now = clock.millis()
                db.write { it.update("UPDATE blobs SET unreferenced_since = ? WHERE space_id = ? AND hash = ? AND unreferenced_since IS NOT NULL", now, spaceId, hash) }
                return@withLock hash
            }
            val file = withContext(Dispatchers.IO) {
                val dir = uploadsDir.resolve(spaceId)
                Files.createDirectories(dir)
                Files.createTempFile(dir, "made-", ".blob").also { Files.write(it, bytes) }
            }
            storingIn(spaceId) {
                try {
                    store.put(spaceId, hash, file)
                } finally {
                    withContext(Dispatchers.IO) { file.deleteIfExists() }
                }
                db.write { connection ->
                    val exists = connection.queryOne("SELECT 1 FROM blobs WHERE space_id = ? AND hash = ?", spaceId, hash) { true } ?: false
                    if (!exists) {
                        val now = clock.millis()
                        connection.update(
                            "INSERT INTO blobs (space_id, hash, size, created_at, unreferenced_since) VALUES (?, ?, ?, ?, ?)",
                            spaceId, hash, size, now, now,
                        )
                    }
                }
            }
            hash
        }
    }

    // ---- downloads ----

    /** The size of blob [hash] of [spaceId], if the account may read it. */
    public suspend fun sizeOf(principal: Principal, spaceId: String, hash: String): Long = db.read { connection ->
        requireRole(connection, principal, spaceId, READERS)
        connection.queryOne("SELECT size FROM blobs WHERE space_id = ? AND hash = ?", spaceId, hash) { it.getLong(1) }
            ?: throw notFound("The space has no such blob.")
    }

    /** Opens [length] bytes of a blob from [offset]; check access with [sizeOf] first. */
    public suspend fun open(spaceId: String, hash: String, offset: Long, length: Long): InputStream = store.open(spaceId, hash, offset, length)

    /**
     * Runs [block] with blob [hash] of [spaceId] ([size] bytes) as a file to read and seek in,
     * so that work on a large blob (decoding a picture) keeps it out of memory. A file store
     * hands its own file; from any other store the bytes are copied to a file beside the uploads,
     * which is deleted afterwards. Check access with [sizeOf] first.
     */
    public suspend fun <T> withFile(spaceId: String, hash: String, size: Long, block: suspend (Path) -> T): T {
        store.file(spaceId, hash)?.let { return block(it) }
        val copy = withContext(Dispatchers.IO) {
            val dir = uploadsDir.resolve(spaceId)
            Files.createDirectories(dir)
            Files.createTempFile(dir, "read-", ".blob").also { file ->
                try {
                    store.open(spaceId, hash, 0, size).use { Files.copy(it, file, StandardCopyOption.REPLACE_EXISTING) }
                } catch (e: Throwable) {
                    file.deleteIfExists()
                    throw e
                }
            }
        }
        try {
            return block(copy)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { copy.deleteIfExists() }
        }
    }

    // ---- quota ----

    /** What the spaces [principal]'s account owns hold, and its quota. */
    public suspend fun storage(principal: Principal): Storage = db.read { connection ->
        val (used, pending) = usage(connection, principal.accountId.toString())
        Storage(used, pending, config.quotaPerAccount)
    }

    /** The bytes of stored blobs and of uploads in progress in the spaces [accountId] owns. */
    private fun usage(connection: Connection, accountId: String): Pair<Long, Long> {
        val used = connection.queryOne(
            "SELECT COALESCE(SUM(b.size), 0) FROM blobs b JOIN space_members m ON m.space_id = b.space_id WHERE m.account_id = ? AND m.role = 'owner'",
            accountId,
        ) { it.getLong(1) } ?: 0
        val pending = connection.queryOne(
            "SELECT COALESCE(SUM(u.size), 0) FROM uploads u JOIN space_members m ON m.space_id = u.space_id WHERE m.account_id = ? AND m.role = 'owner'",
            accountId,
        ) { it.getLong(1) } ?: 0
        return used to pending
    }

    private fun ownerOf(connection: Connection, spaceId: String): String? =
        connection.queryOne("SELECT account_id FROM space_members WHERE space_id = ? AND role = 'owner'", spaceId) { it.getString(1) }

    // ---- references (the sync engine's side) ----

    override fun missing(connection: Connection, spaceId: String, hashes: Collection<String>): Set<String> {
        if (hashes.isEmpty()) return emptySet()
        val stored = connection.queryList(
            "SELECT hash FROM blobs WHERE space_id = ? AND hash IN (${hashes.joinToString { "?" }})",
            spaceId, *hashes.toTypedArray(),
        ) { it.getString(1) }.toSet()
        return hashes.toSet() - stored
    }

    override fun linked(connection: Connection, spaceId: String, hashes: Collection<String>) {
        for (hash in hashes) connection.update("UPDATE blobs SET unreferenced_since = NULL WHERE space_id = ? AND hash = ?", spaceId, hash)
    }

    override fun unlinked(connection: Connection, spaceId: String, hashes: Collection<String>, now: Long) {
        for (hash in hashes) {
            connection.update(
                """UPDATE blobs SET unreferenced_since = ? WHERE space_id = ? AND hash = ?
                   AND NOT EXISTS (SELECT 1 FROM entity_blobs r WHERE r.space_id = ? AND r.hash = ?)""",
                now, spaceId, hash, spaceId, hash,
            )
        }
    }

    override fun spaceDeleted(connection: Connection, spaceId: String) {
        connection.update("INSERT INTO erased_spaces (space_id, erased_at) VALUES (?, ?)", spaceId, clock.millis())
    }

    // ---- retention ----

    /**
     * Deletes the blobs nothing has referred to since before [olderThan] (the grace period lets
     * a device push the entity after its upload, or undo a deletion), and returns how many.
     */
    public suspend fun collect(olderThan: Instant): Int {
        val candidates = db.read { connection ->
            connection.queryList(
                "SELECT space_id, hash FROM blobs WHERE unreferenced_since IS NOT NULL AND unreferenced_since < ?",
                olderThan.toEpochMilli(),
            ) { it.getString(1) to it.getString(2) }
        }
        var deleted = 0
        for ((space, hash) in candidates) {
            blobLock(space, hash).withLock {
                val gone = db.write { connection ->
                    connection.update(
                        """DELETE FROM blobs WHERE space_id = ? AND hash = ? AND unreferenced_since IS NOT NULL AND unreferenced_since < ?
                           AND NOT EXISTS (SELECT 1 FROM entity_blobs r WHERE r.space_id = ? AND r.hash = ?)""",
                        space, hash, olderThan.toEpochMilli(), space, hash,
                    )
                }
                if (gone > 0) {
                    store.delete(space, hash)
                    deleted++
                }
            }
        }
        return deleted
    }

    /**
     * Drops uploads that received nothing since their expiry, and upload files that no upload
     * owns any more (their space or account was erased); returns how many uploads expired.
     */
    public suspend fun expireUploads(now: Instant = clock.instant()): Int {
        val expired = db.write { connection ->
            val rows = connection.queryList("SELECT id, space_id FROM uploads WHERE expires_at < ?", now.toEpochMilli()) { it.getString(1) to it.getString(2) }
            rows.forEach { connection.update("DELETE FROM uploads WHERE id = ?", it.first) }
            rows
        }
        withContext(Dispatchers.IO) { expired.forEach { (id, space) -> fileOf(space, id).deleteIfExists() } }
        val open = db.read { connection -> connection.queryList("SELECT id FROM uploads") { it.getString(1) }.toSet() }
        withContext(Dispatchers.IO) {
            if (!uploadsDir.isDirectory()) return@withContext
            for (spaceDir in uploadsDir.listDirectoryEntries()) {
                if (!spaceDir.isDirectory()) continue
                for (file in spaceDir.listDirectoryEntries()) {
                    // A file younger than an hour may belong to an upload made after the query above.
                    val old = Files.getLastModifiedTime(file).toInstant().isBefore(now.minus(Duration.ofHours(1)))
                    if (file.name !in open && old) lockFor(file.name).withLock { file.deleteIfExists() }
                }
                runCatching { Files.deleteIfExists(spaceDir) }
            }
        }
        return expired.size
    }

    // ---- export and erasure ----

    /** The uploads in progress that [principal]'s account started, for the export. */
    public suspend fun uploadsOf(principal: Principal): List<ExportedUpload> = db.read { connection ->
        connection.queryList("SELECT * FROM uploads WHERE account_id = ? ORDER BY created_at, id", principal.accountId.toString()) { row ->
            uploadRow(row) to Instant.ofEpochMilli(row.getLong("created_at")).toString()
        }
    }.map { (upload, createdAt) ->
        ExportedUpload(upload.id!!, upload.spaceId, upload.sha256, upload.size, upload.withOffset().offset, createdAt, upload.expiresAt!!)
    }

    /** Every blob of [spaceId], for the export. */
    public suspend fun blobsOf(spaceId: String): List<BlobInfo> = db.read { connection ->
        connection.queryList("SELECT hash, size, created_at, unreferenced_since FROM blobs WHERE space_id = ? ORDER BY created_at, hash", spaceId) {
            BlobInfo(it.getString(1), it.getLong(2), Instant.ofEpochMilli(it.getLong(3)).toString(), it.getObject(4) == null)
        }
    }

    /**
     * After [spaceIds] were deleted from the database (erasure), deletes their bytes and uploads,
     * and then the note of them that [spaceDeleted] made; returns how many are done. A failure is
     * logged, not thrown: the account is gone, and [forgetErased] tries again by the note.
     */
    public suspend fun forgetSpaces(spaceIds: Collection<String>): Int {
        var done = 0
        for (space in spaceIds) {
            // Asked before deleting: a blob on its way may arrive after it (see [storingIn]).
            val more = storing.containsKey(space)
            try {
                store.deleteSpace(space)
                withContext(Dispatchers.IO) { deleteTree(uploadsDir.resolve(space)) }
                if (!more) done += db.write { it.update("DELETE FROM erased_spaces WHERE space_id = ?", space) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Deleting the blobs of an erased space failed; the retention job tries again", e)
            }
        }
        return done
    }

    /** Deletes the bytes of erased spaces that are still in the store; the retention job calls it. Returns how many spaces are done. */
    public suspend fun forgetErased(): Int =
        forgetSpaces(db.read { connection -> connection.queryList("SELECT space_id FROM erased_spaces ORDER BY erased_at, space_id") { it.getString(1) } })

    /** Whether the store answers. */
    public suspend fun isReady(): Boolean = store.isReady()

    // ---- helpers ----

    private fun requireRole(connection: Connection, principal: Principal, spaceId: String, roles: Set<String>) {
        val role = connection.queryOne(
            "SELECT role FROM space_members WHERE space_id = ? AND account_id = ?",
            spaceId, principal.accountId.toString(),
        ) { it.getString(1) }
        if (role == null || role !in roles) {
            throw ProblemException(Problem(title = "No access", status = 403, code = SyncCodes.NO_ACCESS, detail = "The account cannot use this space's blobs."))
        }
    }

    private fun notFound(detail: String) = ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = detail))

    public companion object {
        /** The header that says where an upload stands (as in tus 1.0). */
        public const val UPLOAD_OFFSET: String = "Upload-Offset"

        /** What an upload writes to its file at once, at most. */
        private const val WRITE_SIZE = 64L * 1024

        private val WRITERS = setOf("owner", "editor")
        private val READERS = setOf("owner", "editor", "viewer")

        /** The SHA-256 of [file] in lowercase hex. */
        public fun sha256Of(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }
    }
}
