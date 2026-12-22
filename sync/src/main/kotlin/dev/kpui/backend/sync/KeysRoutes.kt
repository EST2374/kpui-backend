package dev.kpui.backend.sync

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Scopes
import dev.kpui.backend.auth.TokenAccess
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.util.UUID

/**
 * The largest body of the routes that take envelopes: as many as the contract allows, each with
 * the longest wrapped key and room for its JSON.
 */
public const val KEYS_BODY_LIMIT: Long = Keys.MAX_ENVELOPES * (Keys.MAX_WRAPPED + 256L)

/** Whether [path] is one of the routes that take envelopes (`.../keys`, `.../keys/{key_id}/envelopes`). */
public fun takesEnvelopes(path: String): Boolean = ENVELOPE_ROUTES.matches(path)

private val ENVELOPE_ROUTES = Regex("^/api/v1/spaces/[^/]+/keys(/[^/]+/envelopes)?$")

/**
 * The routes of the contract's `keys` tag (B12): a device's public keys, the account's recovery
 * key, and the keys of a space with their envelopes. Only devices take part in encryption; an
 * API token may read a space's key state, nothing more.
 */
public fun Keys.install(routing: Route, auth: Auth) {
    val keys = this
    routing.route("/api/v1") {
        authenticated(auth, limitPerSession = true) {
            put("/devices/current/keys") {
                val (view, created) = keys.setDeviceKeys(call.principal, call.receive<DeviceKeysUpload>())
                call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK, view)
            }
            put("/account/recovery-key") {
                call.respond(keys.setRecoveryKey(call.principal, call.receive<RecoveryKeyUpload>()))
            }
            post("/spaces/{space_id}/keys") {
                val request = call.receive<NewSpaceKey>()
                call.respond(HttpStatusCode.Created, keys.createKey(call.principal, call.spaceId(), request))
            }
            post("/keys/signatures") {
                val (view, created) = keys.sign(call.principal, call.receive<KeySignatureUpload>())
                call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK, view)
            }
            post("/spaces/{space_id}/keys/{key_id}/envelopes") {
                val request = call.receive<EnvelopesUpload>()
                call.respond(keys.addEnvelopes(call.principal, call.spaceId(), call.parameters["key_id"]!!, request))
            }
        }
        authenticated(auth) {
            get("/devices/current/keys") { call.respond(keys.ownDeviceKeys(call.principal)) }
            get("/account/recovery-key") { call.respond(keys.recoveryKey(call.principal)) }
            get("/spaces/{space_id}/keys/envelopes") { call.respond(keys.envelopes(call.principal, call.spaceId())) }
        }
        authenticated(auth, tokens = TokenAccess.scoped(Scopes.SYNC_READ, null)) {
            get("/spaces/{space_id}/keys") { call.respond(keys.spaceKeys(call.principal, call.spaceId())) }
        }
    }
}

private fun RoutingCall.spaceId(): String {
    val text = parameters["space_id"]!!
    if (text.length != 36 || runCatching { UUID.fromString(text) }.isFailure) {
        throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "No such space."))
    }
    return text
}
