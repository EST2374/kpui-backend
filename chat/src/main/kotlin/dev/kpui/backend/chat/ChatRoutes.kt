package dev.kpui.backend.chat

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.authenticated
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** The route of the contract's `chat` tag; everything else the chat app needs is at the homeserver. */
public fun Chat.install(routing: Route, auth: Auth) {
    val chat = this
    routing.authenticated(auth, limitPerSession = true) {
        get("/api/v1/chat/config") { call.respond(chat.configView()) }
    }
}
