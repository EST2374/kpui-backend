package dev.kpui.backend.oidc

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Tokens
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.invalidRequest
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.net.URI
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A server that signs people in through this one (a relying party), as the operator configured it. */
public data class OidcClient(
    /** Its name here, `client_id`. */
    val id: String,
    /** The secret it proves itself with at the token endpoint. */
    val secret: String,
    /** Where it takes the answer of a sign-in; a request must name one of them exactly. */
    val redirectUris: Set<String>,
) {
    init {
        require(ID.matches(id)) { "An OpenID Connect client id has 1 to 64 characters: letters, digits, '.', '_' and '-'" }
        require(secret.length >= MIN_SECRET) { "The secret of the OpenID Connect client $id has at least $MIN_SECRET characters (for example from `openssl rand -base64 32`)" }
        require(redirectUris.isNotEmpty()) { "The OpenID Connect client $id needs a redirect URI" }
        redirectUris.forEach { uri ->
            require(OidcConfig.isAddress(uri, path = true)) { "A redirect URI is an https address without a fragment (http only for localhost and hosts of the same network): $uri" }
        }
    }

    override fun toString(): String = "OidcClient(id=$id, redirectUris=$redirectUris)"

    private companion object {
        val ID = Regex("^[A-Za-z0-9._-]{1,64}$")
        const val MIN_SECRET = 32
    }
}

/** The OpenID Connect provider's settings; the provider is off without them. */
public data class OidcConfig(
    /**
     * The address apps and relying parties reach this server at, such as
     * `https://kpui.example.org`: the `iss` of every token, and what the endpoints' addresses
     * start with.
     */
    val issuer: String,
    val clients: List<OidcClient>,
    /** How long an authorization code can be redeemed. The relying party does so at once. */
    val codeTtl: Duration = Duration.ofSeconds(60),
    /** How long an ID token, and the access token for the userinfo endpoint, are good. */
    val tokenTtl: Duration = Duration.ofMinutes(5),
    /** After how long the server makes a new signing key. */
    val keyLifetime: Duration = Duration.ofDays(90),
) {
    init {
        require(isAddress(issuer, path = false)) { "The OpenID Connect issuer is an https address without a path (http only for localhost and hosts of the same network): $issuer" }
        require(clients.map { it.id }.toSet().size == clients.size) { "Two OpenID Connect clients have the same id" }
    }

    internal companion object {
        /**
         * Whether [value] is an absolute `https` address without a fragment or user info; plain
         * `http` only for localhost and names without a dot, which are hosts of the same
         * (Compose) network. Without [path], it also has no path, query or trailing slash.
         */
        fun isAddress(value: String, path: Boolean): Boolean {
            val uri = runCatching { URI(value) }.getOrNull() ?: return false
            val host = uri.host ?: return false
            val local = host == "localhost" || host == "127.0.0.1" || '.' !in host
            return (uri.scheme == "https" || (uri.scheme == "http" && local)) && uri.rawFragment == null && uri.rawUserInfo == null &&
                (path || (uri.rawPath.isNullOrEmpty() && uri.rawQuery == null))
        }
    }
}

/** What a relying party asks of the authorization endpoint (OpenID Connect Core, 3.1.2.1). */
public data class AuthorizationRequest(
    val clientId: String?,
    val redirectUri: String?,
    val responseType: String?,
    val scope: String?,
    val state: String?,
    val nonce: String?,
    val codeChallenge: String?,
    val codeChallengeMethod: String?,
)

/** The authorization endpoint's answer to an app: the address a browser would have been redirected to. */
@Serializable
public data class RedirectView(val redirectTo: String)

/** The token endpoint's answer (RFC 6749, 5.1, with OpenID Connect's `id_token`). */
@Serializable
public data class TokenResponse(
    val accessToken: String,
    val tokenType: String,
    val expiresIn: Long,
    val idToken: String,
    val scope: String,
)

/** An error of the token or userinfo endpoint as OAuth 2.0 writes it (RFC 6749, 5.2), not a problem document. */
public class OAuthException(
    public val status: Int,
    public val error: String,
    public val description: String,
) : RuntimeException(description)

/**
 * The OpenID Connect provider (B15; docs/architecture.md, "One account"): the Matrix homeserver
 * beside this server signs people in with the accounts here, so that one account is all a
 * person has. Authorization code flow only, for clients the operator configured.
 *
 * There is no sign-in page. A person proves who they are to this server with the device they
 * are signed in on: the app calls the authorization endpoint with its access token and gets
 * the address a browser would have been redirected to. A relying party learns the account's id (`sub`),
 * username and display name, and nothing else.
 *
 * Codes and the access tokens for the userinfo endpoint live a minute and five, in memory: a
 * restart in between makes one sign-in start over.
 */
public class Oidc(
    private val db: Database,
    private val auth: Auth,
    private val clock: Clock = Clock.systemUTC(),
    private val config: OidcConfig? = null,
    /**
     * The name a relying party is told for the account with this id and username
     * (`preferred_username`), or null when the account is gone. The Matrix homeserver's is one
     * that no earlier account had (module `chat`).
     */
    private val nameOf: suspend (accountId: UUID, username: String) -> String? = { _, username -> username },
) : AccountData {
    private val clients: Map<String, OidcClient> = config?.clients.orEmpty().associateBy { it.id }
    private val codes = ConcurrentHashMap<String, Grant>()
    private val tokens = ConcurrentHashMap<String, Grant>()

    @Volatile
    private var signing: SigningKey? = null

    /** Whether the provider is configured; without, its routes answer 404. */
    public val enabled: Boolean get() = config != null

    private fun config(): OidcConfig = config
        ?: throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "This server is no OpenID Connect provider."))

    /** The provider's metadata (OpenID Connect Discovery 1.0, RFC 8414). */
    public fun discovery(): JsonObject {
        val issuer = config().issuer
        return buildJsonObject {
            put("issuer", issuer)
            put("authorization_endpoint", "$issuer$AUTHORIZE_PATH")
            put("token_endpoint", "$issuer$TOKEN_PATH")
            put("userinfo_endpoint", "$issuer$USERINFO_PATH")
            put("revocation_endpoint", "$issuer$REVOKE_PATH")
            put("jwks_uri", "$issuer$JWKS_PATH")
            putJsonArray("response_types_supported") { add("code") }
            putJsonArray("response_modes_supported") { add("query") }
            putJsonArray("grant_types_supported") { add("authorization_code") }
            putJsonArray("subject_types_supported") { add("public") }
            putJsonArray("id_token_signing_alg_values_supported") { add("RS256") }
            putJsonArray("scopes_supported") { SCOPES.forEach { add(it) } }
            putJsonArray("token_endpoint_auth_methods_supported") { add("client_secret_basic"); add("client_secret_post") }
            putJsonArray("code_challenge_methods_supported") { add("S256") }
            putJsonArray("claims_supported") { listOf("iss", "sub", "aud", "exp", "iat", "nonce", "preferred_username", "name").forEach { add(it) } }
            put("authorization_response_iss_parameter_supported", true)
        }
    }

    /** The public halves of the signing keys whose tokens may still be good (RFC 7517). */
    public suspend fun jwks(): JsonObject {
        val config = config()
        signingKey(config)
        val keys = db.read { connection ->
            connection.queryList("SELECT kid, public_key FROM oidc_keys WHERE created_at > ? ORDER BY created_at DESC, kid", retiredBefore(config)) {
                it.getString(1) to it.getString(2)
            }
        }
        return buildJsonObject {
            putJsonArray("keys") { keys.forEach { (kid, public) -> add(Jwt.jwk(publicKey(public), kid)) } }
        }
    }

    /**
     * Answers [request] for the signed-in device of [principal]: the address the relying party
     * takes its answer at, with a code or with an error. A request whose client or redirect URI
     * is not known is never redirected (RFC 6749, 4.1.2.1) but a problem. Only a device stands
     * for its person: the route takes no API token.
     */
    public suspend fun authorize(principal: Principal, request: AuthorizationRequest): String {
        val config = config()
        require(!principal.isApiToken) { "only a signed-in device signs its person in elsewhere" }
        val errors = mutableListOf<FieldError>()
        val client = clients[request.clientId]
        if (client == null) errors += FieldError("client_id", "is not a client of this server")
        val redirectUri = request.redirectUri
        if (redirectUri == null || client?.redirectUris?.contains(redirectUri) == false) errors += FieldError("redirect_uri", "is not one of the client's")
        if (client == null || redirectUri == null || errors.isNotEmpty()) throw invalidRequest(errors)

        fun answer(vararg parameters: Pair<String, String?>): String {
            val query = (parameters.toList() + ("state" to request.state) + ("iss" to config.issuer))
                .filter { it.second != null }
                .joinToString("&") { (name, value) -> name + "=" + URLEncoder.encode(value, Charsets.UTF_8) }
            return redirectUri + (if ('?' in redirectUri) "&" else "?") + query
        }
        fun refused(error: String, description: String) = answer("error" to error, "error_description" to description)

        val scopes = request.scope.orEmpty().split(' ').filter { it.isNotEmpty() }.toSet()
        if (listOfNotNull(request.state, request.nonce, request.scope, request.codeChallenge).any { it.length > MAX_PARAMETER }) {
            return refused("invalid_request", "A parameter is longer than $MAX_PARAMETER characters.")
        }
        if (request.responseType != "code") return refused("unsupported_response_type", "Only the authorization code flow is served.")
        if ("openid" !in scopes) return refused("invalid_scope", "The scope must contain openid.")
        if (request.codeChallenge != null && (request.codeChallengeMethod != "S256" || !CHALLENGE.matches(request.codeChallenge))) {
            return refused("invalid_request", "Only the S256 code challenge method is served.")
        }
        val now = clock.instant()
        forget(now)
        if (codes.size >= MAX_PENDING) return refused("temporarily_unavailable", "Too many sign-ins are under way. Try again in a minute.")
        val code = Tokens.next()
        codes[Tokens.hash(code)] = Grant(
            clientId = client.id,
            redirectUri = redirectUri,
            principal = principal,
            scope = scopes.filter { it in SCOPES }.sorted().joinToString(" "),
            nonce = request.nonce,
            codeChallenge = request.codeChallenge,
            expiresAt = now.plus(config.codeTtl),
        )
        return answer("code" to code)
    }

    /**
     * Redeems an authorization code (RFC 6749, 4.1.3): the client proves itself with its
     * secret ([clientId] and [clientSecret], from the `Authorization` header or the form) and,
     * if the request had a challenge, with its PKCE verifier. A code is good once; a second
     * attempt also takes back the token the first one got.
     */
    public suspend fun redeem(clientId: String?, clientSecret: String?, grantType: String?, code: String?, redirectUri: String?, codeVerifier: String?): TokenResponse {
        val config = config()
        val client = client(clientId, clientSecret)
        if (grantType != "authorization_code") throw OAuthException(400, "unsupported_grant_type", "Only authorization_code is served.")
        if (code.isNullOrEmpty()) throw OAuthException(400, "invalid_request", "No code.")

        val now = clock.instant()
        val hash = Tokens.hash(code)
        val grant = codes[hash] ?: throw OAuthException(400, "invalid_grant", "The code is unknown or expired.")
        // Only the client the code was made for learns anything about it, or uses it up.
        if (grant.clientId != client.id) throw OAuthException(400, "invalid_grant", "The code is unknown or expired.")
        val first = synchronized(grant) { !grant.used.also { grant.used = true } }
        if (!first) {
            // Someone else has the code too (RFC 6749, 10.5): what it gave is taken back.
            grant.replayed = true
            grant.accessHash?.let(tokens::remove)
            throw OAuthException(400, "invalid_grant", "The code was used before.")
        }
        if (grant.expiresAt <= now) throw OAuthException(400, "invalid_grant", "The code is unknown or expired.")
        if (grant.redirectUri != redirectUri) throw OAuthException(400, "invalid_grant", "The redirect URI is not the one of the request.")
        if (grant.codeChallenge != null) {
            val made = codeVerifier?.takeIf { VERIFIER.matches(it) }
                ?.let { Jwt.base64Url(MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.US_ASCII))) }
            if (made == null || !MessageDigest.isEqual(made.toByteArray(), grant.codeChallenge.toByteArray())) {
                throw OAuthException(400, "invalid_grant", "The code verifier does not fit the challenge.")
            }
        }
        val claims = claims(grant.principal) ?: throw OAuthException(400, "invalid_grant", "The device that signed in was signed out.")

        val key = signingKey(config)
        val expires = now.plus(config.tokenTtl)
        val idToken = Jwt.sign(
            buildJsonObject {
                put("iss", config.issuer)
                put("aud", client.id)
                put("iat", now.epochSecond)
                put("exp", expires.epochSecond)
                grant.nonce?.let { put("nonce", it) }
                claims.forEach { (name, value) -> put(name, value) }
            },
            key.kid, key.private,
        )
        val access = ACCESS_PREFIX + Tokens.next()
        val accessHash = Tokens.hash(access)
        tokens[accessHash] = grant.copy(expiresAt = expires)
        grant.accessHash = accessHash
        // A second redemption that came in between found no token to take back yet.
        if (grant.replayed) {
            tokens.remove(accessHash)
            throw OAuthException(400, "invalid_grant", "The code was used before.")
        }
        return TokenResponse(access, "Bearer", config.tokenTtl.seconds, idToken, grant.scope)
    }

    /** The claims about the person that [accessToken] (from [redeem]) stands for (OpenID Connect Core, 5.3). */
    public suspend fun userinfo(accessToken: String?): JsonObject {
        config()
        val grant = accessToken?.takeIf { it.startsWith(ACCESS_PREFIX) }?.let { tokens[Tokens.hash(it)] }?.takeIf { it.expiresAt > clock.instant() }
        val claims = grant?.let { claims(it.principal) } ?: throw OAuthException(401, "invalid_token", "The access token is unknown or expired.")
        return buildJsonObject { claims.forEach { (name, value) -> put(name, value) } }
    }

    /**
     * Takes back [accessToken] (RFC 7009) for the client that proves itself with its secret. A
     * token that is unknown, over or another client's changes nothing and is no error (2.2).
     */
    public fun revoke(clientId: String?, clientSecret: String?, accessToken: String?) {
        config()
        val client = client(clientId, clientSecret)
        if (accessToken.isNullOrEmpty()) throw OAuthException(400, "invalid_request", "No token.")
        val hash = Tokens.hash(accessToken)
        if (tokens[hash]?.clientId == client.id) tokens.remove(hash)
    }

    /** The provider stores nothing about an account. */
    override suspend fun exportFiles(accountId: UUID): Map<String, String> = emptyMap()

    /** Removes signing keys whose tokens have all run out, and what is over in memory. */
    override suspend fun purge(expiredBefore: Instant): Int {
        val config = config ?: return 0
        forget(clock.instant())
        return db.write { it.update("DELETE FROM oidc_keys WHERE created_at <= ?", retiredBefore(config)) }
    }

    // ---- helpers ----

    /** The client that proves itself with its id and secret, or an OAuth error. */
    private fun client(clientId: String?, clientSecret: String?): OidcClient {
        val client = clients[clientId]
        // The same comparison whether or not the client exists, so that timing tells nothing.
        val secretFits = MessageDigest.isEqual((client?.secret ?: "-").toByteArray(), clientSecret.orEmpty().toByteArray())
        if (client == null || !secretFits) throw OAuthException(401, "invalid_client", "Unknown client or wrong secret.")
        return client
    }

    /**
     * What a relying party learns of [principal]'s account, or null when the device was signed
     * out or the account is gone. The scope `profile` asks for nothing more: a name is all
     * there is.
     */
    private suspend fun claims(principal: Principal): Map<String, String>? {
        if (!auth.isActive(principal)) return null
        val account = try {
            auth.account(principal)
        } catch (_: ProblemException) {
            return null
        }
        val name = nameOf(principal.accountId, account.username) ?: return null
        return mapOf("sub" to account.id, "preferred_username" to name, "name" to account.displayName)
    }

    /** Keys made before this sign nothing that is still good: a day's grace after a successor was made. */
    private fun retiredBefore(config: OidcConfig): Long = clock.instant().minus(config.keyLifetime).minus(KEY_GRACE).toEpochMilli()

    /** The key that signs now: the newest, or a new one once that is older than the lifetime. */
    private suspend fun signingKey(config: OidcConfig): SigningKey {
        val fresh = clock.instant().minus(config.keyLifetime).toEpochMilli()
        signing?.takeIf { it.createdAt > fresh }?.let { return it }
        val stored = db.read { connection ->
            connection.queryList("SELECT kid, private_key, created_at FROM oidc_keys WHERE created_at > ? ORDER BY created_at DESC, kid LIMIT 1", fresh) {
                SigningKey(it.getString(1), privateKey(it.getString(2)), it.getLong(3))
            }.firstOrNull()
        }
        val key = stored ?: run {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()
            val kid = Jwt.thumbprint(pair.public as RSAPublicKey)
            val now = clock.millis()
            // Two requests at once may each make one; both are published, and the newest signs.
            db.write {
                it.update(
                    "INSERT INTO oidc_keys (kid, private_key, public_key, created_at) VALUES (?, ?, ?, ?)",
                    kid, Base64.getEncoder().encodeToString(pair.private.encoded), Base64.getEncoder().encodeToString(pair.public.encoded), now,
                )
            }
            SigningKey(kid, pair.private, now)
        }
        signing = key
        return key
    }

    private fun privateKey(base64: String): PrivateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)))

    private fun publicKey(base64: String): RSAPublicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64))) as RSAPublicKey

    /** Drops codes and tokens that are over. */
    private fun forget(now: Instant) {
        codes.values.removeIf { it.expiresAt <= now }
        tokens.values.removeIf { it.expiresAt <= now }
    }

    private class SigningKey(val kid: String, val private: PrivateKey, val createdAt: Long)

    /** A sign-in a device allowed: first behind its code, then behind the access token the code gave. */
    private data class Grant(
        val clientId: String,
        val redirectUri: String,
        val principal: Principal,
        val scope: String,
        val nonce: String?,
        val codeChallenge: String?,
        val expiresAt: Instant,
    ) {
        var used: Boolean = false

        @Volatile
        var accessHash: String? = null

        @Volatile
        var replayed: Boolean = false
    }

    public companion object {
        /** The provider's metadata, where OpenID Connect Discovery looks for it. */
        public const val DISCOVERY_PATH: String = "/.well-known/openid-configuration"
        public const val AUTHORIZE_PATH: String = "/oidc/authorize"
        public const val TOKEN_PATH: String = "/oidc/token"
        public const val USERINFO_PATH: String = "/oidc/userinfo"
        public const val REVOKE_PATH: String = "/oidc/revoke"
        public const val JWKS_PATH: String = "/oidc/jwks"

        /** What an access token of this provider starts with; the API takes none of them. */
        public const val ACCESS_PREFIX: String = "kpo_"

        private val SCOPES = listOf("openid", "profile")
        private val KEY_GRACE = Duration.ofDays(1)
        private const val KEY_BITS = 3072
        private const val MAX_PARAMETER = 1024
        private const val MAX_PENDING = 10_000
        private val CHALLENGE = Regex("^[A-Za-z0-9_-]{43}$")
        private val VERIFIER = Regex("^[A-Za-z0-9._~-]{43,128}$")
    }
}
