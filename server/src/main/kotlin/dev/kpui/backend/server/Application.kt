package dev.kpui.backend.server

import dev.kpui.backend.db.Database
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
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
)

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
    install(RequestLogging)
    installProblems()

    routing {
        healthRoutes(services.db)
    }
}
