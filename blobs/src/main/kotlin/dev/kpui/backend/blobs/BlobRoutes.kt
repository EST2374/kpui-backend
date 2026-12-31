package dev.kpui.backend.blobs

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Scopes
import dev.kpui.backend.auth.TokenAccess
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.validate
import dev.kpui.backend.sync.SyncEngine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** The largest chunk of one `PATCH` of an upload; larger files go up in several. */
public const val UPLOAD_CHUNK_LIMIT: Long = 64L * 1024 * 1024

/** The path prefix of the upload routes, which keep to [UPLOAD_CHUNK_LIMIT] themselves. */
public const val UPLOADS_PATH: String = "/api/v1/uploads/"

/**
 * The routes of the contract's `blobs` tag: creating, continuing and cancelling uploads, the
 * download of a blob with ranges, and the account's storage.
 */
public fun Blobs.install(routing: Route, auth: Auth) {
    val blobs = this
    routing.route("/api/v1") {
        authenticated(auth, limitPerSession = true, tokens = TokenAccess.scoped(Scopes.SYNC_READ, Scopes.SYNC_WRITE)) {
            post("/spaces/{space_id}/uploads") {
                val spaceId = call.parameters["space_id"]!!
                val request = call.receive<UploadRequest>()
                validate {
                    check("space_id", isUuid(spaceId)) { "must be a UUID" }
                    check("sha256", SyncEngine.SHA256.matches(request.sha256)) { "must be a SHA-256 in lowercase hex" }
                    check("size", request.size >= 0) { "must not be negative" }
                }
                val (upload, created) = blobs.createUpload(call.principal, spaceId, request.sha256, request.size)
                call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK, upload)
            }
        }
        authenticated(auth, tokens = TokenAccess.scoped(Scopes.SYNC_READ, Scopes.SYNC_WRITE)) {
            get("/uploads/{upload_id}") {
                val id = uploadId(call.parameters["upload_id"]!!)
                val upload = blobs.upload(call.principal, id)
                call.response.header(Blobs.UPLOAD_OFFSET, upload.offset.toString())
                call.respond(upload)
            }
            patch("/uploads/{upload_id}") {
                val id = uploadId(call.parameters["upload_id"]!!)
                val offset = call.request.headers[Blobs.UPLOAD_OFFSET]?.toLongOrNull()
                validate { check(Blobs.UPLOAD_OFFSET, offset != null && offset >= 0) { "must be the offset the chunk starts at" } }
                call.request.contentLength()?.let { if (it > UPLOAD_CHUNK_LIMIT) throw PayloadTooLargeException(UPLOAD_CHUNK_LIMIT) }
                val upload = blobs.append(call.principal, id, offset!!, call.receiveChannel())
                call.response.header(Blobs.UPLOAD_OFFSET, upload.offset.toString())
                call.respond(upload)
            }
            delete("/uploads/{upload_id}") {
                blobs.cancel(call.principal, uploadId(call.parameters["upload_id"]!!))
                call.respond(HttpStatusCode.NoContent)
            }
            get("/spaces/{space_id}/blobs/{sha256}") {
                val spaceId = call.parameters["space_id"]!!
                val hash = call.parameters["sha256"]!!
                validate {
                    check("space_id", isUuid(spaceId)) { "must be a UUID" }
                    check("sha256", SyncEngine.SHA256.matches(hash)) { "must be a SHA-256 in lowercase hex" }
                }
                val size = blobs.sizeOf(call.principal, spaceId, hash)
                val etag = "\"$hash\""
                call.response.header(HttpHeaders.ETag, etag)
                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                // The name is the content's hash, so the bytes behind it never change.
                call.response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
                if (call.request.headers[HttpHeaders.IfNoneMatch]?.split(',')?.any { it.trim() == etag || it.trim() == "*" } == true) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                val range = when (val parsed = parseRange(call.request.headers[HttpHeaders.Range], size)) {
                    Range.Unsatisfiable -> throw ProblemException(
                        Problem(title = "Range not satisfiable", status = 416, code = BlobCodes.RANGE_NOT_SATISFIABLE, detail = "The blob has $size bytes."),
                        headers = mapOf(HttpHeaders.ContentRange to "bytes */$size"),
                    )
                    is Range.Bytes -> parsed
                    null -> null
                }
                val offset = range?.first ?: 0
                val length = range?.let { it.last - it.first + 1 } ?: size
                if (range != null) call.response.header(HttpHeaders.ContentRange, "bytes ${range.first}-${range.last}/$size")
                val input = blobs.open(spaceId, hash, offset, length)
                call.respond(object : OutgoingContent.WriteChannelContent() {
                    override val contentLength: Long = length
                    override val contentType: ContentType = ContentType.Application.OctetStream
                    override val status: HttpStatusCode = if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK

                    override suspend fun writeTo(channel: ByteWriteChannel) {
                        input.use { stream ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = withContext(Dispatchers.IO) { stream.read(buffer) }
                                if (n < 0) break
                                channel.writeFully(buffer, 0, n)
                            }
                        }
                    }
                })
            }
            get("/account/storage") {
                call.respond(blobs.storage(call.principal))
            }
        }
    }
}

private fun isUuid(text: String) = text.length == 36 && runCatching { UUID.fromString(text) }.isSuccess

/** An upload id from the path; an id that cannot exist is simply not found. */
private fun uploadId(text: String): String {
    if (!isUuid(text)) throw ProblemException(Problem(title = "Not found", status = 404, code = dev.kpui.backend.core.ProblemCodes.NOT_FOUND, detail = "No such upload."))
    return text
}

/** What a `Range` header asks of a blob. */
internal sealed interface Range {
    /** Bytes [first] to [last], both included. */
    data class Bytes(val first: Long, val last: Long) : Range

    /** A range the blob cannot serve: 416. */
    data object Unsatisfiable : Range
}

/**
 * Parses [header] for a blob of [size] bytes: one range of `bytes=a-b`, `bytes=a-` or
 * `bytes=-n`. Several ranges or a malformed header are ignored (null: the whole blob), as
 * RFC 9110 allows.
 */
internal fun parseRange(header: String?, size: Long): Range? {
    val spec = header?.trim()?.takeIf { it.startsWith("bytes=") }?.removePrefix("bytes=")?.trim() ?: return null
    if (',' in spec) return null
    val dash = spec.indexOf('-').takeIf { it >= 0 } ?: return null
    val start = spec.substring(0, dash).trim()
    val end = spec.substring(dash + 1).trim()
    if (start.isEmpty()) {
        val suffix = end.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        if (suffix == 0L || size == 0L) return Range.Unsatisfiable
        return Range.Bytes(maxOf(0, size - suffix), size - 1)
    }
    val first = start.toLongOrNull()?.takeIf { it >= 0 } ?: return null
    val last = if (end.isEmpty()) size - 1 else end.toLongOrNull()?.takeIf { it >= first } ?: return null
    if (first >= size) return Range.Unsatisfiable
    return Range.Bytes(first, minOf(last, size - 1))
}
