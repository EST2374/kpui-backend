package dev.kpui.backend.photos

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Scopes
import dev.kpui.backend.auth.TokenAccess
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.validate
import dev.kpui.backend.sync.SyncEngine
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.util.UUID

/** The routes of the contract's `photos` tag: the analysis of a picture. */
public fun PhotoAnalyzer.install(routing: Route, auth: Auth) {
    val analyzer = this
    routing.route("/api/v1") {
        // Limited per session: decoding a picture costs far more than the routes around it.
        authenticated(auth, limitPerSession = true, tokens = TokenAccess.scoped(Scopes.SYNC_READ, Scopes.SYNC_WRITE)) {
            post("/spaces/{space_id}/blobs/{sha256}/analysis") {
                val spaceId = call.parameters["space_id"]!!
                val hash = call.parameters["sha256"]!!
                validate {
                    check("space_id", spaceId.length == 36 && runCatching { UUID.fromString(spaceId) }.isSuccess) { "must be a UUID" }
                    check("sha256", SyncEngine.SHA256.matches(hash)) { "must be a SHA-256 in lowercase hex" }
                }
                call.respond(analyzer.analyze(call.principal, spaceId, hash))
            }
        }
    }
}
