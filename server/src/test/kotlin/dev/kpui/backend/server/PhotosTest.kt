package dev.kpui.backend.server

import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.blobs.BlobStore
import dev.kpui.backend.blobs.FileBlobStore
import dev.kpui.backend.blobs.Upload
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.photos.PhotoAnalysis
import dev.kpui.backend.photos.PhotoCodes
import dev.kpui.backend.photos.PhotosConfig
import dev.kpui.backend.photos.TestExif
import dev.kpui.backend.photos.TestPictures
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.sync.SpaceInvitation
import dev.kpui.backend.sync.SpaceView
import dev.kpui.backend.sync.SyncCodes
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put as httpPut
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.encodeToString
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Photos (B9): the server reads a plaintext picture and stores its thumbnails as blobs of the
 * space; a `photos` entity that names them keeps them, and thumbnails nobody names are
 * collected like any blob.
 */
class PhotosTest {
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.signIn(username: String = "alice"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.upload(session: SessionView, bytes: ByteArray, space: String = session.account.personalSpaceId): String {
        val hash = sha256(bytes)
        val upload = client.post("/api/v1/spaces/$space/uploads") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"sha256":"$hash","size":${bytes.size}}""")
        }.body<Upload>()
        if (!upload.complete) {
            val done = client.patch("/api/v1/uploads/${upload.id}") {
                bearerAuth(session.accessToken)
                header("Upload-Offset", "0")
                contentType(ContentType("application", "offset+octet-stream"))
                setBody(bytes)
            }.body<Upload>()
            assertTrue(done.complete)
        }
        return hash
    }

    private suspend fun ServerTest.analyze(token: String, space: String, hash: String): HttpResponse =
        client.post("/api/v1/spaces/$space/blobs/$hash/analysis") { bearerAuth(token) }

    private suspend fun ServerTest.put(session: SessionView, collection: String, id: String, payload: String, refs: List<String> = emptyList()): MutationResult =
        client.post("/api/v1/sync/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody(
                """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"${session.account.personalSpaceId}","collection":"$collection",
                   "id":"$id","op":"put","base_rev":null,"payload":$payload,"blob_refs":[${refs.joinToString { "\"$it\"" }}]}]}""",
            )
        }.body<PushResponse>().results.single()

    /** Whether the blob is stored, asked with a new session: the clock may have moved past the old one's. */
    private suspend fun ServerTest.stored(hash: String): Boolean {
        val session = signIn()
        return client.get("/api/v1/spaces/${session.account.personalSpaceId}/blobs/$hash") { bearerAuth(session.accessToken) }.status == HttpStatusCode.OK
    }

    private val camera = TestExif(
        make = "samsung",
        model = "Galaxy S24",
        orientation = 6,
        dateTimeOriginal = "2026:05:01 14:03:22",
        offset = "+02:00",
        latitude = 48.2082,
        longitude = 16.3738,
        altitude = 171.0,
    )

    @Test
    fun aPictureIsAnalysedAndItsPhotoKeepsTheThumbnails() = serverTest {
        val phone = signIn()
        val space = phone.account.personalSpaceId
        val original = upload(phone, TestPictures.jpeg(2000, 1500, camera))

        val response = analyze(phone.accessToken, space, original)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val analysis = response.body<PhotoAnalysis>()
        assertEquals("image/jpeg", analysis.mediaType)
        assertEquals(2000 to 1500, analysis.width to analysis.height)
        assertEquals(6, analysis.orientation)
        assertEquals("2026-05-01T14:03:22+02:00", analysis.takenAt)
        assertEquals(PhotoAnalysis.Camera("samsung", "Galaxy S24"), analysis.camera)
        val location = assertNotNull(analysis.location)
        assertEquals(48.2082, location.latitude, 1e-4)
        assertEquals(171.0, location.altitude!!, 1e-6)
        // Upright: the stored landscape is a portrait on screen.
        val small = analysis.thumbnails.small
        val large = analysis.thumbnails.large
        assertEquals(300 to 400, small.width to small.height)
        assertEquals(1200 to 1600, large.width to large.height)
        val download = client.get("/api/v1/spaces/$space/blobs/${large.sha256}") { bearerAuth(phone.accessToken) }
        assertEquals(large.size, download.bodyAsBytes().size.toLong())
        assertEquals(1200, ImageIO.read(ByteArrayInputStream(download.bodyAsBytes())).width)

        // Asking again makes nothing new.
        assertEquals(analysis, analyze(phone.accessToken, space, original).body<PhotoAnalysis>())

        // The client writes the answer into the payload and names all three blobs.
        val photo = UUID.randomUUID().toString()
        val payload = """{"sha256":"$original","size":${TestPictures.jpeg(2000, 1500, camera).size},"media_type":"${analysis.mediaType}",
            "taken_at":"${analysis.takenAt}","width":${analysis.width},"height":${analysis.height},"orientation":${analysis.orientation},
            "camera":${KpuiJson.encodeToString(analysis.camera)},"location":${KpuiJson.encodeToString(analysis.location)},
            "thumbnails":${KpuiJson.encodeToString(analysis.thumbnails)}}"""
        val created = put(phone, "photos", photo, payload, listOf(original, small.sha256, large.sha256))
        assertEquals(MutationResult.APPLIED, created.status, created.problem?.toString())

        // An album holds it through an album_photos entity.
        val album = UUID.randomUUID().toString()
        assertEquals(MutationResult.APPLIED, put(phone, "albums", album, """{"name":"Wien","cover_photo_id":"$photo"}""").status)
        val member = UUID.nameUUIDFromBytes((album + photo).toByteArray()).toString()
        assertEquals(MutationResult.APPLIED, put(phone, "album_photos", member, """{"album_id":"$album","photo_id":"$photo","added_at":"2026-01-15T10:00:00Z"}""").status)

        clock.advance(Duration.ofDays(8))
        services.retention.runOnce()
        assertTrue(stored(original))
        assertTrue(stored(small.sha256))
        assertTrue(stored(large.sha256))
    }

    @Test
    fun thumbnailsNoPhotoNamesAreCollected() = serverTest {
        val phone = signIn()
        val original = upload(phone, TestPictures.png(640, 480))
        val analysis = analyze(phone.accessToken, phone.account.personalSpaceId, original).body<PhotoAnalysis>()
        assertEquals("image/png", analysis.mediaType)
        assertNull(analysis.orientation)
        assertNull(analysis.location)
        assertEquals(400 to 300, analysis.thumbnails.small.width to analysis.thumbnails.small.height)
        assertEquals(640 to 480, analysis.thumbnails.large.width to analysis.thumbnails.large.height)

        clock.advance(Duration.ofDays(8))
        services.retention.runOnce()
        assertEquals(false, stored(analysis.thumbnails.small.sha256))
        assertEquals(false, stored(analysis.thumbnails.large.sha256))
    }

    @Test
    fun whatTheServerCannotReadOrMayNotTouchIsRefused() = serverTest {
        val alice = signIn()
        val space = alice.account.personalSpaceId
        val text = upload(alice, "not a picture at all".toByteArray())
        val unsupported = analyze(alice.accessToken, space, text)
        assertEquals(HttpStatusCode.UnprocessableEntity, unsupported.status)
        assertEquals(PhotoCodes.UNSUPPORTED, unsupported.problem().code)

        assertEquals(ProblemCodes.NOT_FOUND, analyze(alice.accessToken, space, "c".repeat(64)).problem().code)
        assertEquals(HttpStatusCode.BadRequest, analyze(alice.accessToken, space, "C".repeat(64)).status)

        // A viewer of a shared space reads its blobs but makes no thumbnails there.
        val family = client.post("/api/v1/spaces") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Family"}""")
        }.body<SpaceView>()
        val picture = upload(alice, TestPictures.jpeg(100, 100), family.id)
        val invitation = client.post("/api/v1/spaces/${family.id}/invitations") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"role":"viewer"}""")
        }.body<SpaceInvitation>()
        val bob = signIn("bob")
        client.post("/api/v1/spaces/join") {
            bearerAuth(bob.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"token":"${invitation.token}"}""")
        }
        val viewer = analyze(bob.accessToken, family.id, picture)
        assertEquals(HttpStatusCode.Forbidden, viewer.status)
        assertEquals(SyncCodes.NO_ACCESS, viewer.problem().code)
        assertEquals(HttpStatusCode.Forbidden, analyze(bob.accessToken, space, text).status, "nor in another account's space")

        // An API token needs sync:write, since the analysis stores blobs.
        val reader = client.post("/api/v1/tokens") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Backup","scopes":["sync:read"],"expires_in_days":30,"password":"alice-password"}""")
        }.body<NewApiToken>()
        val scoped = analyze(reader.token, family.id, picture)
        assertEquals(HttpStatusCode.Forbidden, scoped.status)
        assertEquals(AuthCodes.SCOPE_MISSING, scoped.problem().code)
    }

    @Test
    fun picturesAboveTheLimitsAreThePhonesToAnalyse() = serverTest(photosConfig = PhotosConfig(maxBytes = 50_000, maxPixels = 100_000)) {
        val phone = signIn()
        val space = phone.account.personalSpaceId
        val manyPixels = analyze(phone.accessToken, space, upload(phone, TestPictures.png(400, 300)))
        assertEquals(HttpStatusCode.PayloadTooLarge, manyPixels.status)
        assertEquals(PhotoCodes.TOO_LARGE, manyPixels.problem().code)
        val noise = ByteArray(60_000).also(java.util.Random(1)::nextBytes)
        val manyBytes = analyze(phone.accessToken, space, upload(phone, noise))
        assertEquals(HttpStatusCode.PayloadTooLarge, manyBytes.status)
        assertEquals(HttpStatusCode.OK, analyze(phone.accessToken, space, upload(phone, TestPictures.jpeg(300, 200))).status)
    }

    @Test
    fun aProgressiveJpegAboveItsOwnLimitIsRefused() = serverTest(photosConfig = PhotosConfig(maxProgressivePixels = 100_000)) {
        val phone = signIn()
        val space = phone.account.personalSpaceId
        val refused = analyze(phone.accessToken, space, upload(phone, TestPictures.jpeg(400, 300, progressive = true)))
        assertEquals(HttpStatusCode.PayloadTooLarge, refused.status)
        val problem = refused.problem()
        assertEquals(PhotoCodes.TOO_LARGE, problem.code)
        assertTrue("progressive" in problem.detail.orEmpty(), problem.detail)
        assertEquals(HttpStatusCode.OK, analyze(phone.accessToken, space, upload(phone, TestPictures.jpeg(400, 300))).status, "line by line it is read")
        assertEquals(HttpStatusCode.OK, analyze(phone.accessToken, space, upload(phone, TestPictures.jpeg(300, 200, progressive = true))).status)
    }

    /** A store like S3: bytes only through [BlobStore.open], no file to hand out. */
    private class StreamOnlyStore(private val files: FileBlobStore) : BlobStore by files {
        override suspend fun file(spaceId: String, hash: String): Path? = null
    }

    @Test
    fun aStoreWithoutFilesIsReadThroughACopyThatIsRemoved() {
        val uploads = Files.createTempDirectory("kpui-blobs-test")
        serverTest(blobStore = StreamOnlyStore(FileBlobStore(uploads.resolve("blobs"))), uploadsDir = uploads.resolve("uploads")) {
            val phone = signIn()
            val space = phone.account.personalSpaceId
            val analysis = analyze(phone.accessToken, space, upload(phone, TestPictures.jpeg(2000, 1500, camera))).body<PhotoAnalysis>()
            assertEquals(6, analysis.orientation)
            assertEquals(1200 to 1600, analysis.thumbnails.large.width to analysis.thumbnails.large.height)
            assertEquals(HttpStatusCode.UnprocessableEntity, analyze(phone.accessToken, space, upload(phone, "no picture".toByteArray())).status)
            val left = Files.walk(uploads.resolve("uploads")).use { paths -> paths.filter { Files.isRegularFile(it) }.toList() }
            assertEquals(emptyList(), left, "copies made for reading are deleted, also after a refusal")
        }
    }

    @Test
    fun anEncryptedSpaceGetsNoAnalysis() = serverTest {
        // The server does not read content there, not even a picture a client stored in plaintext by mistake.
        val phone = signIn()
        val space = phone.account.personalSpaceId
        val picture = upload(phone, TestPictures.jpeg(300, 200))
        assertEquals(HttpStatusCode.OK, analyze(phone.accessToken, space, picture).status)
        fun key() = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(java.security.SecureRandom()::nextBytes))
        client.httpPut("/api/v1/devices/current/keys") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"encryption_key":"${key()}","signing_key":"${key()}"}""")
        }
        val created = client.post("/api/v1/spaces/$space/keys") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"key_id":"k1","envelopes":[{"recipient":"device","recipient_id":"${phone.device.id}","wrapped":"${key()}"}]}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val refused = analyze(phone.accessToken, space, picture)
        assertEquals(HttpStatusCode.UnprocessableEntity, refused.status)
        val problem = refused.problem()
        assertEquals(PhotoCodes.UNSUPPORTED, problem.code)
        assertTrue("encrypted" in problem.detail.orEmpty(), problem.detail)
    }
}
