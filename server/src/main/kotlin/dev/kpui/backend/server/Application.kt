package dev.kpui.backend.server

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.AuthConfig
import dev.kpui.backend.auth.PasskeysConfig
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.auth.install
import dev.kpui.backend.blobs.BlobStore
import dev.kpui.backend.blobs.Blobs
import dev.kpui.backend.blobs.BlobsConfig
import dev.kpui.backend.blobs.FileBlobStore
import dev.kpui.backend.blobs.UPLOADS_PATH
import dev.kpui.backend.blobs.install
import dev.kpui.backend.chat.Chat
import dev.kpui.backend.chat.ChatConfig
import dev.kpui.backend.chat.Homeserver
import dev.kpui.backend.chat.install
import java.nio.file.Files
import java.nio.file.Path
import dev.kpui.backend.sync.install
import dev.kpui.backend.sync.takesEnvelopes
import dev.kpui.backend.db.Database
import dev.kpui.backend.feedback.FEEDBACK_PATH
import dev.kpui.backend.feedback.Feedback
import dev.kpui.backend.feedback.FeedbackConfig
import dev.kpui.backend.feedback.IssueTracker
import dev.kpui.backend.feedback.install
import dev.kpui.backend.files.FilesCollections
import dev.kpui.backend.notes.NotesCollections
import dev.kpui.backend.oidc.Oidc
import dev.kpui.backend.oidc.OidcConfig
import dev.kpui.backend.oidc.install
import dev.kpui.backend.photos.PhotoAnalyzer
import dev.kpui.backend.photos.PhotosCollections
import dev.kpui.backend.photos.PhotosConfig
import dev.kpui.backend.photos.install
import dev.kpui.backend.pim.CalendarsCollections
import dev.kpui.backend.pim.ContactsCollections
import dev.kpui.backend.pim.DAV_BODY_LIMIT
import dev.kpui.backend.pim.DAV_PATH
import dev.kpui.backend.pim.DavStore
import dev.kpui.backend.pim.install
import dev.kpui.backend.privacy.Privacy
import dev.kpui.backend.privacy.Retention
import dev.kpui.backend.privacy.RetentionConfig
import dev.kpui.backend.privacy.install
import dev.kpui.backend.push.Push
import dev.kpui.backend.push.PushConfig
import dev.kpui.backend.push.install
import dev.kpui.backend.sync.Collections
import dev.kpui.backend.sync.KEYS_BODY_LIMIT
import dev.kpui.backend.sync.Keys
import dev.kpui.backend.sync.PUSH_BODY_LIMIT
import dev.kpui.backend.sync.Spaces
import dev.kpui.backend.sync.SyncEngine
import io.ktor.server.request.path
import io.ktor.server.sse.SSE
import kotlin.time.Duration.Companion.seconds
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import java.security.SecureRandom
import java.time.Clock
import java.util.HexFormat

/** What the routes need, made once at start (and by the tests with fakes). */
public class Services(
    public val db: Database,
    public val clock: Clock = Clock.systemUTC(),
    /** Argon2id at full cost; tests pass [Passwords.forTests]. */
    passwords: Passwords = Passwords(),
    /** Whether a reverse proxy in front sets `X-Forwarded-For` (rate limits per client). */
    public val trustForwardedHeaders: Boolean = false,
    /** The collections of the feature modules. */
    public val collections: Collections = Collections(NotesCollections.all + FilesCollections.all + PhotosCollections.all + ContactsCollections.all + CalendarsCollections.all),
    /** How often the events stream sends a keep-alive comment. */
    public val eventsHeartbeat: kotlin.time.Duration = 25.seconds,
    /** How long the server keeps what it no longer needs. */
    retentionConfig: RetentionConfig = RetentionConfig(),
    /** Where the bytes of blobs are kept; tests get a temporary directory. */
    blobStore: BlobStore = FileBlobStore(Files.createTempDirectory("kpui-blobs")),
    /** Where uploads in progress are written (the data directory's `uploads`). */
    uploadsDir: Path = Files.createTempDirectory("kpui-uploads"),
    /** The limits of blobs: size, quota, how long an idle upload is kept. */
    blobsConfig: BlobsConfig = BlobsConfig(),
    /** Which push endpoints the server posts to, and how often. */
    pushConfig: PushConfig = PushConfig(),
    /** The relying party of passkeys, or null to leave them off. */
    passkeys: PasskeysConfig? = null,
    /** What the server decodes as a picture, and how many at once. */
    photosConfig: PhotosConfig = PhotosConfig(),
    /** The OpenID Connect provider's issuer and clients, or null to leave it off. */
    oidcConfig: OidcConfig? = null,
    /** Where the apps' feedback becomes issues, or null to take none. */
    feedbackConfig: FeedbackConfig? = null,
    /** The issue tracker of feedback; null: GitHub as [feedbackConfig] says. Tests pass a fake. */
    issueTracker: IssueTracker? = null,
    /** The Matrix homeserver beside the server, or null without one. */
    chatConfig: ChatConfig? = null,
    /** The homeserver's administration; null: its API as [chatConfig] says. Tests pass a fake. */
    homeserver: Homeserver? = null,
    /** Whether an admin may watch the server at `/live`. */
    liveView: Boolean = false,
    /** The port for the own network, for the live view to show; null while it is off. */
    homeNetwork: HomeNetwork? = null,
    /** The backups the server makes of itself, or null while they are off. */
    public val backups: Backups? = null,
    /** The oldest contract whose apps are served; tests raise it. */
    public val oldestContract: ContractVersion = ContractVersion.OLDEST,
) {
    /** Accounts, device sessions, invites and passkeys. */
    public val auth: Auth = Auth(db, clock, passwords, AuthConfig(passkeys = passkeys))

    /** Blobs and their uploads. */
    public val blobs: Blobs = Blobs(db, blobStore, uploadsDir, clock, blobsConfig)

    /** Thumbnails and EXIF of plaintext pictures (B9). */
    public val photos: PhotoAnalyzer = PhotoAnalyzer(blobs, photosConfig, encrypted = { keys.isEncrypted(it) })

    /** The sync engine over [collections], with references to [blobs]. */
    public val sync: SyncEngine = SyncEngine(db, collections, clock, blobs)

    /** Shared spaces: members, roles, invitations. Deleting one deletes its blobs' bytes too. */
    public val spaces: Spaces = Spaces(db, sync, clock, onDeleted = { blobs.forgetSpaces(it) })

    /** End-to-end encryption's keys (B12): public keys and wrapped space keys, never a secret. */
    public val keys: Keys = Keys(db, sync, clock)

    /** Push messages to devices without an open events stream; `main` starts its sending. */
    public val push: Push = Push(db, sync, clock, pushConfig)

    /** The Matrix homeserver: where it is, the accounts' names there, their erasure; `main` starts that. */
    public val chat: Chat = Chat(db, clock, chatConfig, homeserver)

    /** Signing in to other servers of the installation with the accounts here (B15). */
    public val oidc: Oidc = Oidc(db, auth, clock, oidcConfig, nameOf = { id, username -> if (chat.enabled) chat.nameOf(id, username) else username })

    /** Contacts for CardDAV clients (B13) and calendars for CalDAV clients (B14). */
    public val dav: DavStore = DavStore(db, sync, clock)

    /** Feedback from the apps, passed on as issues. */
    public val feedback: Feedback = Feedback(db, clock, feedbackConfig, issueTracker)

    /** What an admin sees of the running server, or null while the operator has it off. */
    public val live: LiveView? = if (liveView) LiveView(db, auth, sync, clock, homeNetwork, backups) else null

    /** Export and erasure of accounts. */
    public val privacy: Privacy = Privacy(db, auth, sync, clock, blobs, spaces, listOf(push, keys, oidc, chat, dav, feedback))

    /** The retention job; `main` starts it. */
    public val retention: Retention = Retention(auth, sync, clock, retentionConfig, blobs, spaces, listOf(push, keys, oidc, chat, dav, feedback))
}

/**
 * The largest request body of most routes. The contract's bodies are small JSON objects; the
 * sync push of B2 sets a larger limit of its own.
 */
public const val DEFAULT_BODY_LIMIT: Long = 64 * 1024

/**
 * JSON as the contract writes it: `snake_case` fields, no `null`s, unknown fields ignored (so
 * that clients may send fields a newer contract adds).
 */
@OptIn(ExperimentalSerializationApi::class)
public val KpuiJson: Json = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    explicitNulls = false
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private val REQUEST_ID = Regex("[A-Za-z0-9-]{8,64}")
private val random = SecureRandom()

/** The server: plugins and every module's routes. */
public fun Application.kpuiModule(services: Services) {
    install(ContentNegotiation) { json(KpuiJson) }
    install(CallId) {
        // A client's or proxy's id is kept so that logs on both sides match; anything else is
        // replaced, so a header cannot inject text into the logs.
        // (Ktor's `verify` would reject such a request with 400; replacing the id serves it.)
        retrieve { call -> call.request.headers[HttpHeaders.XRequestId]?.takeIf { REQUEST_ID.matches(it) } }
        generate { HexFormat.of().formatHex(ByteArray(12).also(random::nextBytes)) }
        replyToHeader(HttpHeaders.XRequestId)
    }
    install(RequestLogging) { live = services.live }
    installProblems()
    install(ContractVersions) { oldest = services.oldestContract }
    install(RequestBodyLimit) {
        bodyLimit { call ->
            val path = call.request.path()
            when {
                path == "/api/v1/sync/push" -> PUSH_BODY_LIMIT
                // Uploads count their bytes themselves: behind the plugin's limit the bytes of a
                // body come in blocks of 1 MiB, and a slow upload would look like a stalled one.
                path.startsWith(UPLOADS_PATH) -> Long.MAX_VALUE
                takesEnvelopes(path) -> KEYS_BODY_LIMIT
                path.startsWith("$DAV_PATH/") -> DAV_BODY_LIMIT
                path == FEEDBACK_PATH -> Feedback.BODY_LIMIT
                else -> DEFAULT_BODY_LIMIT
            }
        }
    }
    install(SSE)

    routing {
        healthRoutes(services.db, services.blobs)
        services.auth.install(this, services.trustForwardedHeaders)
        services.sync.install(this, services.auth, services.eventsHeartbeat)
        services.spaces.install(this, services.auth)
        services.keys.install(this, services.auth)
        services.blobs.install(this, services.auth)
        services.photos.install(this, services.auth)
        services.privacy.install(this, services.auth, services.clock)
        services.push.install(this, services.auth, services.clock)
        services.oidc.install(this, services.auth)
        services.chat.install(this, services.auth)
        services.dav.install(this, services.auth)
        services.feedback.install(this, services.trustForwardedHeaders)
        liveViewRoutes(services.live, services.auth, services.eventsHeartbeat)
    }
}
