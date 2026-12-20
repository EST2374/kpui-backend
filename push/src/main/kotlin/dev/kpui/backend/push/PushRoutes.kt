package dev.kpui.backend.push

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.RequestLimiter
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.auth.rateLimited
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.time.Clock

/**
 * The routes of the contract's `push` tag: what a device needs to register with its
 * distributor, and the endpoint of the device that asks. Only the device itself sets its
 * endpoint, since only it has one. Test messages are limited to a few a minute per device:
 * each makes the server send a request.
 */
public fun Push.install(routing: Route, auth: Auth, clock: Clock = Clock.systemUTC()) {
    val push = this
    val tests = RequestLimiter(clock, perMinute = 1, burst = 3)
    routing.route("/api/v1") {
        authenticated(auth, limitPerSession = true) {
            get("/push/config") { call.respond(push.configView()) }
            route("/devices/current/push") {
                get { call.respond(push.get(call.principal)) }
                put { call.respond(push.register(call.principal, call.receive<PushRegistration>())) }
                delete {
                    push.remove(call.principal)
                    call.respond(HttpStatusCode.NoContent)
                }
                post("/test") {
                    tests.take(call.principal.sessionId.toString())?.let { throw rateLimited(it) }
                    push.test(call.principal)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
    }
}
