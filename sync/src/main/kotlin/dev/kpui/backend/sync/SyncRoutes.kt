package dev.kpui.backend.sync

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Scopes
import dev.kpui.backend.auth.TokenAccess
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.limitParameter
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.validate
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.SerializationException
import kotlin.reflect.typeOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The largest body of `POST /api/v1/sync/push`; larger pushes are split by the client. */
public const val PUSH_BODY_LIMIT: Long = 16L * 1024 * 1024

/**
 * The routes of the contract's `spaces` and `sync` tags. The events stream sends a comment
 * when it opens and every [heartbeat], so that proxies keep it open, and ends when the device is signed out.
 * The server must have Ktor's SSE plugin installed.
 */
public fun SyncEngine.install(routing: Route, auth: Auth, heartbeat: Duration = 25.seconds) {
    val engine = this
    routing.route("/api/v1") {
        authenticated(auth, tokens = TokenAccess.scoped(Scopes.SYNC_READ, Scopes.SYNC_WRITE)) {
            get("/spaces") {
                val cursor = call.request.queryParameters["cursor"]
                validate { check("cursor", cursor == null || cursor.length <= 1024) { "is too long" } }
                call.respond(engine.spaces(call.principal, cursor, call.limitParameter()))
            }
            sse("/events") {
                val principal = call.principal
                val account = principal.accountId.toString()
                var spaces = engine.readableSpaces(principal.accountId)
                // The first one goes out at once: only then does the client see that the stream is
                // open, and that a pull from now on misses nothing.
                val ticks = flow<Any?> {
                    while (true) {
                        emit(null)
                        delay(heartbeat)
                    }
                }
                engine.streaming(principal.sessionId.toString()) {
                    merge(engine.changeEvents, engine.membershipEvents, ticks)
                        .transformWhile { event ->
                            if (event is MembershipEvent) {
                                if (account in event.accountIds) {
                                    spaces = engine.readableSpaces(principal.accountId)
                                    emit(ServerSentEvent(data = SyncEngine.storage.encodeToString(SpaceEvent.serializer(), SpaceEvent(event.spaceId)), event = "spaces"))
                                }
                                true
                            } else if (event == null) {
                                val active = auth.isActive(principal)
                                if (active) {
                                    // A membership event can be missed while the stream reconnects; the heartbeat catches up.
                                    spaces = engine.readableSpaces(principal.accountId)
                                    emit(ServerSentEvent(comments = "keep-alive"))
                                }
                                active
                            } else {
                                event as ChangeEvent
                                if (event.spaceId in spaces) {
                                    emit(ServerSentEvent(data = SyncEngine.storage.encodeToString(ChangeEvent.serializer(), event), event = "changed"))
                                }
                                true
                            }
                        }
                        .collect { send(it) }
                }
            }
        }
        authenticated(auth, limitPerSession = true, tokens = TokenAccess.scoped(Scopes.SYNC_READ, Scopes.SYNC_WRITE)) {
            get("/sync/changes") {
                val parameters = call.request.queryParameters
                val token = parameters["token"]
                val only = parameters["collections"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                validate {
                    check("token", token == null || token.length <= 4096) { "is too long" }
                    check("collections", only == null || only.size <= 50) { "must name at most 50 collections" }
                }
                val limit = call.limitParameter(default = 500, max = 1000)
                call.respond(engine.pull(call.principal, token, only, limit))
            }
            post("/sync/push") {
                call.respond(engine.push(call.principal, call.receivePush()))
            }
        }
    }
}

/**
 * The body of a push, taken apart by [PushBody] instead of decoded as a [PushRequest]. What is
 * wrong with it is answered like for every other body: not JSON by its `Content-Type`, or not
 * what it should be.
 */
private suspend fun ApplicationCall.receivePush(): PushBody {
    val type = try {
        request.contentType()
    } catch (e: BadContentTypeFormatException) {
        throw BadRequestException("Not a Content-Type", e)
    }
    if (!type.withoutParameters().match(ContentType.Application.Json)) throw CannotTransformContentToTypeException(typeOf<PushRequest>())
    val text = receiveText()
    return try {
        PushBody.of(text)
    } catch (e: SerializationException) {
        throw BadRequestException("Not a PushRequest", e)
    }
}
