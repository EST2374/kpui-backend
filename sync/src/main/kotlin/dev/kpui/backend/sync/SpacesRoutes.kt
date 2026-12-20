package dev.kpui.backend.sync

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Scopes
import dev.kpui.backend.auth.TokenAccess
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.validate
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.util.UUID

/**
 * The routes of shared spaces (the contract's `spaces` tag, B7): making, renaming and deleting
 * spaces, their members and roles, and invitations. Listing spaces is a sync route.
 */
public fun Spaces.install(routing: Route, auth: Auth) {
    val spaces = this
    routing.route("/api/v1/spaces") {
        authenticated(auth, limitPerSession = true) {
            post {
                val request = call.receive<SpaceName>()
                val name = checkedName(request.name)
                call.respond(HttpStatusCode.Created, spaces.create(call.principal, name))
            }
            post("/join") {
                val request = call.receive<JoinSpace>()
                validate { length("token", request.token, 1, 256) }
                call.respond(spaces.join(call.principal, request.token))
            }
            post("/{space_id}/invitations") {
                val request = call.receive<NewInvitation>()
                validate { check("role", request.role in INVITED_ROLES) { "must be editor or viewer" } }
                call.respond(HttpStatusCode.Created, spaces.invite(call.principal, call.id("space_id"), request.role))
            }
        }
        // A token reads spaces; managing them (members, invitations, deleting) needs a device.
        authenticated(auth, tokens = TokenAccess.scoped(Scopes.SYNC_READ, null)) {
            get("/{space_id}") { call.respond(spaces.get(call.principal, call.id("space_id"))) }
            patch("/{space_id}") {
                val request = call.receive<SpaceName>()
                call.respond(spaces.rename(call.principal, call.id("space_id"), checkedName(request.name)))
            }
            delete("/{space_id}") {
                spaces.delete(call.principal, call.id("space_id"))
                call.respond(HttpStatusCode.NoContent)
            }
            get("/{space_id}/members") { call.respond(MemberList(spaces.members(call.principal, call.id("space_id")))) }
            patch("/{space_id}/members/{account_id}") {
                val request = call.receive<MemberUpdate>()
                validate { check("role", request.role in ROLES) { "must be owner, editor or viewer" } }
                call.respond(spaces.changeRole(call.principal, call.id("space_id"), call.id("account_id"), request.role))
            }
            delete("/{space_id}/members/{account_id}") {
                spaces.removeMember(call.principal, call.id("space_id"), call.id("account_id"))
                call.respond(HttpStatusCode.NoContent)
            }
            get("/{space_id}/invitations") { call.respond(InvitationList(spaces.invitations(call.principal, call.id("space_id")))) }
            delete("/{space_id}/invitations/{invitation_id}") {
                spaces.revokeInvitation(call.principal, call.id("space_id"), call.id("invitation_id"))
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private val ROLES = setOf(Spaces.ROLE_OWNER, Spaces.ROLE_EDITOR, Spaces.ROLE_VIEWER)
private val INVITED_ROLES = setOf(Spaces.ROLE_EDITOR, Spaces.ROLE_VIEWER)

/** A space's name: trimmed, 1 to 100 characters. */
private fun checkedName(raw: String): String {
    val name = raw.trim()
    validate { length("name", name, 1, 100) }
    return name
}

/** A path id; one that cannot exist is simply not found. */
private fun RoutingCall.id(name: String): String {
    val text = parameters[name]!!
    if (text.length != 36 || runCatching { UUID.fromString(text) }.isFailure) {
        throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "No such resource."))
    }
    return text
}
