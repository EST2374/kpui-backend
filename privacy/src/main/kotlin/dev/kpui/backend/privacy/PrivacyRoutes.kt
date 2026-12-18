package dev.kpui.backend.privacy

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.RequestLimiter
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.auth.rateLimited
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.validate
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset

/** `ConfirmPassword`. */
@Serializable
public data class ConfirmPassword(val password: String) {
    override fun toString(): String = "ConfirmPassword"
}

/**
 * `POST /api/v1/account/export` and `DELETE /api/v1/account`. Exports are limited to a few an
 * hour per device: one reads everything the account has. A wrong password on erasure counts as
 * a failed sign-in of the account, so the route cannot be used to guess it.
 */
public fun Privacy.install(routing: Route, auth: Auth, clock: Clock = Clock.systemUTC()) {
    val privacy = this
    val exports = RequestLimiter(clock, perMinute = 1, burst = 3)
    routing.route("/api/v1") {
        authenticated(auth) {
            post("/account/export") {
                val principal = call.principal
                exports.take(principal.sessionId.toString())?.let { throw rateLimited(it) }
                val day = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "kpui-export-$day.zip").toString(),
                )
                call.respondOutputStream(ContentType.Application.Zip) { privacy.export(principal, this) }
            }
            delete("/account") {
                val principal = call.principal
                val request = call.receive<ConfirmPassword>()
                validate { length("password", request.password, 1, 1024) }
                val key = "user:" + (auth.username(principal) ?: principal.accountId.toString())
                auth.limits.loginPerUsername.retryAfter(key)?.let { throw rateLimited(it) }
                try {
                    privacy.erase(principal, request.password)
                } catch (e: ProblemException) {
                    auth.limits.loginPerUsername.failed(key)
                    throw e
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
