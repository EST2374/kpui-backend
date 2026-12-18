package dev.kpui.backend.server

import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingRoot
import io.ktor.util.AttributeKey
import org.slf4j.LoggerFactory

private val started = AttributeKey<Long>("kpui.started")
private val template = AttributeKey<String>("kpui.pathTemplate")
private val logged = AttributeKey<Unit>("kpui.logged")

/**
 * One log line per request: the request id, the method, the route's path template, the status
 * and the duration. Never the path itself, the query, headers, bodies or the client's address
 * (docs/PRIVACY.md, rule 4).
 */
internal val RequestLogging = createApplicationPlugin("RequestLogging") {
    val log = LoggerFactory.getLogger("dev.kpui.backend.requests")

    application.monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
        call.attributes.put(template, pathTemplate(call.route))
    }
    onCall { call -> call.attributes.put(started, System.nanoTime()) }
    on(ResponseSent) { call ->
        // An unmatched route is answered twice (routing's 404, then StatusPages' problem).
        if (call.attributes.contains(logged)) return@on
        call.attributes.put(logged, Unit)
        val millis = (System.nanoTime() - call.attributes[started]) / 1_000_000.0
        log.atInfo()
            .addKeyValue("request_id", call.callId)
            .addKeyValue("method", call.request.httpMethod.value)
            .addKeyValue("route", call.attributes.getOrNull(template) ?: "unmatched")
            .addKeyValue("status", call.response.status()?.value)
            .addKeyValue("duration_ms", "%.1f".format(millis))
            .log("request")
    }
}
