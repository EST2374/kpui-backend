package dev.kpui.backend.auth

import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Ids
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.invalidRequest
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Who passkeys are made for (the WebAuthn relying party). [rpId] is the server's domain
 * (`kpui.example.org`): a passkey belongs to it and works for no other. [origins] are the web
 * origins whose pages may use the passkeys; the [androidApps] add theirs
 * (`android:apk-key-hash:...`), and `/.well-known/assetlinks.json` names them, so that Android
 * lets them use passkeys of the domain.
 */
public data class PasskeysConfig(
    val rpId: String,
    val rpName: String = "kpui",
    val origins: Set<String> = setOf("https://$rpId"),
    val androidApps: List<AndroidApp> = emptyList(),
) {
    init {
        require(HOST.matches(rpId)) { "The passkeys' relying party id is a domain name, such as kpui.example.org, not $rpId" }
        require(rpName.isNotBlank() && rpName.length <= 64) { "The passkeys' relying party name has 1 to 64 characters" }
        origins.forEach { origin ->
            require(ORIGIN.matches(origin) || LOCAL_ORIGIN.matches(origin)) {
                "A passkey origin is https://host[:port] (or http://localhost[:port]), not $origin"
            }
        }
    }

    /** Every origin a client may name in its client data. */
    val allowedOrigins: Set<String> get() = origins + androidApps.map { it.origin }

    private companion object {
        val HOST = Regex("^(localhost|([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9])$")
        val ORIGIN = Regex("^https://[a-z0-9.-]+(:[0-9]{1,5})?$")
        val LOCAL_ORIGIN = Regex("^http://localhost(:[0-9]{1,5})?$")
    }
}

/** An Android app that may use the passkeys: its package and the SHA-256 of its signing certificate. */
public data class AndroidApp(val packageName: String, val fingerprint: String) {
    init {
        require(PACKAGE.matches(packageName)) { "Not an Android package name: $packageName" }
        require(FINGERPRINT.matches(fingerprint)) { "An app's fingerprint is the SHA-256 of its certificate as 32 hex bytes with colons" }
    }

    /** The origin Android writes into the client data of the app (`android:apk-key-hash:` and base64url). */
    val origin: String get() = "android:apk-key-hash:" + WebAuthn.encode(HexFormat.ofDelimiter(":").parseHex(fingerprint))

    public companion object {
        private val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
        private val FINGERPRINT = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){31}$")

        /** Parses `package:fingerprint` (`dev.kpui.app:AB:CD:...`), the form of the setting. */
        public fun parse(text: String): AndroidApp {
            val trimmed = text.trim()
            val colon = trimmed.indexOf(':')
            require(colon > 0) { "An Android app is package:fingerprint, not $trimmed" }
            return AndroidApp(trimmed.substring(0, colon), trimmed.substring(colon + 1).uppercase())
        }
    }
}

/**
 * Passkeys (WebAuthn) as a second way to sign in (docs/architecture.md, "Authentication and
 * devices"). A signed-in device adds one with the password again; afterwards a device signs in
 * with the passkey alone, without a username, since a passkey is discoverable and checks the
 * user itself (a PIN, a fingerprint, the screen lock). Each ceremony takes two requests: the
 * options, with a challenge the server remembers for [CEREMONY] in memory, and the
 * authenticator's answer, which must sign that challenge.
 *
 * Off ([config] null) until the server knows its domain; the routes then answer 404 with
 * `auth.passkeys_unavailable`, and passkeys added before stay listed.
 */
public class Passkeys internal constructor(
    private val db: Database,
    private val auth: Auth,
    /** The relying party, or null while passkeys are off. */
    public val config: PasskeysConfig?,
    private val clock: Clock,
    private val ids: Ids,
) {
    private val challenges = Challenges(clock)

    /** The account's passkeys, oldest first. */
    public suspend fun list(principal: Principal): PasskeyList = db.read { connection ->
        PasskeyList(
            connection.queryList("SELECT * FROM passkeys WHERE account_id = ? ORDER BY id", principal.accountId.toString()) { row(it).view() },
        )
    }

    /**
     * The options for adding a passkey to [principal]'s account: WebAuthn's
     * `PublicKeyCredentialCreationOptionsJSON`, which the app hands to the platform as it is.
     * The password is asked again, since a passkey outlives the device (403 with
     * `auth.password_mismatch`).
     */
    public suspend fun registrationOptions(principal: Principal, password: String): PasskeyOptions {
        val rp = relyingParty()
        if (!auth.checkPassword(principal, password)) throw Auth.passwordMismatch()
        val account = auth.account(principal)
        val existing = db.read { connection ->
            connection.queryList("SELECT credential_id FROM passkeys WHERE account_id = ? ORDER BY id", principal.accountId.toString()) { it.getString(1) }
        }
        if (existing.size >= MAX_PASSKEYS) throw tooMany()
        val challenge = challenges.issue(REGISTER, principal.accountId) ?: throw rateLimited(60)
        return PasskeyOptions(
            buildJsonObject {
                put("challenge", challenge)
                putJsonObject("rp") {
                    put("id", rp.rpId)
                    put("name", rp.rpName)
                }
                putJsonObject("user") {
                    put("id", WebAuthn.encode(userHandle(principal.accountId)))
                    put("name", account.username)
                    put("displayName", account.displayName)
                }
                putJsonArray("pubKeyCredParams") {
                    WebAuthn.ALGORITHMS.forEach { alg ->
                        addJsonObject {
                            put("type", PUBLIC_KEY)
                            put("alg", alg)
                        }
                    }
                }
                put("timeout", CEREMONY.toMillis())
                putJsonArray("excludeCredentials") {
                    existing.forEach { id ->
                        addJsonObject {
                            put("type", PUBLIC_KEY)
                            put("id", id)
                        }
                    }
                }
                // Discoverable, so that signing in needs no username; verified, so that the
                // passkey alone is enough (something the user has, and knows or is).
                putJsonObject("authenticatorSelection") {
                    put("residentKey", "required")
                    put("requireResidentKey", true)
                    put("userVerification", "required")
                }
                put("attestation", "none")
            },
        )
    }

    /**
     * Adds the passkey an authenticator made with [registrationOptions] to [principal]'s
     * account. An answer that does not hold (another challenge, origin or domain, no user
     * verification) is a 403 with `auth.passkey_invalid`; a credential the server has already
     * a 409 with `auth.passkey_exists`.
     */
    public suspend fun register(principal: Principal, request: PasskeyCreate): PasskeyView {
        val rp = relyingParty()
        val credential = Credential.parse(request.credential, "attestationObject")
        val made = try {
            val client = WebAuthn.clientData(credential.clientDataJson)
            // Taken first, so that the challenge is used up by any answer to it, good or not.
            val pending = challenges.take(client.challenge, REGISTER)
            if (pending == null || pending.accountId != principal.accountId) throw WebAuthnException("unknown challenge")
            check(client, rp, "webauthn.create")
            val data = WebAuthn.authenticatorData(WebAuthn.attestedData(credential.bytes("attestationObject")))
            WebAuthn.checkAuthenticatorData(data, rp.rpId)
            val id = data.credentialId ?: throw WebAuthnException("no attested credential")
            if (!MessageDigest.isEqual(id, credential.rawId)) throw WebAuthnException("credential id differs from rawId")
            val key = WebAuthn.coseKey(data.publicKey ?: throw WebAuthnException("no public key"))
            Triple(data, key, id)
        } catch (_: WebAuthnException) {
            throw ProblemException(Problem(title = "Invalid passkey", status = 403, code = AuthCodes.PASSKEY_INVALID, detail = "The authenticator's answer does not hold. Try again."))
        }
        val (data, key, id) = made
        val passkeyId = ids.next()
        return db.write { connection ->
            val count = connection.queryOne("SELECT COUNT(*) FROM passkeys WHERE account_id = ?", principal.accountId.toString()) { it.getInt(1) } ?: 0
            if (count >= MAX_PASSKEYS) throw tooMany()
            if (connection.queryOne("SELECT 1 FROM passkeys WHERE credential_hash = ?", credentialHash(id)) { true } != null) {
                throw ProblemException(Problem(title = "Passkey exists", status = 409, code = AuthCodes.PASSKEY_EXISTS, detail = "This passkey is added already."))
            }
            connection.update(
                """INSERT INTO passkeys (id, account_id, credential_hash, credential_id, public_key, algorithm, sign_count, synced, name, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                passkeyId.toString(), principal.accountId.toString(), credentialHash(id), WebAuthn.encode(id),
                WebAuthn.encode(data.publicKey!!), key.algorithm, data.signCount, data.backedUp, request.name, clock.millis(),
            )
            own(connection, principal, passkeyId).view()
        }
    }

    /** Renames a passkey of the account. */
    public suspend fun rename(principal: Principal, passkeyId: UUID, name: String): PasskeyView = db.write { connection ->
        own(connection, principal, passkeyId)
        connection.update("UPDATE passkeys SET name = ? WHERE id = ?", name, passkeyId.toString())
        own(connection, principal, passkeyId).view()
    }

    /**
     * Removes a passkey from the account; it signs nobody in afterwards. The authenticator
     * keeps it until the user deletes it there.
     */
    public suspend fun delete(principal: Principal, passkeyId: UUID) {
        db.write { connection ->
            own(connection, principal, passkeyId)
            connection.update("DELETE FROM passkeys WHERE id = ?", passkeyId.toString())
        }
    }

    /**
     * The options for signing in with a passkey: WebAuthn's
     * `PublicKeyCredentialRequestOptionsJSON`, with no credentials listed, so that the
     * authenticator offers the passkeys it has for the domain and no username is needed.
     */
    public fun signInOptions(): PasskeyOptions {
        val rp = relyingParty()
        val challenge = challenges.issue(SIGN_IN, null) ?: throw rateLimited(60)
        return PasskeyOptions(
            buildJsonObject {
                put("challenge", challenge)
                put("rpId", rp.rpId)
                put("timeout", CEREMONY.toMillis())
                put("userVerification", "required")
                putJsonArray("allowCredentials") {}
            },
        )
    }

    /**
     * Signs [request]'s device in with the passkey's answer to [signInOptions]. A passkey is
     * enough without TOTP: it is something the user has, unlocked by something they know or are.
     * A passkey the server does not know, or an answer that does not hold, is a 401 with
     * `auth.passkey_invalid`.
     */
    public suspend fun signIn(request: PasskeySignIn): SessionView {
        val rp = relyingParty()
        val credential = Credential.parse(request.credential, "authenticatorData", "signature", "userHandle")
        return try {
            val client = WebAuthn.clientData(credential.clientDataJson)
            if (challenges.take(client.challenge, SIGN_IN) == null) throw WebAuthnException("unknown challenge")
            check(client, rp, "webauthn.get")
            val authenticatorData = credential.bytes("authenticatorData")
            val data = WebAuthn.authenticatorData(authenticatorData)
            WebAuthn.checkAuthenticatorData(data, rp.rpId)
            val stored = db.read { connection ->
                connection.queryOne("SELECT * FROM passkeys WHERE credential_hash = ?", credentialHash(credential.rawId)) { row(it) }
            } ?: throw WebAuthnException("unknown credential")
            if (!MessageDigest.isEqual(credential.bytes("userHandle"), userHandle(stored.accountId))) throw WebAuthnException("user handle differs")
            val key = WebAuthn.coseKey(WebAuthn.decode(stored.publicKey))
            val signed = authenticatorData + WebAuthn.sha256(credential.clientDataJson)
            if (!WebAuthn.verify(key, signed, credential.bytes("signature"))) throw WebAuthnException("bad signature")
            // A counter that does not grow means a copy of the authenticator; synced passkeys
            // keep it at 0, which is no sign of anything.
            if ((data.signCount != 0L || stored.signCount != 0L) && data.signCount <= stored.signCount) throw WebAuthnException("signature counter went back")
            db.write { connection ->
                // Conditional, so that two sign-ins with one answer cannot both pass the counter.
                val updated = connection.update(
                    "UPDATE passkeys SET sign_count = ?, synced = ?, last_used_on = ? WHERE id = ? AND sign_count = ?",
                    data.signCount, data.backedUp, today(), stored.id.toString(), stored.signCount,
                )
                if (updated != 1) throw WebAuthnException("used concurrently")
                auth.signIn(connection, stored.accountId, request.device) ?: throw WebAuthnException("account gone")
            }
        } catch (_: WebAuthnException) {
            throw Auth.unauthorized(AuthCodes.PASSKEY_INVALID, "The passkey is unknown to this server, or its answer does not hold.")
        }
    }

    /**
     * The statements of `/.well-known/assetlinks.json`: the Android apps of [PasskeysConfig] may
     * use the passkeys of this domain. Null when there are none.
     */
    public fun assetLinks(): JsonArray? {
        val apps = config?.androidApps.orEmpty().ifEmpty { return null }
        return buildJsonArray {
            apps.forEach { app ->
                addJsonObject {
                    putJsonArray("relation") { add("delegate_permission/common.get_login_creds") }
                    putJsonObject("target") {
                        put("namespace", "android_app")
                        put("package_name", app.packageName)
                        putJsonArray("sha256_cert_fingerprints") { add(app.fingerprint) }
                    }
                }
            }
        }
    }

    private fun relyingParty(): PasskeysConfig = config ?: throw ProblemException(
        Problem(title = "Passkeys are off", status = 404, code = AuthCodes.PASSKEYS_UNAVAILABLE, detail = "This server has no domain set for passkeys (kpui.passkeys.rp-id)."),
    )

    /** Checks [client] for the ceremony's [type], an allowed origin and no cross-origin frame. */
    private fun check(client: WebAuthn.ClientData, rp: PasskeysConfig, type: String) {
        if (client.type != type) throw WebAuthnException("wrong ceremony type")
        if (client.origin !in rp.allowedOrigins) throw WebAuthnException("origin not allowed")
        if (client.crossOrigin) throw WebAuthnException("cross-origin")
    }

    private fun own(connection: Connection, principal: Principal, passkeyId: UUID): PasskeyRow =
        connection.queryOne(
            "SELECT * FROM passkeys WHERE id = ? AND account_id = ?",
            passkeyId.toString(), principal.accountId.toString(),
        ) { row(it) } ?: throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "No such passkey."))

    private fun today(): String = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toString()

    private class PasskeyRow(
        val id: UUID,
        val accountId: UUID,
        val publicKey: String,
        val signCount: Long,
        val synced: Boolean,
        val name: String,
        val createdAt: Long,
        val lastUsedOn: String?,
    ) {
        fun view() = PasskeyView(id.toString(), name, Instant.ofEpochMilli(createdAt).toString(), lastUsedOn, synced)
    }

    private fun row(row: ResultSet) = PasskeyRow(
        id = UUID.fromString(row.getString("id")),
        accountId = UUID.fromString(row.getString("account_id")),
        publicKey = row.getString("public_key"),
        signCount = row.getLong("sign_count"),
        synced = row.getBoolean("synced"),
        name = row.getString("name"),
        createdAt = row.getLong("created_at"),
        lastUsedOn = row.getString("last_used_on"),
    )

    /**
     * WebAuthn's `RegistrationResponseJSON` or `AuthenticationResponseJSON` as the app passes it
     * on: [rawId] and the base64url fields of `response`. A field that is missing or not
     * base64url is a 400, like any other malformed request.
     */
    private class Credential(val rawId: ByteArray, private val fields: Map<String, ByteArray>) {
        val clientDataJson: ByteArray get() = bytes("clientDataJSON")

        fun bytes(name: String): ByteArray = fields.getValue(name)

        companion object {
            fun parse(json: JsonObject, vararg names: String): Credential {
                fun text(obj: JsonObject?, name: String, path: String): String =
                    (obj?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw invalidRequest(listOf(FieldError(path, "must be a string")))
                fun bytes(obj: JsonObject?, name: String, path: String): ByteArray = try {
                    WebAuthn.decode(text(obj, name, path))
                } catch (_: WebAuthnException) {
                    throw invalidRequest(listOf(FieldError(path, "must be base64url")))
                }
                if (text(json, "type", "credential.type") != PUBLIC_KEY) throw invalidRequest(listOf(FieldError("credential.type", "must be public-key")))
                val rawId = bytes(json, "rawId", "credential.rawId")
                val id = bytes(json, "id", "credential.id")
                if (!MessageDigest.isEqual(id, rawId)) throw invalidRequest(listOf(FieldError("credential.id", "must be the same as rawId")))
                val response = json["response"] as? JsonObject
                    ?: throw invalidRequest(listOf(FieldError("credential.response", "must be an object")))
                val fields = (listOf("clientDataJSON") + names).associateWith { bytes(response, it, "credential.response.$it") }
                return Credential(rawId, fields)
            }
        }
    }

    public companion object {
        /** The most passkeys an account may have. */
        public const val MAX_PASSKEYS: Int = 20

        /** How long a ceremony may take, from the options to the answer. */
        public val CEREMONY: Duration = Duration.ofMinutes(5)

        private const val PUBLIC_KEY = "public-key"
        private const val REGISTER = "register"
        private const val SIGN_IN = "sign-in"

        /**
         * The user handle the authenticator keeps with an account's passkeys: the account's id
         * as 16 bytes. It names no person (WebAuthn forbids that) and needs no column.
         */
        internal fun userHandle(accountId: UUID): ByteArray =
            ByteBuffer.allocate(16).putLong(accountId.mostSignificantBits).putLong(accountId.leastSignificantBits).array()

        /** What the database looks a credential up by: the SHA-256 of its id, in hex. */
        private fun credentialHash(credentialId: ByteArray): String = HexFormat.of().formatHex(WebAuthn.sha256(credentialId))

        private fun tooMany() = ProblemException(
            Problem(title = "Too many passkeys", status = 409, code = AuthCodes.TOO_MANY_PASSKEYS, detail = "An account has at most $MAX_PASSKEYS passkeys; remove one first."),
        )
    }
}

/**
 * The challenges of ceremonies in progress, in memory: each is 256 random bits, good once and for
 * [Passkeys.CEREMONY]. A restart forgets them, which costs a ceremony begun just before it.
 * At most [capacity] are open at once, so that asking for options without answering cannot fill
 * the memory; beyond that, new ones wait until old ones expire.
 */
internal class Challenges(private val clock: Clock, private val capacity: Int = 10_000) {
    class Pending(val purpose: String, val accountId: UUID?, val expiresAt: Long)

    private val pending = ConcurrentHashMap<String, Pending>()
    private val random = SecureRandom()

    /** A new challenge for [purpose] (and [accountId] when adding a passkey), or null when full. */
    fun issue(purpose: String, accountId: UUID?): String? {
        val now = clock.millis()
        if (pending.size >= capacity) pending.values.removeIf { it.expiresAt <= now }
        if (pending.size >= capacity) return null
        val challenge = WebAuthn.encode(ByteArray(32).also(random::nextBytes))
        pending[challenge] = Pending(purpose, accountId, now + Passkeys.CEREMONY.toMillis())
        return challenge
    }

    /** Uses up [challenge]: its ceremony if it was issued for [purpose] and has not expired. */
    fun take(challenge: String, purpose: String): Pending? =
        pending.remove(challenge)?.takeIf { it.purpose == purpose && it.expiresAt > clock.millis() }
}
