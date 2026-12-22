package dev.kpui.backend.feedback

import dev.kpui.backend.auth.clientAddress
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.options
import io.ktor.server.routing.post

/** The path the apps post reports to (`Feedback.server` in kpui names its full address). */
public const val FEEDBACK_PATH: String = "/api/v1/feedback"

/**
 * The route of the contract's `feedback` tag. It needs no sign-in: its senders have no account.
 * A page of another origin may post to it (the apps also run in a browser), which is safe
 * because nothing here goes by cookies or by who is signed in. [trustForwarded] says whether a
 * reverse proxy in front sets `X-Forwarded-For`, for the limit per client.
 */
public fun Feedback.install(routing: Route, trustForwarded: Boolean = false) {
    val feedback = this
    routing.options(FEEDBACK_PATH) {
        call.crossOrigin()
        call.response.header(HttpHeaders.AccessControlAllowMethods, HttpMethod.Post.value)
        call.response.header(HttpHeaders.AccessControlAllowHeaders, HttpHeaders.ContentType)
        call.response.header(HttpHeaders.AccessControlMaxAge, "86400")
        call.respond(HttpStatusCode.NoContent)
    }
    routing.post(FEEDBACK_PATH) {
        call.crossOrigin()
        val receipt = feedback.submit(call.clientAddress(trustForwarded), call.receive<FeedbackReport>())
        call.respond(HttpStatusCode.Created, receipt)
    }
}

private fun ApplicationCall.crossOrigin() {
    response.header(HttpHeaders.AccessControlAllowOrigin, "*")
}
