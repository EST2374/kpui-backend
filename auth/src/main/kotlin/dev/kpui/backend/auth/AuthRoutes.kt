package dev.kpui.backend.auth

import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.Validation
import dev.kpui.backend.core.invalidRequest
import dev.kpui.backend.core.validate
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.util.AttributeKey
import java.util.Base64
import java.util.UUID

private val PrincipalKey = AttributeKey<Principal>("kpui.principal")

/** The principal of a request inside [authenticated]. */
public val ApplicationCall.principal: Principal
    get() = attributes.getOrNull(PrincipalKey) ?: error("principal read outside an authenticated route")

/** The principal of a request, or null where nobody is signed in: outside [authenticated], or refused there. */
public val ApplicationCall.principalOrNull: Principal?
    get() = attributes.getOrNull(PrincipalKey)

/**
 * Which API tokens a group of routes takes (docs/architecture.md, "Authentication and
 * devices"). Devices may use every route; an API token needs one of [read] for the methods that
 * only read (`GET`, `HEAD` and WebDAV's `PROPFIND` and `REPORT`) and one of [write] for every
 * other method. Without any scope no token may do it, so [DEVICES_ONLY], the default, keeps
 * tokens away from everything that manages the account.
 */
public class TokenAccess private constructor(
    private val read: Set<String>,
    private val write: Set<String>,
    private val anyToken: Boolean,
) {
    /** Whether an API token with [scopes] may call the route with [method]. */
    internal fun allows(method: String, scopes: Set<String>): Boolean =
        anyToken || (if (method in READING) read else write).any { it in scopes }

    public companion object {
        private val READING = setOf("GET", "HEAD", "PROPFIND", "REPORT")

        /** Devices only: the account, its devices, tokens, push, export and erasure. */
        public val DEVICES_ONLY: TokenAccess = TokenAccess(emptySet(), emptySet(), anyToken = false)

        /** Every API token, whatever its scopes (reading the account, which names its personal space). */
        public val ANY_TOKEN: TokenAccess = TokenAccess(emptySet(), emptySet(), anyToken = true)

        /** API tokens with [read] for reading, and with [write] (if any token may) for changing. */
        public fun scoped(read: String, write: String?): TokenAccess = TokenAccess(setOf(read), setOfNotNull(write), anyToken = false)

        /** API tokens with at least one of [scopes], for reading only. */
        public fun readingWithAnyOf(vararg scopes: String): TokenAccess = TokenAccess(scopes.toSet(), emptySet(), anyToken = false)
    }
}

private class AuthenticationConfig {
    lateinit var auth: Auth
    var limitPerSession: Boolean = false
    var tokens: TokenAccess = TokenAccess.DEVICES_ONLY
    var basic: Boolean = false
}

private val Authentication = createRouteScopedPlugin("KpuiAuthentication", ::AuthenticationConfig) {
    val auth = pluginConfig.auth
    val limited = pluginConfig.limitPerSession
    val tokens = pluginConfig.tokens
    val basic = pluginConfig.basic
    onCall { call ->
        val header = call.request.headers[HttpHeaders.Authorization]
        val token = header?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
        val principal = when {
            !token.isNullOrEmpty() -> auth.authenticate(token)
            basic -> authenticateBasic(auth, header)
            else -> throw Auth.unauthorized(AuthCodes.INVALID_CREDENTIALS, "This route needs an access token.")
        }
        val scopes = principal.scopes
        if (scopes != null && !tokens.allows(call.request.local.method.value, scopes)) {
            throw ProblemException(
                Problem(title = "Forbidden", status = 403, code = AuthCodes.SCOPE_MISSING, detail = "This API token may not do this; it needs another scope, or a signed-in device."),
                headers = mapOf("WWW-Authenticate" to "Bearer error=\"insufficient_scope\""),
            )
        }
        if (limited) auth.limits.perSession.take(principal.sessionId.toString())?.let { throw rateLimited(it) }
        call.attributes.put(PrincipalKey, principal)
    }
}

/**
 * The principal of HTTP Basic credentials (RFC 7617): the account's username, with an API token
 * as the password. Never the account's own password: it would be sent with every request, an
 * app on the phone would keep it, and a second factor could not be asked for.
 */
private suspend fun authenticateBasic(auth: Auth, header: String?): Principal {
    val credentials = header?.takeIf { it.startsWith("Basic ", ignoreCase = true) }?.substring(6)?.trim()
        ?.let { runCatching { String(Base64.getDecoder().decode(it), Charsets.UTF_8) }.getOrNull() }
    val username = credentials?.substringBefore(':', "")
    val token = credentials?.substringAfter(':', "")
    try {
        if (!username.isNullOrEmpty() && !token.isNullOrEmpty()) {
            val principal = auth.authenticate(token)
            // A token under another name is a mix-up of two accounts, on a family's shared
            // tablet for example; better refused than the wrong person's contacts.
            if (auth.account(principal).username.equals(username.trim(), ignoreCase = true)) return principal
        }
    } catch (refused: ProblemException) {
        throw ProblemException(refused.problem, BASIC_CHALLENGE)
    }
    throw ProblemException(
        Problem(title = "Unauthorized", status = 401, code = AuthCodes.INVALID_CREDENTIALS, detail = "Sign in with your username and an API token as the password."),
        BASIC_CHALLENGE,
    )
}

private val BASIC_CHALLENGE = mapOf(HttpHeaders.WWWAuthenticate to "Basic realm=\"kpui\", charset=\"UTF-8\"")

/**
 * Routes inside [build] need a valid access token (`Authorization: Bearer ...`); they read who
 * called with [principal]. With [limitPerSession], each device session also gets
 * [AuthLimits.perSession]; only routes whose contract documents a 429 may set it. [tokens] says
 * which API tokens may call them (none by default). With [basic] an API token may also come as
 * the password of HTTP Basic, the one way of signing in that every DAV client has.
 */
public fun Route.authenticated(
    auth: Auth,
    limitPerSession: Boolean = false,
    tokens: TokenAccess = TokenAccess.DEVICES_ONLY,
    basic: Boolean = false,
    build: Route.() -> Unit,
): Route {
    // A child route of its own, so that the plugin applies to [build]'s routes only.
    val child = createChild(object : io.ktor.server.routing.RouteSelector() {
        override suspend fun evaluate(context: io.ktor.server.routing.RoutingResolveContext, segmentIndex: Int) =
            io.ktor.server.routing.RouteSelectorEvaluation.Transparent

        override fun toString(): String = "(authenticated)"
    })
    child.install(Authentication) {
        this.auth = auth
        this.limitPerSession = limitPerSession
        this.tokens = tokens
        this.basic = basic
    }
    child.build()
    return child
}

/** A 429 problem with its `Retry-After` header. */
public fun rateLimited(retryAfterSeconds: Long): ProblemException = ProblemException(
    Problem(title = "Too many requests", status = 429, code = ProblemCodes.RATE_LIMITED, detail = "Try again in $retryAfterSeconds seconds."),
    headers = mapOf(HttpHeaders.RetryAfter to retryAfterSeconds.toString()),
)

/**
 * The client's address, of IPv6 its network ([networkOf]), for rate limits only (never stored or logged). Behind a reverse proxy
 * every request comes from the proxy, so with [trustForwarded] the address the proxy appended
 * to `X-Forwarded-For` is used: the last one, the only one a client cannot forge.
 */
public fun ApplicationCall.clientAddress(trustForwarded: Boolean): String = networkOf(peerAddress(trustForwarded))

private fun ApplicationCall.peerAddress(trustForwarded: Boolean): String {
    if (trustForwarded) {
        request.headers[HttpHeaders.XForwardedFor]?.split(',')?.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return request.origin.remoteAddress
}

/**
 * The routes of the contract's `auth`, `account`, `devices` and `tokens` tags, passkeys and
 * `/.well-known/assetlinks.json` included. [trustForwarded] says
 * whether a reverse proxy in front sets `X-Forwarded-For` (see [clientAddress]).
 */
public fun Auth.install(routing: Route, trustForwarded: Boolean = false) {
    val auth = this
    routing.assetLinks(passkeys)
    routing.route("/api/v1") {
        post("/auth/login") {
            val request = call.receive<LoginRequest>()
            validate {
                length("username", request.username, 1, 64)
                length("password", request.password, 1, 1024)
                request.totpCode?.let { length("totp_code", it, 1, 64) }
                device(request.device)
            }
            val username = "user:" + Auth.usernameOf(request.username)
            val address = "addr:" + call.clientAddress(trustForwarded)
            (limits.loginPerUsername.retryAfter(username) ?: limits.loginPerAddress.retryAfter(address))?.let { throw rateLimited(it) }
            val session = try {
                auth.login(request.username, request.password, request.device, request.totpCode)
            } catch (e: ProblemException) {
                // Asking for the code is no failure: the password was right.
                if (e.problem.code != AuthCodes.TOTP_REQUIRED) {
                    limits.loginPerUsername.failed(username)
                    limits.loginPerAddress.failed(address)
                }
                throw e
            }
            limits.loginPerUsername.succeeded(username)
            call.respond(session)
        }
        post("/auth/register") {
            val request = call.receive<RegisterRequest>()
            validate {
                length("invite_token", request.inviteToken, 1, 256)
                check("username", Auth.USERNAME.matches(Auth.usernameOf(request.username))) {
                    "must have 2 to 32 characters: letters from a to z, digits, '.', '_' and '-', and start with a letter or a digit"
                }
                length("display_name", request.displayName, 1, 64)
                length("password", request.password, Auth.MIN_PASSWORD, 1024)
                device(request.device)
            }
            val address = "addr:" + call.clientAddress(trustForwarded)
            limits.registerPerAddress.retryAfter(address)?.let { throw rateLimited(it) }
            val session = try {
                auth.register(request)
            } catch (e: ProblemException) {
                limits.registerPerAddress.failed(address)
                throw e
            }
            call.respond(HttpStatusCode.Created, session)
        }
        post("/auth/refresh") {
            val request = call.receive<RefreshRequest>()
            validate { length("refresh_token", request.refreshToken, 1, 256) }
            val address = "addr:" + call.clientAddress(trustForwarded)
            limits.refreshPerAddress.retryAfter(address)?.let { throw rateLimited(it) }
            val session = try {
                auth.refresh(request.refreshToken)
            } catch (e: ProblemException) {
                limits.refreshPerAddress.failed(address)
                throw e
            }
            call.respond(session)
        }
        post("/auth/link") {
            val request = call.receive<LinkRequest>()
            validate {
                length("code", request.code, 1, 256)
                device(request.device)
            }
            val address = "addr:" + call.clientAddress(trustForwarded)
            limits.linkPerAddress.retryAfter(address)?.let { throw rateLimited(it) }
            val session = try {
                auth.link(request.code, request.device)
            } catch (e: ProblemException) {
                limits.linkPerAddress.failed(address)
                throw e
            }
            call.respond(session)
        }

        post("/auth/passkey/options") {
            val address = "addr:" + call.clientAddress(trustForwarded)
            limits.passkeyOptionsPerAddress.take(address)?.let { throw rateLimited(it) }
            call.respond(passkeys.signInOptions())
        }
        post("/auth/passkey") {
            val request = call.receive<PasskeySignIn>()
            validate { device(request.device) }
            val address = "addr:" + call.clientAddress(trustForwarded)
            limits.loginPerAddress.retryAfter(address)?.let { throw rateLimited(it) }
            val session = try {
                passkeys.signIn(request)
            } catch (e: ProblemException) {
                if (e.problem.code == AuthCodes.PASSKEY_INVALID) limits.loginPerAddress.failed(address)
                throw e
            }
            call.respond(session)
        }

        authenticated(auth, tokens = TokenAccess.ANY_TOKEN) {
            get("/account") {
                call.respond(auth.account(call.principal))
            }
        }
        authenticated(auth) {
            post("/auth/logout") {
                auth.logout(call.principal)
                call.respond(HttpStatusCode.NoContent)
            }
            get("/devices") {
                val limit = call.limitParameter()
                val cursor = call.request.queryParameters["cursor"]
                validate { check("cursor", cursor == null || cursor.length <= 1024) { "is too long" } }
                call.respond(auth.devices(call.principal, cursor, limit))
            }
            get("/devices/current") {
                call.respond(auth.device(call.principal, call.principal.sessionId))
            }
            patch("/devices/{device_id}") {
                val id = call.deviceId()
                val update = call.receive<DeviceUpdate>()
                validate { length("name", update.name, 1, 64) }
                call.respond(auth.renameDevice(call.principal, id, update.name))
            }
            delete("/devices/{device_id}") {
                auth.revokeDevice(call.principal, call.deviceId())
                call.respond(HttpStatusCode.NoContent)
            }
            post("/devices/link") {
                call.respond(HttpStatusCode.Created, auth.createDeviceLink(call.principal))
            }
            post("/invites") {
                call.respond(HttpStatusCode.Created, auth.invite(call.principal))
            }
            get("/invites") {
                call.respond(auth.openInvites(call.principal))
            }
            delete("/invites/{invite_id}") {
                auth.withdrawInvite(call.principal, call.pathId("invite_id", "No such open invite."))
                call.respond(HttpStatusCode.NoContent)
            }
            get("/tokens") {
                call.respond(auth.apiTokens(call.principal))
            }
            post("/tokens") {
                val principal = call.principal
                val request = call.receive<ApiTokenCreate>()
                validate {
                    length("name", request.name, 1, 64)
                    check("scopes", request.scopes.isNotEmpty() && request.scopes.all { it in Scopes.ALL }) {
                        "must name one or more of ${Scopes.ALL.joinToString()}"
                    }
                    check("expires_in_days", request.expiresInDays in 1..Auth.MAX_API_TOKEN_DAYS) { "must be from 1 to ${Auth.MAX_API_TOKEN_DAYS}" }
                    length("password", request.password, 1, 1024)
                }
                // A wrong password counts as a failed sign-in of the account, as for erasure.
                val key = "user:" + (auth.username(principal) ?: principal.accountId.toString())
                limits.loginPerUsername.retryAfter(key)?.let { throw rateLimited(it) }
                val created = try {
                    auth.createApiToken(principal, request)
                } catch (e: ProblemException) {
                    if (e.problem.code == AuthCodes.PASSWORD_MISMATCH) limits.loginPerUsername.failed(key)
                    throw e
                }
                call.respond(HttpStatusCode.Created, created)
            }
            post("/account/password") {
                val change = call.receive<PasswordChange>()
                validate { length("new_password", change.newPassword, Auth.MIN_PASSWORD, 1024) }
                auth.withPasswordLimit(call.principal, ConfirmPassword(change.password)) {
                    auth.changePassword(call.principal, it, change.newPassword, change.signOutOthers)
                }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/account/totp") {
                call.respond(auth.totpStatus(call.principal))
            }
            post("/account/totp") {
                val request = call.receive<ConfirmPassword>()
                call.respond(HttpStatusCode.Created, auth.withPasswordLimit(call.principal, request) { auth.startTotp(call.principal, it) })
            }
            delete("/account/totp") {
                val request = call.receive<ConfirmPassword>()
                auth.withPasswordLimit(call.principal, request) { auth.disableTotp(call.principal, it) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/account/totp/confirm") {
                val request = call.receive<TotpConfirm>()
                validate { length("code", request.code, 1, 64) }
                call.respond(auth.confirmTotp(call.principal, request.code))
            }
            post("/account/totp/recovery-codes") {
                val request = call.receive<ConfirmPassword>()
                call.respond(auth.withPasswordLimit(call.principal, request) { auth.renewRecoveryCodes(call.principal, it) })
            }
            get("/account/passkeys") {
                call.respond(passkeys.list(call.principal))
            }
            post("/account/passkeys/options") {
                val request = call.receive<ConfirmPassword>()
                call.respond(auth.withPasswordLimit(call.principal, request) { passkeys.registrationOptions(call.principal, it) })
            }
            post("/account/passkeys") {
                val request = call.receive<PasskeyCreate>()
                validate { length("name", request.name, 1, 64) }
                call.respond(HttpStatusCode.Created, passkeys.register(call.principal, request))
            }
            patch("/account/passkeys/{passkey_id}") {
                val id = call.pathId("passkey_id", "No such passkey.")
                val update = call.receive<PasskeyUpdate>()
                validate { length("name", update.name, 1, 64) }
                call.respond(passkeys.rename(call.principal, id, update.name))
            }
            delete("/account/passkeys/{passkey_id}") {
                passkeys.delete(call.principal, call.pathId("passkey_id", "No such passkey."))
                call.respond(HttpStatusCode.NoContent)
            }
            delete("/tokens/{token_id}") {
                auth.revokeApiToken(call.principal, call.pathId("token_id", "No such API token."))
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/**
 * `/.well-known/assetlinks.json`, which tells Android that the apps of [PasskeysConfig] may use
 * this domain's passkeys; a 404 when none are configured.
 */
private fun Route.assetLinks(passkeys: Passkeys) {
    get("/.well-known/assetlinks.json") {
        val links = passkeys.assetLinks()
            ?: throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "No Android apps are configured."))
        call.respond(links)
    }
}

/**
 * Runs [block] with the password of [request], counting a wrong one as a failed sign-in of the
 * account (as erasure does), so that these routes cannot be used to guess it.
 */
internal suspend fun <T> Auth.withPasswordLimit(principal: Principal, request: ConfirmPassword, block: suspend (String) -> T): T {
    validate { length("password", request.password, 1, 1024) }
    val key = "user:" + (username(principal) ?: principal.accountId.toString())
    limits.loginPerUsername.retryAfter(key)?.let { throw rateLimited(it) }
    return try {
        block(request.password)
    } catch (e: ProblemException) {
        if (e.problem.code == AuthCodes.PASSWORD_MISMATCH) limits.loginPerUsername.failed(key)
        throw e
    }
}

private fun Validation.device(device: DeviceInfo) {
    length("device.name", device.name, 1, 64)
    check("device.platform", device.platform in PLATFORMS) { "must be one of ${PLATFORMS.joinToString()}" }
}

/** The device of the path; an id that is not a UUID names no device, so it is a 404. */
private fun ApplicationCall.deviceId(): UUID = pathId("device_id", "No such device.")

/** The id in the path parameter [name], or a 404 with [detail] if it is not a UUID. */
internal fun ApplicationCall.pathId(name: String, detail: String): UUID = parameters[name]?.let {
    try {
        UUID.fromString(it)
    } catch (_: IllegalArgumentException) {
        null
    }
} ?: throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = detail))

/** The `limit` query parameter of a list (the contract's `Limit`): 1 to 500, 100 if absent. */
public fun ApplicationCall.limitParameter(default: Int = 100, max: Int = 500): Int {
    val text = request.queryParameters["limit"] ?: return default
    val value = text.toIntOrNull()
    if (value == null || value !in 1..max) throw invalidRequest(listOf(FieldError("limit", "must be a number from 1 to $max")))
    return value
}
