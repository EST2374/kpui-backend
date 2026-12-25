package dev.kpui.backend.server

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.Dialect
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.sync.SyncEngine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.io.path.name
import kotlin.math.roundToLong
import kotlin.time.Duration

/** `ServerStatus`: since when the server runs, on what, and who is connected. */
@Serializable
public data class ServerStatus(
    val startedAt: String,
    val database: String,
    val databaseBytes: Long,
    val memoryBytes: Long,
    val accounts: Int,
    val connectedDevices: List<String>,
    val connectedOthers: Int,
    /** Null while the port for the own network is off. */
    val homeNetwork: HomeNetworkStatus? = null,
    /** Null while the server makes no backups of itself. */
    val backups: BackupsStatus? = null,
)

/** The problem codes of the server's own state (the contract's `Problem.code`). */
public object ServerCodes {
    /** A backup asked for could not be made; the server's log says why. */
    public const val BACKUP_FAILED: String = "server.backup_failed"
}

/** `HomeNetworkStatus`: where the devices of the own network reach the server, and what to compare. */
@Serializable
public data class HomeNetworkStatus(val addresses: List<String>, val code: String)

/** `RequestSummary`: one answered request as an admin sees it. */
@Serializable
public data class RequestSummary(
    val at: String,
    val method: String,
    val route: String,
    val status: Int,
    val durationMs: Double,
    /** `own`, `other` or `nobody`. */
    val from: String,
    /** Only for the admin's own devices and tokens. */
    val deviceId: String? = null,
)

/**
 * What an admin sees of the running server (the contract's `server` tag): the last requests and
 * every further one, and the server's state. It knows no more of a request than the log does
 * (docs/PRIVACY.md, rule 4) except whose it was, keeps that in memory only, and tells an admin
 * the device only for the admin's own account.
 */
public class LiveView internal constructor(
    private val db: Database,
    private val auth: Auth,
    private val sync: SyncEngine,
    private val clock: Clock,
    private val homeNetwork: HomeNetwork? = null,
    private val backups: Backups? = null,
) {
    private class Answered(
        val at: Instant,
        val method: String,
        val route: String,
        val status: Int,
        val millis: Double,
        val by: Principal?,
    )

    private val log = LoggerFactory.getLogger(LiveView::class.java)
    private val started: Instant = clock.instant()

    // A reader too slow for the traffic loses the oldest requests; the server never waits for one.
    private val answered = MutableSharedFlow<Answered>(replay = KEPT, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Takes note of a request answered just now. */
    internal fun answered(method: String, route: String, status: Int, millis: Double, by: Principal?) {
        answered.tryEmit(Answered(clock.instant(), method, route, status, millis, by))
    }

    /** The last [KEPT] requests, then every further one, as [accountId] may see them. */
    internal fun requests(accountId: UUID): Flow<RequestSummary> = answered.map { request ->
        val own = request.by?.accountId == accountId
        RequestSummary(
            at = request.at.toString(),
            method = request.method,
            route = request.route,
            status = request.status,
            durationMs = (request.millis * 10).roundToLong() / 10.0,
            from = if (own) "own" else if (request.by != null) "other" else "nobody",
            deviceId = if (own) request.by.sessionId.toString() else null,
        )
    }

    /** The state at this moment, for the admin [principal]. */
    internal suspend fun status(principal: Principal): ServerStatus {
        val streams = sync.openStreams()
        val runtime = Runtime.getRuntime()
        val backedUp = backups?.status()
        return db.read { connection ->
            val own = connection.queryList("SELECT id FROM sessions WHERE account_id = ?", principal.accountId.toString()) { it.getString(1) }.toSet()
            ServerStatus(
                startedAt = started.toString(),
                database = db.dialect.name.lowercase(),
                databaseBytes = connection.queryOne(
                    when (db.dialect) {
                        Dialect.SQLITE -> "SELECT page_count * page_size FROM pragma_page_count(), pragma_page_size()"
                        Dialect.POSTGRESQL -> "SELECT pg_database_size(current_database())"
                    },
                ) { it.getLong(1) } ?: 0,
                memoryBytes = runtime.totalMemory() - runtime.freeMemory(),
                accounts = connection.queryOne("SELECT COUNT(*) FROM accounts") { it.getInt(1) } ?: 0,
                connectedDevices = streams.filter { it in own }.sorted(),
                connectedOthers = streams.count { it !in own },
                homeNetwork = homeNetwork?.let { HomeNetworkStatus(it.addresses, it.code) },
                backups = backedUp,
            )
        }
    }

    /**
     * Backs the server up now and answers with how its backups stand. Once begun it goes on to its
     * end, also when whoever asked leaves meanwhile.
     */
    internal suspend fun backUp(): BackupsStatus {
        val backups = backups
            ?: throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "This server makes no backups of itself."))
        return withContext(NonCancellable) {
            try {
                log.atInfo().addKeyValue("backup", backups.make().name).log("backup")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Backing up failed", e)
                throw ProblemException(
                    Problem(title = "Not backed up", status = 500, code = ServerCodes.BACKUP_FAILED, detail = "The backup could not be made. The server's log says why; often the disk is full."),
                )
            }
            backups.status()
        }
    }

    /** Whether [principal] is an admin's. */
    internal suspend fun allows(principal: Principal): Boolean = auth.account(principal).role == Roles.ADMIN

    internal companion object {
        /** How many requests are kept: some minutes of a family's apps, and little memory. */
        const val KEPT: Int = 200
    }
}

private class AdminsOnlyConfig {
    var live: LiveView? = null
}

/** Whether the call came in through [HomeNetwork], the only port where the server itself speaks HTTPS. */
private val ApplicationCall.fromHomeNetwork: Boolean get() = request.local.scheme == "https"

// The live view shows what the whole server does and makes the first admin. The port for the
// phones of the network is no place for that: a browser would warn of its certificate, and
// teaching people to click such a warning away helps nobody.
private fun notFromHomeNetwork() =
    ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "The live view opens on the server's own computer only."))

/** Lets only admins pass, and nobody while the live view is off. Goes inside `authenticated`. */
private val AdminsOnly = createRouteScopedPlugin("KpuiAdminsOnly", ::AdminsOnlyConfig) {
    val live = pluginConfig.live
    onCall { call ->
        if (call.fromHomeNetwork) throw notFromHomeNetwork()
        if (live == null) throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "The live view is off on this server."))
        if (!live.allows(call.principal)) {
            throw ProblemException(Problem(title = "Forbidden", status = 403, code = AuthCodes.ADMIN_REQUIRED, detail = "Only an admin of this server may watch it."))
        }
    }
}

/**
 * The routes of the contract's `server` tag, which answer 404 without [live], and the page
 * `/live` that reads them. The page itself holds nothing secret: it asks for the password of an
 * admin and then works like any other client of the API.
 */
internal fun Route.liveViewRoutes(live: LiveView?, auth: Auth, heartbeat: Duration) {
    authenticated(auth) {
        route("/api/v1/server") {
            install(AdminsOnly) { this.live = live }
            get("/status") { call.respond(live!!.status(call.principal)) }
            post("/backups") { call.respond(HttpStatusCode.Created, live!!.backUp()) }
            sse("/requests") {
                val principal = call.principal
                val ticks = flow<RequestSummary?> {
                    while (true) {
                        emit(null)
                        delay(heartbeat)
                    }
                }
                merge(live!!.requests(principal.accountId), ticks)
                    .transformWhile { request ->
                        if (request != null) {
                            emit(ServerSentEvent(data = KpuiJson.encodeToString(RequestSummary.serializer(), request), event = "request"))
                            true
                        } else {
                            auth.isActive(principal).also { if (it) emit(ServerSentEvent(comments = "keep-alive")) }
                        }
                    }
                    .collect { send(it) }
            }
        }
    }
    if (live == null) return
    page("/live", "index.html", ContentType.Text.Html)
    page("/live/live.css", "live.css", ContentType.Text.CSS)
    page("/live/live.js", "live.js", ContentType.Text.JavaScript)
    page("/live/icon.svg", "icon.svg", ContentType.Image.SVG)
}

/** Serves one file of the page, from the program itself. */
private fun Route.page(path: String, file: String, type: ContentType) {
    val bytes = checkNotNull(LiveView::class.java.getResourceAsStream("/live/$file")) { "No resource live/$file" }.use { it.readBytes() }
    get(path) {
        if (call.fromHomeNetwork) throw notFromHomeNetwork()
        // The page shows what people wrote and holds a signed-in session: nothing but its own
        // files may run in it or be told anything, and no other page may show it in a frame.
        call.response.header(
            "Content-Security-Policy",
            "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        )
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "no-referrer")
        // Always the page of the running version; it is small and comes from the same machine.
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytes(bytes, if (type == ContentType.Image.SVG) type else type.withCharset(Charsets.UTF_8))
    }
}
