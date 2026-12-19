package dev.kpui.backend.blobs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.deleteIfExists
import java.time.Duration as JavaDuration

/** Where an S3-compatible store is and how to sign in to it. */
public data class S3Config(
    /** The service's URL, for example `https://fsn1.your-objectstorage.com` or `http://garage:3900`. */
    val endpoint: String,
    val region: String,
    val bucket: String,
    val accessKey: String,
    val secretKey: String,
    /** Keys under this prefix (`kpui/`), so that a bucket can hold other things too. */
    val prefix: String = "",
    /** `https://endpoint/bucket/key` instead of `https://bucket.endpoint/key`. */
    val pathStyle: Boolean = true,
) {
    override fun toString(): String = "S3Config(endpoint=$endpoint, region=$region, bucket=$bucket, prefix=$prefix, pathStyle=$pathStyle)"
}

/**
 * Blobs in an S3-compatible object store (Hetzner Object Storage, Garage, SeaweedFS, AWS S3),
 * keyed `<prefix><space id>/<hash>`. It speaks the five calls it needs over the JDK's HTTP
 * client, signed with AWS Signature Version 4, instead of pulling in an SDK of many megabytes.
 * Payloads are sent as `UNSIGNED-PAYLOAD`: their integrity is the blob's own SHA-256, checked
 * before they are stored. Objects go up in one request, which S3 allows up to 5 GiB.
 */
public class S3BlobStore(private val config: S3Config, private val clock: Clock = Clock.systemUTC()) : BlobStore {
    private val http = HttpClient.newBuilder().connectTimeout(JavaDuration.ofSeconds(10)).build()
    private val endpoint = URI.create(config.endpoint.trimEnd('/'))

    private fun key(spaceId: String, hash: String) = "${config.prefix}$spaceId/$hash"

    override suspend fun put(spaceId: String, hash: String, file: Path): Unit = withContext(Dispatchers.IO) {
        val response = send("PUT", key(spaceId, hash), body = HttpRequest.BodyPublishers.ofFile(file), handler = HttpResponse.BodyHandlers.discarding())
        check("PUT", response.statusCode(), 200)
        file.deleteIfExists()
    }

    override suspend fun open(spaceId: String, hash: String, offset: Long, length: Long): InputStream = withContext(Dispatchers.IO) {
        // S3 refuses a range of an empty object; there is nothing to read anyway.
        if (length == 0L) return@withContext InputStream.nullInputStream()
        val response = send(
            "GET", key(spaceId, hash),
            headers = mapOf("Range" to "bytes=$offset-${offset + length - 1}"),
            handler = HttpResponse.BodyHandlers.ofInputStream(),
        )
        if (response.statusCode() == 404) {
            response.body().close()
            throw NoSuchFileException(key(spaceId, hash))
        }
        if (response.statusCode() != 200 && response.statusCode() != 206) {
            response.body().close()
            throw IOException("S3 GET answered ${response.statusCode()}")
        }
        val body = response.body()
        // A store that ignores ranges sends the whole object: skip to the offset ourselves.
        if (response.statusCode() == 200 && offset > 0) body.skipNBytes(offset)
        BoundedInputStream(body, length)
    }

    override suspend fun delete(spaceId: String, hash: String): Unit = withContext(Dispatchers.IO) {
        val response = send("DELETE", key(spaceId, hash), handler = HttpResponse.BodyHandlers.discarding())
        check("DELETE", response.statusCode(), 204, 200, 404)
    }

    override suspend fun deleteSpace(spaceId: String): Unit = withContext(Dispatchers.IO) {
        val prefix = "${config.prefix}$spaceId/"
        var token: String? = null
        do {
            val query = buildMap {
                put("list-type", "2")
                put("prefix", prefix)
                token?.let { put("continuation-token", it) }
            }
            val response = send("GET", null, query = query, handler = HttpResponse.BodyHandlers.ofString())
            check("LIST", response.statusCode(), 200)
            val xml = response.body()
            for (key in KEY.findAll(xml).map { unescapeXml(it.groupValues[1]) }) {
                val deleted = send("DELETE", key, handler = HttpResponse.BodyHandlers.discarding())
                check("DELETE", deleted.statusCode(), 204, 200, 404)
            }
            token = if (xml.contains("<IsTruncated>true</IsTruncated>")) NEXT.find(xml)?.groupValues?.get(1)?.let(::unescapeXml) else null
        } while (token != null)
    }

    override suspend fun isReady(): Boolean = withContext(Dispatchers.IO) {
        try {
            send("HEAD", null, handler = HttpResponse.BodyHandlers.discarding(), timeout = JavaDuration.ofSeconds(5)).statusCode() == 200
        } catch (e: IOException) {
            false
        }
    }

    private fun check(operation: String, status: Int, vararg expected: Int) {
        if (status !in expected) throw IOException("S3 $operation answered $status")
    }

    /** One signed request; [key] null addresses the bucket itself. */
    private fun <T> send(
        method: String,
        key: String?,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        body: HttpRequest.BodyPublisher = HttpRequest.BodyPublishers.noBody(),
        handler: HttpResponse.BodyHandler<T>,
        timeout: JavaDuration = JavaDuration.ofMinutes(10),
    ): HttpResponse<T> {
        val bucketPath = if (config.pathStyle) "/" + encode(config.bucket) else ""
        val path = bucketPath + "/" + (key?.split('/')?.joinToString("/") { encode(it) } ?: "")
        val host = if (config.pathStyle) endpoint.host else "${config.bucket}.${endpoint.host}"
        val hostHeader = if (endpoint.port == -1) host else "$host:${endpoint.port}"
        val canonicalQuery = query.entries.sortedBy { it.key }.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
        val uri = URI.create("${endpoint.scheme}://$hostHeader$path" + if (canonicalQuery.isEmpty()) "" else "?$canonicalQuery")

        val now = clock.instant()
        val amzDate = AMZ_DATE.format(now)
        val day = amzDate.substring(0, 8)
        val signed = sortedMapOf("host" to hostHeader, "x-amz-content-sha256" to UNSIGNED, "x-amz-date" to amzDate)
        val signedNames = signed.keys.joinToString(";")
        val canonicalRequest = listOf(
            method, path, canonicalQuery,
            signed.entries.joinToString("") { "${it.key}:${it.value}\n" },
            signedNames, UNSIGNED,
        ).joinToString("\n")
        val scope = "$day/${config.region}/s3/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n${hex(sha256(canonicalRequest.toByteArray()))}"
        var signingKey = hmac(("AWS4" + config.secretKey).toByteArray(), day)
        for (part in listOf(config.region, "s3", "aws4_request")) signingKey = hmac(signingKey, part)
        val signature = hex(hmac(signingKey, stringToSign))

        val request = HttpRequest.newBuilder(uri)
            .method(method, body)
            .timeout(timeout)
            .header("x-amz-content-sha256", UNSIGNED)
            .header("x-amz-date", amzDate)
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=${config.accessKey}/$scope, SignedHeaders=$signedNames, Signature=$signature")
        headers.forEach { (name, value) -> request.header(name, value) }
        return http.send(request.build(), handler)
    }

    private companion object {
        const val UNSIGNED = "UNSIGNED-PAYLOAD"
        val AMZ_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        val KEY = Regex("<Key>([^<]*)</Key>")
        val NEXT = Regex("<NextContinuationToken>([^<]*)</NextContinuationToken>")

        /** RFC 3986 percent-encoding, as Signature Version 4 wants it (spaces as %20, `~` kept). */
        fun encode(text: String): String =
            URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

        fun unescapeXml(text: String) = text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        fun hmac(key: ByteArray, data: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data.toByteArray())

        fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)
    }
}
