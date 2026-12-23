package dev.kpui.backend.server

import dev.kpui.backend.auth.PasskeysConfig
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.blobs.BlobStore
import dev.kpui.backend.blobs.BlobsConfig
import dev.kpui.backend.blobs.FileBlobStore
import dev.kpui.backend.chat.ChatConfig
import dev.kpui.backend.chat.Homeserver
import dev.kpui.backend.db.Database
import dev.kpui.backend.feedback.FeedbackConfig
import dev.kpui.backend.feedback.IssueTracker
import dev.kpui.backend.files.FilesCollections
import dev.kpui.backend.notes.NotesCollections
import dev.kpui.backend.photos.PhotosCollections
import dev.kpui.backend.photos.PhotosConfig
import dev.kpui.backend.oidc.OidcConfig
import dev.kpui.backend.pim.CalendarsCollections
import dev.kpui.backend.pim.ContactsCollections
import dev.kpui.backend.push.PushConfig
import dev.kpui.backend.sync.Collections
import dev.kpui.backend.testing.TestClock
import dev.kpui.backend.testing.TestDatabases
import dev.kpui.backend.testing.validatingAgainstContract
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What a test of the server gets: the database, a client checked against the contract, and a plain one. */
class ServerTest(
    val db: Database,
    val services: Services,
    /** The server's clock; move it with `advance`. */
    val clock: TestClock,
    /** Fails the test on any response the contract does not describe. */
    val client: HttpClient,
    /** For responses outside the contract on purpose (unknown routes). */
    val plainClient: HttpClient,
    val builder: ApplicationTestBuilder,
)

/**
 * Runs [block] against the whole server on a fresh test database (SQLite or PostgreSQL by -Pdb),
 * with a clock that stands still and cheap password hashing.
 */
fun serverTest(
    trustForwardedHeaders: Boolean = false,
    collections: Collections = Collections(NotesCollections.all + FilesCollections.all + PhotosCollections.all + ContactsCollections.all + CalendarsCollections.all),
    eventsHeartbeat: Duration = 25.seconds,
    blobsConfig: BlobsConfig = BlobsConfig(),
    pushConfig: PushConfig = PushConfig(),
    passkeys: PasskeysConfig? = null,
    photosConfig: PhotosConfig = PhotosConfig(),
    oidcConfig: OidcConfig? = null,
    feedbackConfig: FeedbackConfig? = null,
    issueTracker: IssueTracker? = null,
    chatConfig: ChatConfig? = null,
    homeserver: Homeserver? = null,
    liveView: Boolean = false,
    oldestContract: ContractVersion = ContractVersion.OLDEST,
    /** Where blobs are kept; null: files in a temporary directory. */
    blobStore: BlobStore? = null,
    /** Where uploads in progress are written; null: a temporary directory. */
    uploadsDir: Path? = null,
    block: suspend ServerTest.() -> Unit,
) {
    TestDatabases.open().use { db ->
        val clock = TestClock()
        val services = Services(
            db, clock, Passwords.forTests(), trustForwardedHeaders, collections, eventsHeartbeat,
            blobStore = blobStore ?: FileBlobStore(Files.createTempDirectory("kpui-blobs")),
            uploadsDir = uploadsDir ?: Files.createTempDirectory("kpui-uploads"),
            blobsConfig = blobsConfig, pushConfig = pushConfig, passkeys = passkeys, photosConfig = photosConfig, oidcConfig = oidcConfig,
            feedbackConfig = feedbackConfig, issueTracker = issueTracker, chatConfig = chatConfig, homeserver = homeserver, liveView = liveView, oldestContract = oldestContract,
        )
        testApplication {
            application { kpuiModule(services) }
            val client = createClient { install(ContentNegotiation) { json(KpuiJson) } }.validatingAgainstContract()
            ServerTest(db, services, clock, client, createClient { }, this).block()
        }
    }
}
