package dev.kpui.backend.oidc

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URLDecoder
import java.util.Base64

/**
 * The routes of the contract's `oidc` tag. They are OpenID Connect's, not this API's: their
 * paths are outside `/api/v1`, the token endpoint takes a form, and the token and userinfo
 * endpoints answer errors as OAuth 2.0 writes them. The authorization endpoint is the one a
 * signed-in device calls, with its access token; the others are called by the relying party.
 */
public fun Oidc.install(routing: Route, auth: Auth) {
    val oidc = this
    routing.get(Oidc.DISCOVERY_PATH) { call.respond(oidc.discovery()) }
    routing.get(Oidc.JWKS_PATH) { call.respond(oidc.jwks()) }
    routing.authenticated(auth, limitPerSession = true) {
        get(Oidc.AUTHORIZE_PATH) {
            val query = call.request.queryParameters
            val location = oidc.authorize(
                call.principal,
                AuthorizationRequest(
                    clientId = query["client_id"],
                    redirectUri = query["redirect_uri"],
                    responseType = query["response_type"],
                    scope = query["scope"],
                    state = query["state"],
                    nonce = query["nonce"],
                    codeChallenge = query["code_challenge"],
                    codeChallengeMethod = query["code_challenge_method"],
                ),
            )
            // Not a 302: an HTTP client that followed it by itself could carry the device's
            // access token along to the relying party.
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(RedirectView(location))
        }
    }
    routing.post(Oidc.TOKEN_PATH) {
        oauth {
            val form = call.receiveParameters()
            // The secret comes in the Authorization header (client_secret_basic) or in the form.
            val basic = call.basicCredentials()
            val response = oidc.redeem(
                clientId = basic?.first ?: form["client_id"],
                clientSecret = basic?.second ?: form["client_secret"],
                grantType = form["grant_type"],
                code = form["code"],
                redirectUri = form["redirect_uri"],
                codeVerifier = form["code_verifier"],
            )
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(response)
        }
    }
    routing.post(Oidc.REVOKE_PATH) {
        oauth {
            val form = call.receiveParameters()
            val basic = call.basicCredentials()
            oidc.revoke(
                clientId = basic?.first ?: form["client_id"],
                clientSecret = basic?.second ?: form["client_secret"],
                // Tuwunel sends the token itself as the bearer token instead of in the form.
                accessToken = form["token"] ?: call.bearer(),
            )
            // RFC 7009 leaves the body open; Tuwunel wants to read JSON.
            call.respond(buildJsonObject { })
        }
    }
    // OpenID Connect asks for both methods (Core, 5.3.1).
    routing.get(Oidc.USERINFO_PATH) { oauth { call.respond(oidc.userinfo(call.bearer())) } }
    routing.post(Oidc.USERINFO_PATH) { oauth { call.respond(oidc.userinfo(call.bearer())) } }
}

/** Runs [block], answering an [OAuthException] as RFC 6749 (5.2) and RFC 6750 (3) write errors. */
private suspend fun RoutingContext.oauth(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: OAuthException) {
        if (e.status == 401) {
            val challenge = if (e.error == "invalid_client") "Basic realm=\"oidc\"" else "Bearer error=\"${e.error}\""
            call.response.header(HttpHeaders.WWWAuthenticate, challenge)
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val body = buildJsonObject {
            put("error", e.error)
            put("error_description", e.description)
        }
        call.respondText(body.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(e.status))
    }
}

private fun ApplicationCall.bearer(): String? =
    request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()

/** The client's id and secret from `Authorization: Basic`, each form-encoded as RFC 6749 (2.3.1) says. */
private fun ApplicationCall.basicCredentials(): Pair<String, String>? {
    val header = request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Basic ", ignoreCase = true) } ?: return null
    val decoded = runCatching { String(Base64.getDecoder().decode(header.substring(6).trim()), Charsets.UTF_8) }.getOrNull() ?: return null
    val colon = decoded.indexOf(':').takeIf { it >= 0 } ?: return null
    return runCatching {
        URLDecoder.decode(decoded.substring(0, colon), Charsets.UTF_8) to URLDecoder.decode(decoded.substring(colon + 1), Charsets.UTF_8)
    }.getOrNull()
}
