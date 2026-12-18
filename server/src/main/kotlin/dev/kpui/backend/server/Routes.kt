package dev.kpui.backend.server

import io.ktor.server.application.Application
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.PathSegmentParameterRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.application.plugin

/** A route the server serves, in the contract's terms. */
public data class ServedRoute(val method: String, val path: String)

/**
 * The path template of [route] as the contract writes it (`/api/v1/devices/{device_id}`). Logs
 * use it instead of the request's path: ids stay out of the logs, and the query, which can
 * carry a sync token, too.
 */
public fun pathTemplate(route: RoutingNode): String {
    val segments = generateSequence(route) { it.parent }
        .mapNotNull { node ->
            when (val selector = node.selector) {
                is PathSegmentConstantRouteSelector -> selector.value
                is PathSegmentParameterRouteSelector -> "{${selector.name}}"
                else -> null
            }
        }
        .toList()
        .asReversed()
    return "/" + segments.joinToString("/")
}

/** Every route of the running application, for the check against the contract. */
public fun Application.servedRoutes(): List<ServedRoute> =
    plugin(RoutingRoot).getAllRoutes().mapNotNull { route ->
        val method = (route.selector as? HttpMethodRouteSelector)?.method ?: return@mapNotNull null
        ServedRoute(method.value, pathTemplate(route))
    }
