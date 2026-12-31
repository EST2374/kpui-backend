package dev.kpui.backend.auth

import dev.kpui.backend.core.Ids
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.getLongOrNull
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

/** How long tokens and invites live. */
public data class AuthConfig(
    val accessTtl: Duration = Duration.ofHours(1),
    val refreshTtl: Duration = Duration.ofDays(90),
    val inviteTtl: Duration = Duration.ofDays(7),
    val setupTtl: Duration = Duration.ofDays(1),
    /** How long the code of a device link (the QR code) may be used. */
    val linkTtl: Duration = Duration.ofMinutes(2),
    /** The relying party of passkeys, or null to leave them off (no domain is known). */
    val passkeys: PasskeysConfig? = null,
)

/**
 * Who a request comes from: the account and its device session. [scopes] is null for a device,
 * which may do everything, and the scopes of the token for an API token (whose id is then
 * [sessionId]).
 */
public data class Principal(val accountId: UUID, val sessionId: UUID, val scopes: Set<String>? = null) {
    /** Whether the request comes from an API token rather than a device. */
    val isApiToken: Boolean get() = scopes != null
}

/** The problem codes of authentication (the contract's `Problem.code`). */
public object AuthCodes {
    /** A wrong username or password, or a token the server does not know. */
    public const val INVALID_CREDENTIALS: String = "auth.invalid_credentials"

    /** The token expired; refresh (an access token) or sign in again (a refresh token). */
    public const val TOKEN_EXPIRED: String = "auth.token_expired"

    /** The device was signed out, from another device or because its refresh token was copied. */
    public const val SESSION_REVOKED: String = "auth.session_revoked"

    /** The invite token is unknown, used or expired. */
    public const val INVITE_INVALID: String = "auth.invite_invalid"

    /** Another account has the username. */
    public const val USERNAME_TAKEN: String = "auth.username_taken"

    /** The password given to confirm a step was wrong. */
    public const val PASSWORD_MISMATCH: String = "auth.password_mismatch"

    /** An API token without the scope the route needs, or on a route only devices may use. */
    public const val SCOPE_MISSING: String = "auth.scope_missing"

    /** The route is for admins, and the account is none. */
    public const val ADMIN_REQUIRED: String = "auth.admin_required"

    /** The account has [Auth.MAX_API_TOKENS] API tokens already. */
    public const val TOO_MANY_TOKENS: String = "auth.too_many_tokens"

    /** The account signs in with a second factor: the sign-in needs `totp_code`. */
    public const val TOTP_REQUIRED: String = "auth.totp_required"

    /** The TOTP code or recovery code is wrong or was used already. */
    public const val TOTP_INVALID: String = "auth.totp_invalid"

    /** TOTP is on already; turn it off first to set it up anew. */
    public const val TOTP_ENABLED: String = "auth.totp_enabled"

    /** The code of a device link is unknown, used or expired. */
    public const val LINK_INVALID: String = "auth.link_invalid"

    /** The authenticator's answer does not hold, or names a passkey the server does not know. */
    public const val PASSKEY_INVALID: String = "auth.passkey_invalid"

    /** The passkey is added already (to this account or another). */
    public const val PASSKEY_EXISTS: String = "auth.passkey_exists"

    /** The account has [Passkeys.MAX_PASSKEYS] passkeys already. */
    public const val TOO_MANY_PASSKEYS: String = "auth.too_many_passkeys"

    /** The server has passkeys off: it has not been told its domain. */
    public const val PASSKEYS_UNAVAILABLE: String = "auth.passkeys_unavailable"
}

/** What can still use an account after [Auth.resetPassword] without the new password. */
public data class StillSignedIn(val devices: Int, val apiTokens: Int, val passkeys: Int) {
    /** Whether there is nothing. */
    public val isEmpty: Boolean get() = devices + apiTokens + passkeys == 0
}

/** An account as the database has it. */
public data class AccountRecord(
    val id: UUID,
    val username: String,
    val displayName: String,
    val role: String,
    val createdAt: Instant,
)

/**
 * Accounts, device sessions and invites (docs/architecture.md, "Authentication and devices").
 * Routes, the command line and the development seed all go through here.
 */
public class Auth(
    private val db: Database,
    private val clock: Clock = Clock.systemUTC(),
    private val passwords: Passwords = Passwords(),
    private val config: AuthConfig = AuthConfig(),
    private val ids: Ids = Ids(clock),
) {
    /** The rate limits of the routes that check secrets. */
    public val limits: AuthLimits = AuthLimits(clock)

    /** Passkeys, as a second way to sign in. */
    public val passkeys: Passkeys = Passkeys(db, this, config.passkeys, clock, ids)

    // ---- signing in ----

    /**
     * Signs a device in with a username and password, and with [totpCode] (a TOTP code or a
     * recovery code) if the account has TOTP on. The code is asked for only after the password
     * was right, so that `auth.totp_required` tells nobody without it whether TOTP is on.
     */
    public suspend fun login(username: String, password: String, device: DeviceInfo, totpCode: String? = null): SessionView {
        val account = db.read { findAccount(it, usernameOf(username)) }
        val hash = account?.let { found -> db.read { passwordHash(it, found.id) } }
        if (!passwords.verify(password, hash) || account == null) throw unauthorized(AuthCodes.INVALID_CREDENTIALS, "Wrong username or password.")
        val outcome = db.write { connection ->
            val totp = confirmedTotp(connection, account.id)
            when {
                totp == null -> SecondFactor.Passed(createSession(connection, account, device))
                totpCode.isNullOrBlank() -> SecondFactor.Missing
                useSecondFactor(connection, account.id, totp, totpCode) -> SecondFactor.Passed(createSession(connection, account, device))
                else -> SecondFactor.Wrong
            }
        }
        return when (outcome) {
            is SecondFactor.Passed -> outcome.session
            SecondFactor.Missing -> throw unauthorized(AuthCodes.TOTP_REQUIRED, "This account signs in with a code from its authenticator app too.")
            SecondFactor.Wrong -> throw unauthorized(AuthCodes.TOTP_INVALID, "The code is wrong or was used already.")
        }
    }

    /** Creates an account with an invite (or the setup token) and signs the device in. */
    public suspend fun register(request: RegisterRequest): SessionView {
        val username = usernameOf(request.username)
        val inviteHash = Tokens.hash(request.inviteToken)
        db.read { findInvite(it, inviteHash) } ?: throw inviteInvalid()
        if (db.read { findAccount(it, username) } != null) throw usernameTaken()
        val hash = passwords.hash(request.password)
        return db.write { connection ->
            // Again inside the transaction: another request may have used the invite meanwhile.
            val role = findInvite(connection, inviteHash) ?: throw inviteInvalid()
            if (findAccount(connection, username) != null) throw usernameTaken()
            // On PostgreSQL two transactions can both have found it, or it is being withdrawn: the row decides.
            if (connection.update("UPDATE invites SET used_at = ? WHERE token_hash = ? AND used_at IS NULL", now(), inviteHash) == 0) throw inviteInvalid()
            val account = insertAccount(connection, username, request.displayName, hash, role)
            createSession(connection, account, request.device)
        }
    }

    /**
     * Exchanges a refresh token for new tokens. A token that was exchanged before revokes its
     * session: someone has a copy of it.
     */
    public suspend fun refresh(refreshToken: String): SessionView {
        val hash = Tokens.hash(refreshToken)
        val outcome = db.write { connection ->
            val session = findSession(connection, "refresh_hash", hash)
            if (session == null) {
                val reused = connection.queryOne("SELECT session_id FROM used_refresh_tokens WHERE token_hash = ?", hash) { it.getString(1) }
                if (reused != null) {
                    connection.update("UPDATE sessions SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", now(), reused)
                    return@write RefreshOutcome.Failed(AuthCodes.SESSION_REVOKED)
                }
                return@write RefreshOutcome.Failed(AuthCodes.INVALID_CREDENTIALS)
            }
            when {
                session.revokedAt != null -> RefreshOutcome.Failed(AuthCodes.SESSION_REVOKED)
                session.refreshExpiresAt <= now() -> RefreshOutcome.Failed(AuthCodes.TOKEN_EXPIRED)
                else -> {
                    // The day only: the exact times would be a record of when the device was in use.
                    connection.update("INSERT INTO used_refresh_tokens (token_hash, session_id, used_at) VALUES (?, ?, ?)", hash, session.id.toString(), startOfDay(clock.instant()))
                    RefreshOutcome.Refreshed(issueTokens(connection, session))
                }
            }
        }
        // Thrown only now, so that the revocation above is committed rather than rolled back.
        return when (outcome) {
            is RefreshOutcome.Refreshed -> outcome.session
            is RefreshOutcome.Failed -> throw unauthorized(outcome.code, refreshDetail(outcome.code))
        }
    }

    /**
     * Signs [device] in to [accountId] inside the caller's transaction, once another way of
     * signing in (a passkey) has proven who it is. Null if the account is gone.
     */
    internal fun signIn(connection: Connection, accountId: UUID, device: DeviceInfo): SessionView? =
        accountById(connection, accountId)?.let { createSession(connection, it, device) }

    /** Signs the device of [principal] out; both of its tokens stop working. */
    public suspend fun logout(principal: Principal) {
        db.write { revoke(it, principal.sessionId) }
    }

    /** The principal of an access token, or a 401 problem. Marks the device as seen today. */
    public suspend fun authenticate(accessToken: String): Principal {
        val session = db.read { findSession(it, "access_hash", Tokens.hash(accessToken)) }
            ?: throw unauthorized(AuthCodes.INVALID_CREDENTIALS, "The access token is not valid. Sign in again.")
        if (session.revokedAt != null) throw unauthorized(AuthCodes.SESSION_REVOKED, "This device was signed out.")
        if (session.accessExpiresAt <= now()) {
            throw unauthorized(AuthCodes.TOKEN_EXPIRED, if (session.scopes != null) "The API token expired. Make a new one." else "The access token expired. Refresh it.")
        }
        val today = today()
        // One write a day per device at most: the day is all that is kept (data minimisation).
        if (session.lastSeenOn != today) {
            db.write { it.update("UPDATE sessions SET last_seen_on = ? WHERE id = ?", today, session.id.toString()) }
        }
        return Principal(session.accountId, session.id, session.scopes)
    }

    /** Whether the device session of [principal] still may act (not revoked, not expired). */
    public suspend fun isActive(principal: Principal): Boolean = db.read { connection ->
        connection.queryOne(
            "SELECT 1 FROM sessions WHERE id = ? AND revoked_at IS NULL AND refresh_expires_at > ?",
            principal.sessionId.toString(), now(),
        ) { true } ?: false
    }

    // ---- the account and its devices ----

    /** The account of [principal]. */
    public suspend fun account(principal: Principal): AccountView = db.read { connection ->
        val account = accountById(connection, principal.accountId) ?: throw unauthorized(AuthCodes.SESSION_REVOKED, "The account no longer exists.")
        view(connection, account)
    }

    /** A page of the account's signed-in devices, by id, after [cursor]. */
    public suspend fun devices(principal: Principal, cursor: String?, limit: Int): DevicePage {
        val after = cursor?.let(::decodeCursor) ?: ""
        val rows = db.read { connection ->
            connection.queryList(
                "SELECT * FROM sessions WHERE account_id = ? AND kind = 'device' AND revoked_at IS NULL AND id > ? ORDER BY id LIMIT ?",
                principal.accountId.toString(), after, limit + 1,
            ) { sessionRow(it) }
        }
        val page = rows.take(limit)
        return DevicePage(
            items = page.map { it.view(principal) },
            nextCursor = if (rows.size > limit) encodeCursor(page.last().id.toString()) else null,
        )
    }

    /** One device of the account, or a 404 problem. */
    public suspend fun device(principal: Principal, deviceId: UUID): DeviceView =
        db.read { ownSession(it, principal, deviceId) }.view(principal)

    /** Renames a device of the account. */
    public suspend fun renameDevice(principal: Principal, deviceId: UUID, name: String): DeviceView = db.write { connection ->
        ownSession(connection, principal, deviceId)
        connection.update("UPDATE sessions SET name = ? WHERE id = ?", name, deviceId.toString())
        ownSession(connection, principal, deviceId).view(principal)
    }

    /** Signs a device of the account out, at once. */
    public suspend fun revokeDevice(principal: Principal, deviceId: UUID) {
        db.write { connection ->
            ownSession(connection, principal, deviceId)
            revoke(connection, deviceId)
        }
    }

    // ---- privacy: export, erasure, retention ----

    /** Whether [password] is the password of [principal]'s account (for confirming a step). */
    public suspend fun checkPassword(principal: Principal, password: String): Boolean {
        val hash = db.read { passwordHash(it, principal.accountId) }
        return passwords.verify(password, hash)
    }

    /**
     * Gives [principal]'s account the password [new] in place of [password]. With [signOutOthers]
     * every other device is signed out at once; API tokens stay, as they never knew the password.
     */
    public suspend fun changePassword(principal: Principal, password: String, new: String, signOutOthers: Boolean) {
        if (!checkPassword(principal, password)) throw passwordMismatch()
        val hash = passwords.hash(new)
        db.write { connection ->
            connection.update("UPDATE accounts SET password_hash = ? WHERE id = ?", hash, principal.accountId.toString())
            if (signOutOthers) {
                connection.update(
                    "UPDATE sessions SET revoked_at = ? WHERE account_id = ? AND kind = ? AND id <> ? AND revoked_at IS NULL",
                    now(), principal.accountId.toString(), DEVICE, principal.sessionId.toString(),
                )
            }
        }
    }

    /** The username of [principal]'s account, for rate limits keyed by it. */
    public suspend fun username(principal: Principal): String? = db.read { accountById(it, principal.accountId)?.username }

    /**
     * Everything stored about [principal]'s account in this module, for its export (GDPR Art. 15
     * and 20): the account, every device session (revoked ones too, while they are kept), the
     * invites it made, its API tokens, TOTP, its passkeys and open device links. Password and token
     * hashes, the TOTP secret and the passkeys' keys are left out: they are secrets or derived
     * from them, and say nothing about the person.
     */
    public suspend fun exportData(principal: Principal): AccountExport = db.read { connection ->
        val account = accountById(connection, principal.accountId) ?: throw unauthorized(AuthCodes.SESSION_REVOKED, "The account no longer exists.")
        val sessions = connection.queryList("SELECT * FROM sessions WHERE account_id = ? ORDER BY id", account.id.toString()) { sessionRow(it) }
        val refreshes = connection.queryList(
            "SELECT u.session_id, u.used_at FROM used_refresh_tokens u JOIN sessions s ON s.id = u.session_id WHERE s.account_id = ? ORDER BY u.used_at",
            account.id.toString(),
        ) { it.getString(1) to Instant.ofEpochMilli(it.getLong(2)).atOffset(ZoneOffset.UTC).toLocalDate().toString() }
            .groupBy({ it.first }, { it.second })
        val devices = sessions.filter { it.scopes == null }.map { session ->
            ExportedDevice(
                id = session.id.toString(),
                name = session.name,
                platform = session.platform,
                createdAt = Instant.ofEpochMilli(session.createdAt).toString(),
                lastSeenOn = session.lastSeenOn,
                expiresAt = Instant.ofEpochMilli(session.refreshExpiresAt).toString(),
                revokedAt = session.revokedAt?.let { Instant.ofEpochMilli(it).toString() },
                refreshedOn = refreshes[session.id.toString()].orEmpty().groupingBy { it }.eachCount(),
            )
        }
        val invites = connection.queryList(
            "SELECT purpose, role, created_at, expires_at, used_at FROM invites WHERE created_by = ? ORDER BY created_at",
            account.id.toString(),
        ) { row ->
            ExportedInvite(
                role = row.getString("role"),
                createdAt = Instant.ofEpochMilli(row.getLong("created_at")).toString(),
                expiresAt = Instant.ofEpochMilli(row.getLong("expires_at")).toString(),
                usedAt = row.getLongOrNull("used_at")?.let { Instant.ofEpochMilli(it).toString() },
            )
        }
        val tokens = sessions.filter { it.scopes != null }.map { session ->
            val view = session.tokenView()
            ExportedApiToken(view.id, view.name, view.scopes, view.createdAt, view.expiresAt, view.lastUsedOn, session.revokedAt?.let { Instant.ofEpochMilli(it).toString() })
        }
        val passkeys = connection.queryList(
            "SELECT id, name, created_at, last_used_on, synced, algorithm, sign_count FROM passkeys WHERE account_id = ? ORDER BY id",
            account.id.toString(),
        ) { row ->
            ExportedPasskey(
                id = row.getString("id"),
                name = row.getString("name"),
                createdAt = Instant.ofEpochMilli(row.getLong("created_at")).toString(),
                lastUsedOn = row.getString("last_used_on"),
                synced = row.getBoolean("synced"),
                algorithm = row.getInt("algorithm"),
                signatureCounter = row.getLong("sign_count"),
            )
        }
        val links = connection.queryList(
            "SELECT created_by, created_at, expires_at FROM device_links WHERE account_id = ? ORDER BY created_at",
            account.id.toString(),
        ) { ExportedDeviceLink(it.getString(1), Instant.ofEpochMilli(it.getLong(2)).toString(), Instant.ofEpochMilli(it.getLong(3)).toString()) }
        AccountExport(view(connection, account), devices, invites, tokens, exportedTotp(connection, account.id), passkeys, links)
    }

    private fun exportedTotp(connection: Connection, accountId: UUID): ExportedTotp? {
        val status = totpStatus(connection, accountId)
        val codesMadeAt = connection.queryList("SELECT created_at FROM recovery_codes WHERE account_id = ?", accountId.toString()) { it.getLong(1) }.maxOrNull()
        return connection.queryOne("SELECT created_at, last_step FROM totp WHERE account_id = ?", accountId.toString()) { row ->
            ExportedTotp(
                enabled = status.enabled,
                setUpAt = Instant.ofEpochMilli(row.getLong("created_at")).toString(),
                enabledAt = status.enabledAt,
                lastCodeUsedAt = row.getLongOrNull("last_step")?.let { Instant.ofEpochSecond(it * Totp.STEP_SECONDS).toString() },
                recoveryCodesLeft = status.recoveryCodesLeft,
                recoveryCodesMadeAt = codesMadeAt?.let { Instant.ofEpochMilli(it).toString() },
            )
        }
    }

    /**
     * Deletes [accountId] inside the caller's transaction: its sessions, memberships and
     * remembered tokens go with it (foreign keys), invites it made lose their author. The caller
     * erases the account's data in other modules in the same transaction first.
     */
    public fun deleteAccount(connection: Connection, accountId: UUID) {
        connection.update("DELETE FROM accounts WHERE id = ?", accountId.toString())
    }

    /**
     * Removes what the retention rules no longer allow to keep (docs/PRIVACY.md, rule 7):
     * sessions revoked or expired before [expiredBefore], invites expired or used before it, and
     * remembered refresh tokens older than the refresh token's lifetime, which could not be used
     * anyway. Returns how many rows went.
     */
    public suspend fun purgeExpired(expiredBefore: Instant): Int = db.write { connection ->
        val cutoff = expiredBefore.toEpochMilli()
        // They carry the day they were used, so whole days are compared: none goes too early.
        val usedBefore = startOfDay(clock.instant().minus(config.refreshTtl))
        connection.update("DELETE FROM used_refresh_tokens WHERE used_at < ?", usedBefore) +
            connection.update("DELETE FROM sessions WHERE revoked_at < ? OR refresh_expires_at < ?", cutoff, cutoff) +
            connection.update("DELETE FROM invites WHERE expires_at < ? OR used_at < ?", cutoff, cutoff) +
            // A link's code is good for minutes; nothing about it is worth keeping after.
            connection.update("DELETE FROM device_links WHERE expires_at <= ?", now())
    }

    // ---- API tokens ----

    /**
     * Makes an API token for [principal]'s account (a device, never another token) with
     * [request]'s scopes, valid for its days. The password is asked again, since the token
     * outlives the device's sessions: a wrong one is a 403 with `auth.password_mismatch`.
     */
    public suspend fun createApiToken(principal: Principal, request: ApiTokenCreate): NewApiToken {
        if (!checkPassword(principal, request.password)) throw passwordMismatch()
        val token = TOKEN_PREFIX + Tokens.next()
        val now = clock.instant()
        val expires = now.plus(Duration.ofDays(request.expiresInDays.toLong())).toEpochMilli()
        val scopes = request.scopes.toSortedSet()
        val id = ids.next()
        val row = db.write { connection ->
            val count = connection.queryOne(
                "SELECT COUNT(*) FROM sessions WHERE account_id = ? AND kind = 'token' AND revoked_at IS NULL AND refresh_expires_at > ?",
                principal.accountId.toString(), now.toEpochMilli(),
            ) { it.getInt(1) } ?: 0
            if (count >= MAX_API_TOKENS) {
                throw ProblemException(
                    Problem(title = "Too many API tokens", status = 409, code = AuthCodes.TOO_MANY_TOKENS, detail = "An account has at most $MAX_API_TOKENS API tokens; delete one first."),
                )
            }
            connection.update(
                """INSERT INTO sessions (id, account_id, name, platform, created_at, last_seen_on, access_hash, access_expires_at, refresh_hash, refresh_expires_at, kind, scopes)
                   VALUES (?, ?, ?, 'other', ?, ?, ?, ?, ?, ?, 'token', ?)""",
                id.toString(), principal.accountId.toString(), request.name, now.toEpochMilli(), today(),
                Tokens.hash(token), expires, "token-$id", expires, scopes.joinToString(" "),
            )
            ownSession(connection, principal, id, TOKEN)
        }
        return NewApiToken(token, row.tokenView())
    }

    /** The account's API tokens that are not deleted, expired ones included until they are purged. */
    public suspend fun apiTokens(principal: Principal): ApiTokenList = db.read { connection ->
        ApiTokenList(
            connection.queryList(
                "SELECT * FROM sessions WHERE account_id = ? AND kind = 'token' AND revoked_at IS NULL ORDER BY id",
                principal.accountId.toString(),
            ) { sessionRow(it).tokenView() },
        )
    }

    /** Deletes an API token of the account; it stops working at once. */
    public suspend fun revokeApiToken(principal: Principal, tokenId: UUID) {
        db.write { connection ->
            ownSession(connection, principal, tokenId, TOKEN)
            revoke(connection, tokenId)
        }
    }

    // ---- TOTP ----

    /** Whether [principal]'s account has TOTP on, and how many recovery codes are left. */
    public suspend fun totpStatus(principal: Principal): TotpStatus = db.read { totpStatus(it, principal.accountId) }

    /**
     * Starts setting TOTP up for [principal]'s account: a new secret, replacing a pending one.
     * It takes effect with [confirmTotp]. A 409 with `auth.totp_enabled` while TOTP is on.
     */
    public suspend fun startTotp(principal: Principal, password: String): TotpSetup {
        if (!checkPassword(principal, password)) throw passwordMismatch()
        val secret = Totp.newSecret()
        val username = db.write { connection ->
            if (confirmedTotp(connection, principal.accountId) != null) throw totpEnabled()
            connection.update("DELETE FROM totp WHERE account_id = ?", principal.accountId.toString())
            connection.update(
                "INSERT INTO totp (account_id, secret, created_at) VALUES (?, ?, ?)",
                principal.accountId.toString(), secret, now(),
            )
            accountById(connection, principal.accountId)?.username ?: error("A principal without an account")
        }
        return TotpSetup(secret, Totp.uri(secret, TOTP_ISSUER, username))
    }

    /**
     * Turns TOTP on with the first [code] of the authenticator app, and returns the account's
     * recovery codes. A wrong code is a 403 with `auth.totp_invalid`; without a pending setup,
     * a 404.
     */
    public suspend fun confirmTotp(principal: Principal, code: String): RecoveryCodes {
        val now = clock.instant()
        val confirmed = db.write { connection ->
            val pending = connection.queryOne(
                "SELECT secret FROM totp WHERE account_id = ? AND confirmed_at IS NULL",
                principal.accountId.toString(),
            ) { it.getString(1) } ?: return@write null
            val step = Totp.match(pending, code.trim(), now.epochSecond, null) ?: return@write false
            connection.update(
                "UPDATE totp SET confirmed_at = ?, last_step = ? WHERE account_id = ?",
                now.toEpochMilli(), step, principal.accountId.toString(),
            )
            replaceRecoveryCodes(connection, principal.accountId)
        }
        return when (confirmed) {
            null -> throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "No TOTP setup was started."))
            false -> throw ProblemException(Problem(title = "Wrong code", status = 403, code = AuthCodes.TOTP_INVALID, detail = "The code is wrong. Check the time of the device."))
            else -> confirmed as RecoveryCodes
        }
    }

    /** New recovery codes for [principal]'s account, replacing all earlier ones; TOTP must be on. */
    public suspend fun renewRecoveryCodes(principal: Principal, password: String): RecoveryCodes {
        if (!checkPassword(principal, password)) throw passwordMismatch()
        return db.write { connection ->
            confirmedTotp(connection, principal.accountId) ?: throw totpOff()
            replaceRecoveryCodes(connection, principal.accountId)
        }
    }

    /** Turns TOTP off for [principal]'s account (a pending setup too), with its recovery codes. */
    public suspend fun disableTotp(principal: Principal, password: String) {
        if (!checkPassword(principal, password)) throw passwordMismatch()
        db.write { connection ->
            val removed = connection.update("DELETE FROM totp WHERE account_id = ?", principal.accountId.toString())
            connection.update("DELETE FROM recovery_codes WHERE account_id = ?", principal.accountId.toString())
            if (removed == 0) throw totpOff()
        }
    }

    // ---- adding a device by QR code ----

    /**
     * A code that signs a new device in to [principal]'s account once, within
     * [AuthConfig.linkTtl]. The device that asks shows it as a QR code; a new code replaces the
     * device's earlier one, so at most one is open per device.
     */
    public suspend fun createDeviceLink(principal: Principal): DeviceLinkView {
        val code = Tokens.next()
        val now = now()
        val expires = now + config.linkTtl.toMillis()
        db.write { connection ->
            connection.update("DELETE FROM device_links WHERE created_by = ?", principal.sessionId.toString())
            connection.update(
                "INSERT INTO device_links (code_hash, account_id, created_by, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
                Tokens.hash(code), principal.accountId.toString(), principal.sessionId.toString(), now, expires,
            )
        }
        return DeviceLinkView(code, Instant.ofEpochMilli(expires).toString())
    }

    /**
     * Signs [device] in with the code of a device link, which is used up by it. The device that
     * showed the code must still be signed in: signing it out withdraws its code.
     */
    public suspend fun link(code: String, device: DeviceInfo): SessionView {
        val hash = Tokens.hash(code)
        return db.write { connection ->
            val accountId = connection.queryOne(
                """SELECT l.account_id FROM device_links l JOIN sessions s ON s.id = l.created_by
                   WHERE l.code_hash = ? AND l.expires_at > ? AND s.revoked_at IS NULL AND s.refresh_expires_at > ?""",
                hash, now(), now(),
            ) { UUID.fromString(it.getString(1)) }
            // Deleted whether it was good or not: a code is tried once.
            val deleted = connection.update("DELETE FROM device_links WHERE code_hash = ?", hash)
            val account = accountId?.takeIf { deleted == 1 }?.let { accountById(connection, it) }
                ?: return@write null
            createSession(connection, account, device)
        } ?: throw ProblemException(
            Problem(title = "Invalid code", status = 403, code = AuthCodes.LINK_INVALID, detail = "The code is unknown, used or expired. Show a new one."),
        )
    }

    // ---- administration ----

    /** Whether any account exists yet. */
    public suspend fun hasAccounts(): Boolean =
        db.read { it.queryOne("SELECT 1 FROM accounts") { true } ?: false }

    /** Creates an account directly (the command line, the development seed). */
    public suspend fun createAccount(username: String, displayName: String, password: String, role: String): AccountRecord {
        require(role in Roles.ALL) { "Unknown role: $role" }
        val kept = usernameOf(username)
        require(USERNAME.matches(kept)) { "A username has 2 to 32 characters: letters from a to z, digits, '.', '_' and '-', and starts with a letter or a digit" }
        require(password.length >= MIN_PASSWORD) { "A password has at least $MIN_PASSWORD characters" }
        val hash = passwords.hash(password)
        return db.write { connection ->
            require(findAccount(connection, kept) == null) { "The username $kept is taken" }
            insertAccount(connection, kept, displayName, hash, role)
        }
    }

    /**
     * Gives the account named [username] a new password without the old one, for the command line:
     * whoever can run that can read the database anyway. With [totpOff] it signs in without an
     * authenticator app again. Whatever is signed in stays so and is what this returns, for the
     * operator to pass on: if somebody else knew the old password, they may be among it. Null when
     * there is no such account.
     */
    public suspend fun resetPassword(username: String, password: String, totpOff: Boolean): StillSignedIn? {
        require(password.length >= MIN_PASSWORD) { "A password has at least $MIN_PASSWORD characters" }
        val hash = passwords.hash(password)
        return db.write { connection ->
            val account = findAccount(connection, usernameOf(username)) ?: return@write null
            connection.update("UPDATE accounts SET password_hash = ? WHERE id = ?", hash, account.id.toString())
            if (totpOff) {
                connection.update("DELETE FROM totp WHERE account_id = ?", account.id.toString())
                connection.update("DELETE FROM recovery_codes WHERE account_id = ?", account.id.toString())
            }
            fun count(sql: String, vararg values: Any): Int = connection.queryOne(sql, account.id.toString(), *values) { it.getInt(1) } ?: 0
            val sessions = "SELECT COUNT(*) FROM sessions WHERE account_id = ? AND kind = ? AND revoked_at IS NULL AND refresh_expires_at > ?"
            StillSignedIn(
                devices = count(sessions, DEVICE, now()),
                apiTokens = count(sessions, TOKEN, now()),
                passkeys = count("SELECT COUNT(*) FROM passkeys WHERE account_id = ?"),
            )
        }
    }

    /** The account named [username], in capital or small letters, if there is one. */
    public suspend fun findAccount(username: String): AccountRecord? = db.read { findAccount(it, usernameOf(username)) }

    /** Makes an invite token for an account with [role]; only its hash is stored. */
    public suspend fun createInvite(role: String = Roles.MEMBER, createdBy: UUID? = null): String {
        require(role in Roles.ALL) { "Unknown role: $role" }
        val token = Tokens.next()
        db.write { insertInvite(it, token, INVITE, role, createdBy, config.inviteTtl) }
        return token
    }

    /** An invite for one member's account, made by [principal], who must be an admin. */
    public suspend fun invite(principal: Principal): InviteView {
        requireAdmin(principal)
        val expires = clock.instant() + config.inviteTtl
        val token = createInvite(Roles.MEMBER, principal.accountId)
        return InviteView(inviteId(Tokens.hash(token)).toString(), token, expires.toString())
    }

    /** The invites nobody used yet, whoever made them, oldest first; for an admin. */
    public suspend fun openInvites(principal: Principal): InviteList {
        requireAdmin(principal)
        return InviteList(
            db.read { connection ->
                connection.queryList(
                    "SELECT i.token_hash, i.role, i.created_at, i.expires_at, a.username FROM invites i LEFT JOIN accounts a ON a.id = i.created_by " +
                        "WHERE i.purpose = ? AND i.used_at IS NULL AND i.expires_at > ? ORDER BY i.created_at, i.token_hash",
                    INVITE, now(),
                ) { row ->
                    OpenInvite(
                        id = inviteId(row.getString("token_hash")).toString(),
                        role = row.getString("role"),
                        createdAt = Instant.ofEpochMilli(row.getLong("created_at")).toString(),
                        expiresAt = Instant.ofEpochMilli(row.getLong("expires_at")).toString(),
                        createdBy = row.getString("username"),
                    )
                }
            },
        )
    }

    /** Withdraws the open invite [id], so that it makes no account any more; for an admin. */
    public suspend fun withdrawInvite(principal: Principal, id: UUID) {
        requireAdmin(principal)
        db.write { connection ->
            val hash = connection.queryList("SELECT token_hash FROM invites WHERE purpose = ? AND used_at IS NULL AND expires_at > ?", INVITE, now()) { it.getString(1) }
                .firstOrNull { inviteId(it) == id }
            // Once more unused: somebody may be making an account with it right now.
            if (hash == null || connection.update("DELETE FROM invites WHERE token_hash = ? AND used_at IS NULL", hash) == 0) {
                throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "No such open invite."))
            }
        }
    }

    private suspend fun requireAdmin(principal: Principal) {
        if (account(principal).role != Roles.ADMIN) {
            throw ProblemException(Problem(title = "Forbidden", status = 403, code = AuthCodes.ADMIN_REQUIRED, detail = "Only an admin of this server may invite."))
        }
    }

    /**
     * While no account exists, replaces any earlier setup token with a new one and returns it;
     * registering with it makes the first account, an admin. Null once an account exists.
     */
    public suspend fun renewSetupToken(): String? = db.write { connection ->
        if (connection.queryOne("SELECT 1 FROM accounts") { true } != null) return@write null
        connection.update("DELETE FROM invites WHERE purpose = 'setup'")
        Tokens.next().also { insertInvite(connection, it, "setup", Roles.ADMIN, null, config.setupTtl) }
    }

    // ---- inside transactions ----

    /** The secret of the account's TOTP and the step of the last code used, if TOTP is on. */
    private fun confirmedTotp(connection: Connection, accountId: UUID): Pair<String, Long?>? =
        connection.queryOne(
            "SELECT secret, last_step FROM totp WHERE account_id = ? AND confirmed_at IS NOT NULL",
            accountId.toString(),
        ) { it.getString(1) to it.getLongOrNull("last_step") }

    /**
     * Whether [code] is a TOTP code after the last one used, or an unused recovery code; uses it
     * up either way. The update is conditional, so that two sign-ins with one code cannot both pass.
     */
    private fun useSecondFactor(connection: Connection, accountId: UUID, totp: Pair<String, Long?>, code: String): Boolean {
        val compact = code.filter { it.isLetterOrDigit() }
        val step = Totp.match(totp.first, compact, clock.instant().epochSecond, totp.second)
        if (step != null) {
            return connection.update(
                "UPDATE totp SET last_step = ? WHERE account_id = ? AND (last_step IS NULL OR last_step < ?)",
                step, accountId.toString(), step,
            ) == 1
        }
        if (compact.length != RECOVERY_CODE_LENGTH) return false
        return connection.update(
            "DELETE FROM recovery_codes WHERE code_hash = ? AND account_id = ?",
            Tokens.hash(compact.lowercase()), accountId.toString(),
        ) == 1
    }

    private fun replaceRecoveryCodes(connection: Connection, accountId: UUID): RecoveryCodes {
        connection.update("DELETE FROM recovery_codes WHERE account_id = ?", accountId.toString())
        val codes = List(RECOVERY_CODES) { Totp.base32(ByteArray(10).also(random::nextBytes)).lowercase() }
        for (code in codes) {
            connection.update(
                "INSERT INTO recovery_codes (code_hash, account_id, created_at) VALUES (?, ?, ?)",
                Tokens.hash(code), accountId.toString(), now(),
            )
        }
        // Shown in groups of four, which are easier to copy; any grouping is accepted.
        return RecoveryCodes(codes.map { it.chunked(4).joinToString("-") })
    }

    private fun totpStatus(connection: Connection, accountId: UUID): TotpStatus {
        val enabledAt = connection.queryOne(
            "SELECT confirmed_at FROM totp WHERE account_id = ? AND confirmed_at IS NOT NULL",
            accountId.toString(),
        ) { it.getLong(1) } ?: return TotpStatus(enabled = false)
        val left = connection.queryOne("SELECT COUNT(*) FROM recovery_codes WHERE account_id = ?", accountId.toString()) { it.getInt(1) } ?: 0
        return TotpStatus(enabled = true, enabledAt = Instant.ofEpochMilli(enabledAt).toString(), recoveryCodesLeft = left)
    }

    private fun createSession(connection: Connection, account: AccountRecord, device: DeviceInfo): SessionView {
        val id = ids.next()
        val now = now()
        val session = SessionRow(
            id = id,
            accountId = account.id,
            name = device.name,
            platform = device.platform,
            createdAt = now,
            lastSeenOn = today(),
            accessExpiresAt = 0,
            refreshExpiresAt = 0,
            revokedAt = null,
        )
        connection.update(
            """INSERT INTO sessions (id, account_id, name, platform, created_at, last_seen_on, access_hash, access_expires_at, refresh_hash, refresh_expires_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 0)""",
            id.toString(), account.id.toString(), device.name, device.platform, now, session.lastSeenOn,
            // Placeholders until issueTokens writes the real hashes: unique, and never a hash of a token.
            "pending-a-$id", "pending-r-$id",
        )
        return issueTokens(connection, session, account)
    }

    /** New access and refresh tokens for [session], replacing its old ones. */
    private fun issueTokens(connection: Connection, session: SessionRow, known: AccountRecord? = null): SessionView {
        val access = Tokens.next()
        val refresh = Tokens.next()
        val now = clock.instant()
        val accessExpires = now.plus(config.accessTtl).toEpochMilli()
        val refreshExpires = now.plus(config.refreshTtl).toEpochMilli()
        val today = today()
        connection.update(
            "UPDATE sessions SET access_hash = ?, access_expires_at = ?, refresh_hash = ?, refresh_expires_at = ?, last_seen_on = ? WHERE id = ?",
            Tokens.hash(access), accessExpires, Tokens.hash(refresh), refreshExpires, today, session.id.toString(),
        )
        val account = known ?: accountById(connection, session.accountId) ?: error("A session without an account")
        val principal = Principal(account.id, session.id)
        return SessionView(
            accessToken = access,
            accessExpiresAt = Instant.ofEpochMilli(accessExpires).toString(),
            refreshToken = refresh,
            refreshExpiresAt = Instant.ofEpochMilli(refreshExpires).toString(),
            account = view(connection, account),
            device = session.copy(lastSeenOn = today).view(principal),
        )
    }

    private fun insertAccount(connection: Connection, username: String, displayName: String, passwordHash: String, role: String): AccountRecord {
        val account = AccountRecord(ids.next(), username, displayName, role, Instant.ofEpochMilli(now()))
        val createdAt = account.createdAt.toEpochMilli()
        connection.update(
            "INSERT INTO accounts (id, username, display_name, password_hash, role, created_at) VALUES (?, ?, ?, ?, ?, ?)",
            account.id.toString(), username, displayName, passwordHash, role, createdAt,
        )
        // Every account has a personal space from the start; its data lives there (B2).
        val space = ids.next().toString()
        connection.update("INSERT INTO spaces (id, kind, name, created_at) VALUES (?, 'personal', 'Personal', ?)", space, createdAt)
        connection.update("INSERT INTO space_members (space_id, account_id, role, joined_at) VALUES (?, ?, 'owner', ?)", space, account.id.toString(), createdAt)
        return account
    }

    private fun insertInvite(connection: Connection, token: String, purpose: String, role: String, createdBy: UUID?, ttl: Duration) {
        val now = now()
        connection.update(
            "INSERT INTO invites (token_hash, purpose, role, created_by, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
            Tokens.hash(token), purpose, role, createdBy?.toString(), now, now + ttl.toMillis(),
        )
    }

    /** The role an unused, unexpired invite gives, or null. */
    private fun findInvite(connection: Connection, hash: String): String? =
        connection.queryOne("SELECT role FROM invites WHERE token_hash = ? AND used_at IS NULL AND expires_at > ?", hash, now()) { it.getString(1) }

    private fun revoke(connection: Connection, sessionId: UUID) {
        connection.update("UPDATE sessions SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", now(), sessionId.toString())
    }

    private fun ownSession(connection: Connection, principal: Principal, deviceId: UUID, kind: String = DEVICE): SessionRow =
        connection.queryOne(
            "SELECT * FROM sessions WHERE id = ? AND account_id = ? AND kind = ? AND revoked_at IS NULL",
            deviceId.toString(), principal.accountId.toString(), kind,
        ) { sessionRow(it) } ?: throw ProblemException(
            Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = if (kind == DEVICE) "No such device." else "No such API token."),
        )

    private fun findAccount(connection: Connection, username: String): AccountRecord? =
        connection.queryOne("SELECT * FROM accounts WHERE username = ?", username) { accountRow(it) }

    private fun accountById(connection: Connection, id: UUID): AccountRecord? =
        connection.queryOne("SELECT * FROM accounts WHERE id = ?", id.toString()) { accountRow(it) }

    private fun passwordHash(connection: Connection, id: UUID): String? =
        connection.queryOne("SELECT password_hash FROM accounts WHERE id = ?", id.toString()) { it.getString(1) }

    private fun findSession(connection: Connection, column: String, hash: String): SessionRow? =
        connection.queryOne("SELECT * FROM sessions WHERE $column = ?", hash) { sessionRow(it) }

    private fun view(connection: Connection, account: AccountRecord): AccountView {
        val space = connection.queryOne(
            "SELECT s.id FROM spaces s JOIN space_members m ON m.space_id = s.id WHERE m.account_id = ? AND s.kind = 'personal'",
            account.id.toString(),
        ) { it.getString(1) } ?: error("An account without a personal space")
        return AccountView(
            id = account.id.toString(),
            username = account.username,
            displayName = account.displayName,
            role = account.role,
            personalSpaceId = space,
            createdAt = account.createdAt.toString(),
        )
    }

    private fun now(): Long = clock.millis()

    /** The first millisecond of [instant]'s day in UTC. */
    private fun startOfDay(instant: Instant): Long = instant.truncatedTo(ChronoUnit.DAYS).toEpochMilli()

    private fun today(): String = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toString()

    private data class SessionRow(
        val id: UUID,
        val accountId: UUID,
        val name: String,
        val platform: String,
        val createdAt: Long,
        val lastSeenOn: String,
        val accessExpiresAt: Long,
        val refreshExpiresAt: Long,
        val revokedAt: Long?,
        val scopes: Set<String>? = null,
    ) {
        fun tokenView() = ApiTokenView(
            id = id.toString(),
            name = name,
            scopes = scopes.orEmpty().sorted(),
            createdAt = Instant.ofEpochMilli(createdAt).toString(),
            expiresAt = Instant.ofEpochMilli(accessExpiresAt).toString(),
            lastUsedOn = lastSeenOn,
        )

        fun view(principal: Principal) = DeviceView(
            id = id.toString(),
            name = name,
            platform = platform,
            createdAt = Instant.ofEpochMilli(createdAt).toString(),
            lastSeenOn = lastSeenOn,
            current = id == principal.sessionId,
        )
    }

    private sealed interface SecondFactor {
        class Passed(val session: SessionView) : SecondFactor
        data object Missing : SecondFactor
        data object Wrong : SecondFactor
    }

    private sealed interface RefreshOutcome {
        class Refreshed(val session: SessionView) : RefreshOutcome
        class Failed(val code: String) : RefreshOutcome
    }

    private fun sessionRow(row: ResultSet) = SessionRow(
        id = UUID.fromString(row.getString("id")),
        accountId = UUID.fromString(row.getString("account_id")),
        name = row.getString("name"),
        platform = row.getString("platform"),
        createdAt = row.getLong("created_at"),
        lastSeenOn = row.getString("last_seen_on"),
        accessExpiresAt = row.getLong("access_expires_at"),
        refreshExpiresAt = row.getLong("refresh_expires_at"),
        revokedAt = row.getLongOrNull("revoked_at"),
        scopes = if (row.getString("kind") == TOKEN) row.getString("scopes").orEmpty().split(' ').filter { it.isNotEmpty() }.toSet() else null,
    )

    private fun accountRow(row: ResultSet) = AccountRecord(
        id = UUID.fromString(row.getString("id")),
        username = row.getString("username"),
        displayName = row.getString("display_name"),
        role = row.getString("role"),
        createdAt = Instant.ofEpochMilli(row.getLong("created_at")),
    )

    public companion object {
        /** [typed] as usernames are kept and compared: in small letters, so that "Anna" and "anna" are one account. */
        public fun usernameOf(typed: String): String = typed.lowercase()

        /** What a username is, once [usernameOf] made it small. */
        public val USERNAME: Regex = Regex("^[a-z0-9][a-z0-9._-]{1,31}$")

        /** The shortest password (`RegisterRequest.password`). */
        public const val MIN_PASSWORD: Int = 10

        /** The most API tokens an account may have at once (not deleted, not expired). */
        public const val MAX_API_TOKENS: Int = 50

        /** The longest an API token lives (`ApiTokenCreate.expires_in_days`). */
        public const val MAX_API_TOKEN_DAYS: Int = 365

        /**
         * What every API token starts with, so that secret scanners and people can tell one
         * from a device's token; the rest is a [Tokens.next].
         */
        public const val TOKEN_PREFIX: String = "kpui_pat_"

        /** How many recovery codes an account gets. */
        public const val RECOVERY_CODES: Int = 10

        /** The characters of a recovery code: 80 random bits in base32. */
        private const val RECOVERY_CODE_LENGTH = 16

        /** The issuer authenticator apps show beside the account. */
        private const val TOTP_ISSUER = "kpui"

        private val random = java.security.SecureRandom()

        private fun totpEnabled() = ProblemException(
            Problem(title = "TOTP is on", status = 409, code = AuthCodes.TOTP_ENABLED, detail = "Turn TOTP off before setting it up anew."),
        )

        private fun totpOff() = ProblemException(
            Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "TOTP is not on for this account."),
        )

        private const val DEVICE = "device"
        private const val TOKEN = "token"

        /** The 403 of a password confirmation that did not match. */
        public fun passwordMismatch(): ProblemException = ProblemException(
            Problem(title = "Wrong password", status = 403, code = AuthCodes.PASSWORD_MISMATCH, detail = "The password does not match the account."),
        )

        private fun refreshDetail(code: String) = when (code) {
            AuthCodes.SESSION_REVOKED -> "This device was signed out. Sign in again."
            AuthCodes.TOKEN_EXPIRED -> "The refresh token expired. Sign in again."
            else -> "The refresh token is not valid. Sign in again."
        }

        /** The purpose of an invite; the setup token's is `setup`. */
        private const val INVITE = "invite"

        /**
         * What an invite is called in the API. Its row has only the token's hash, 256 random bits
         * that need not be told whole: half of them name it, and lead to neither token nor hash.
         */
        private fun inviteId(tokenHash: String): UUID =
            UUID(tokenHash.substring(0, 16).toULong(16).toLong(), tokenHash.substring(16, 32).toULong(16).toLong())

        private fun inviteInvalid() = ProblemException(
            Problem(title = "Invalid invite", status = 403, code = AuthCodes.INVITE_INVALID, detail = "The invite is unknown, used or expired."),
        )

        private fun usernameTaken() = ProblemException(
            Problem(title = "Username taken", status = 409, code = AuthCodes.USERNAME_TAKEN, detail = "Another account has this username."),
        )

        /** A 401 problem with [code], with the `WWW-Authenticate` header RFC 6750 asks for. */
        public fun unauthorized(code: String, detail: String): ProblemException = ProblemException(
            Problem(title = "Unauthorized", status = 401, code = code, detail = detail),
            headers = mapOf("WWW-Authenticate" to "Bearer"),
        )

        /** Device cursors are the last id of a page, opaque to clients. */
        internal fun encodeCursor(lastId: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(lastId.toByteArray())

        internal fun decodeCursor(cursor: String): String = try {
            String(Base64.getUrlDecoder().decode(cursor)).also { UUID.fromString(it) }
        } catch (_: IllegalArgumentException) {
            throw dev.kpui.backend.core.invalidRequest(listOf(dev.kpui.backend.core.FieldError("cursor", "is not a cursor of this list")))
        }
    }
}

/**
 * The rate limits of the routes that check a secret (docs/architecture.md, "Rate limits"):
 * sign-in per username and per client address with growing delays, registration and refresh per
 * client address. The address limits are looser, since a household behind one router shares one.
 */
public class AuthLimits(clock: Clock) {
    /** Failed sign-ins per username: five free, then 1 s, 2 s, 4 s, ... up to 15 minutes. */
    public val loginPerUsername: FailureLimiter = FailureLimiter(clock, freeFailures = 5)

    /** Failed sign-ins per client address. */
    public val loginPerAddress: FailureLimiter = FailureLimiter(clock, freeFailures = 20)

    /** Failed registrations (wrong invites, taken usernames) per client address. */
    public val registerPerAddress: FailureLimiter = FailureLimiter(clock, freeFailures = 10)

    /** Failed device links (wrong or used codes) per client address. */
    public val linkPerAddress: FailureLimiter = FailureLimiter(clock, freeFailures = 10)

    /**
     * Options for signing in with a passkey, per client address: they cost nothing to guess with,
     * but each holds a challenge in memory until it expires.
     */
    public val passkeyOptionsPerAddress: RequestLimiter = RequestLimiter(clock, perMinute = 30, burst = 10)

    /** Failed refreshes per client address. */
    public val refreshPerAddress: FailureLimiter = FailureLimiter(clock, freeFailures = 20)

    /** Every other authenticated request, per device session: a guard against runaway clients. */
    public val perSession: RequestLimiter = RequestLimiter(clock, perMinute = 600, burst = 200)
}
