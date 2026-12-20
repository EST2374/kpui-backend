package dev.kpui.backend.server

import dev.kpui.backend.blobs.Blobs
import dev.kpui.backend.db.Database
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

/** The answer of `/healthz` and `/readyz` (`Health` in the contract). */
@Serializable
internal data class Health(val status: String)

/**
 * `/healthz`: the process lives. `/readyz`: it can serve, because the database and the blob
 * store answer. Neither needs a token, and neither says why something is down: that is in the
 * log, not for the internet.
 */
internal fun Route.healthRoutes(db: Database, blobs: Blobs) {
    get("/healthz") {
        call.respond(Health("ok"))
    }
    get("/readyz") {
        if (db.isReady() && blobs.isReady()) {
            call.respond(Health("ok"))
        } else {
            call.respond(HttpStatusCode.ServiceUnavailable, Health("unavailable"))
        }
    }
}
