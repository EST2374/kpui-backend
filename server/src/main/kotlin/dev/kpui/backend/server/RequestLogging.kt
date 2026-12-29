package dev.kpui.backend.server

import dev.kpui.backend.auth.principalOrNull
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.call
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingRoot
import io.ktor.util.AttributeKey
import io.ktor.util.cio.ChannelIOException
import org.slf4j.LoggerFactory

private val started = AttributeKey<Long>("kpui.started")
private val template = AttributeKey<String>("kpui.pathTemplate")
private val logged = AttributeKey<Unit>("kpui.logged")

/**
 * One log line per request: the request id, the method, the route's path template, the status
 * and the duration. Never the path itself, the query, headers, bodies or the client's address
 * (docs/PRIVACY.md, rule 4). The live view gets the same, when it is on, and whose request it was.
 */
internal val RequestLogging = createApplicationPlugin("RequestLogging", ::RequestLoggingConfig) {
    val log = LoggerFactory.getLogger("dev.kpui.backend.requests")
    val live = pluginConfig.live

    application.monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
        call.attributes.put(template, pathTemplate(call.route))
    }
    onCall { call -> call.attributes.put(started, System.nanoTime()) }
    fun ended(call: ApplicationCall) {
        // An unmatched route is answered twice (routing's 404, then StatusPages' problem).
        if (call.attributes.contains(logged)) return
        call.attributes.put(logged, Unit)
        val millis = (System.nanoTime() - call.attributes[started]) / 1_000_000.0
        val method = call.request.httpMethod.value
        val route = call.attributes.getOrNull(template) ?: "unmatched"
        val status = call.response.status()?.value
        // The container asks every five seconds whether the server is ready. That it is says nothing,
        // and would push everything else out of the log and the live view.
        if (route == "/readyz" && status == 200) return
        log.atInfo()
            .addKeyValue("request_id", call.callId)
            .addKeyValue("method", method)
            .addKeyValue("route", route)
            .addKeyValue("status", status)
            .addKeyValue("duration_ms", "%.1f".format(millis))
            .log("request")
        live?.answered(method, route, status ?: 0, millis, call.principalOrNull)
    }
    on(ResponseSent, ::ended)
    // Never sent whole: an app that is closed ends its event stream so.
    on(ClientGone, ::ended)
}

/** Runs when the client of a call went away before the end of the answer. */
private object ClientGone : Hook<(ApplicationCall) -> Unit> {
    override fun install(pipeline: ApplicationCallPipeline, handler: (ApplicationCall) -> Unit) {
        pipeline.intercept(ApplicationCallPipeline.Setup) {
            try {
                proceed()
            } catch (e: ChannelIOException) {
                handler(call)
                throw e
            }
        }
    }
}

internal class RequestLoggingConfig {
    /** Is told of every answered request, or null while the live view is off. */
    var live: LiveView? = null
}
