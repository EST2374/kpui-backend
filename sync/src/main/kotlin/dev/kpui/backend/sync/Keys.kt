package dev.kpui.backend.sync

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * The server's part of end-to-end encryption (B12): it keeps public keys and wrapped space keys
 * and hands them out, and it never holds a secret. Every space key is made on a device, wrapped
 * there for each recipient (the X25519 key of each device of each member, and each member's
 * recovery key) and unwrapped on the recipient's device.
 *
 * - A device sets its public keys once ([setDeviceKeys]).
 * - The owner turns encryption on, and rotates, by adding a new key with its envelopes
 *   ([createKey]); from then on the space takes only payloads encrypted under one of its keys.
 * - A member whose device has a key wraps it for a device that has none yet ([addEnvelopes]):
 *   a new phone, a member who joined.
 * - When a recipient that holds the current key is gone (a device signed out, a member left),
 *   [spaceKeys] says `rotation_needed`, and the owner's device rotates; the new key's envelopes
 *   go to the remaining recipients only, and the gone ones' envelopes are dropped.
 */
public class Keys(
    private val db: Database,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
) : AccountData {
    // ---- device and recovery keys ----

    /** Sets the public keys of [principal]'s device; the same keys again change nothing. */
    public suspend fun setDeviceKeys(principal: Principal, upload: DeviceKeysUpload): Pair<DeviceKeysView, Boolean> = db.write { connection ->
        checkKeys(listOf("encryption_key" to upload.encryptionKey, "signing_key" to upload.signingKey))
        val session = principal.sessionId.toString()
        // Insert or nothing, then look: two requests of one device at once must not both insert.
        val created = connection.update(
            "INSERT INTO device_keys (session_id, account_id, encryption_key, signing_key, created_at) VALUES (?, ?, ?, ?, ?) ON CONFLICT (session_id) DO NOTHING",
            session, principal.accountId.toString(), upload.encryptionKey, upload.signingKey, clock.millis(),
        ) == 1
        val stored = deviceKeys(connection, session)!!
        if (stored.encryptionKey != upload.encryptionKey || stored.signingKey != upload.signingKey) {
            throw ProblemException(
                Problem(title = "Keys set", status = 409, code = KeyCodes.DEVICE_KEYS_SET, detail = "A device sets its keys once; sign in again as a new device for new keys."),
            )
        }
        stored to created
    }

    /** The keys of [principal]'s device. */
    public suspend fun ownDeviceKeys(principal: Principal): DeviceKeysView = db.read { connection ->
        deviceKeys(connection, principal.sessionId.toString()) ?: throw notFound("The device has no keys yet.")
    }

    /**
     * Sets the account's recovery key. A new one drops the envelopes made for the old one: the
     * devices wrap the space keys for the new one again.
     */
    public suspend fun setRecoveryKey(principal: Principal, upload: RecoveryKeyUpload): RecoveryKeyView = db.write { connection ->
        checkKeys(listOf("public_key" to upload.publicKey))
        val account = principal.accountId.toString()
        val existing = connection.queryOne("SELECT public_key FROM recovery_keys WHERE account_id = ?", account) { it.getString(1) }
        if (existing != upload.publicKey) {
            connection.update("DELETE FROM key_envelopes WHERE recipient_kind = ? AND recipient_id = ?", RECOVERY, account)
            // One statement, so that two devices setting a key at once leave one of the two.
            connection.update(
                """INSERT INTO recovery_keys (account_id, public_key, created_at) VALUES (?, ?, ?)
                   ON CONFLICT (account_id) DO UPDATE SET public_key = excluded.public_key, created_at = excluded.created_at""",
                account, upload.publicKey, clock.millis(),
            )
        }
        recoveryKey(connection, account)!!
    }

    /** The account's recovery key. */
    public suspend fun recoveryKey(principal: Principal): RecoveryKeyView = db.read { connection ->
        recoveryKey(connection, principal.accountId.toString()) ?: throw notFound("The account has no recovery key.")
    }

    // ---- space keys ----

    /** The encryption state of [spaceId] for any member: its keys and who may hold them. */
    public suspend fun spaceKeys(principal: Principal, spaceId: String): SpaceKeysView = db.read { connection ->
        role(connection, principal, spaceId)
        state(connection, spaceId)
    }

    /**
     * Adds key [NewSpaceKey.keyId] to [spaceId] and makes it the current one; only the owner may.
     * The envelopes must include one for the calling device, so that the key is never lost.
     */
    public suspend fun createKey(principal: Principal, spaceId: String, request: NewSpaceKey): SpaceKeysView {
        val view = db.write { connection ->
            if (role(connection, principal, spaceId) != Spaces.ROLE_OWNER) {
                throw ProblemException(Problem(title = "Not the owner", status = 403, code = SyncCodes.NO_ACCESS, detail = "Only the space's owner turns encryption on and rotates its key."))
            }
            val errors = mutableListOf<FieldError>()
            if (!KEY_ID.matches(request.keyId)) errors += FieldError("key_id", "must be 1 to 128 letters, digits, '-' or '_'")
            val self = principal.sessionId.toString()
            if (deviceKeys(connection, self) == null) {
                throw ProblemException(Problem(title = "No device keys", status = 409, code = KeyCodes.DEVICE_KEYS_MISSING, detail = "Set this device's keys first."))
            }
            if (request.envelopes.none { it.recipient == DEVICE && it.recipientId == self }) {
                errors += FieldError("envelopes", "must include one for this device")
            }
            if (errors.isNotEmpty()) throw invalid(errors)
            val recipients = recipients(connection, spaceId)
            checkEnvelopes(request.envelopes, recipients.map { it.recipient to it.recipientId }.toSet())
            val now = clock.millis()
            // Insert or nothing: of two requests with one id at once, the second hears that the key exists.
            val made = connection.update(
                "INSERT INTO space_keys (space_id, key_id, created_at, created_by_device) VALUES (?, ?, ?, ?) ON CONFLICT (space_id, key_id) DO NOTHING",
                spaceId, request.keyId, now, self,
            ) == 1
            if (!made) throw ProblemException(Problem(title = "Key exists", status = 409, code = KeyCodes.KEY_EXISTS, detail = "The space has a key of this id; make a new id."))
            insert(connection, spaceId, request.keyId, request.envelopes, self, now)
            connection.update("UPDATE spaces SET key_id = ? WHERE id = ?", request.keyId, spaceId)
            // Recipients that are gone keep nothing: they lost access with the old key's rotation.
            val current = recipients.map { "${it.recipient}:${it.recipientId}" }.toSet()
            connection.queryList("SELECT DISTINCT recipient_kind, recipient_id FROM key_envelopes WHERE space_id = ?", spaceId) { it.getString(1) to it.getString(2) }
                .filter { "${it.first}:${it.second}" !in current }
                .forEach { connection.update("DELETE FROM key_envelopes WHERE space_id = ? AND recipient_kind = ? AND recipient_id = ?", spaceId, it.first, it.second) }
            state(connection, spaceId)
        }
        sync.membershipChanged(db.read { connection -> memberIds(connection, spaceId) }, spaceId)
        return view
    }

    /**
     * Adds envelopes of key [keyId] for recipients that have none; envelopes that exist stay as
     * they are. Any member may, from a device that holds the key itself.
     */
    public suspend fun addEnvelopes(principal: Principal, spaceId: String, keyId: String, upload: EnvelopesUpload): EnvelopesAdded = db.write { connection ->
        role(connection, principal, spaceId)
        val self = principal.sessionId.toString()
        connection.queryOne("SELECT 1 FROM space_keys WHERE space_id = ? AND key_id = ?", spaceId, keyId) { true } ?: throw notFound("The space has no such key.")
        val holds = connection.queryOne(
            "SELECT 1 FROM key_envelopes WHERE space_id = ? AND key_id = ? AND recipient_kind = ? AND recipient_id = ?",
            spaceId, keyId, DEVICE, self,
        ) { true } ?: false
        if (!holds) {
            throw ProblemException(Problem(title = "Key not held", status = 403, code = SyncCodes.NO_ACCESS, detail = "Only a device that holds the key wraps it for others."))
        }
        checkEnvelopes(upload.envelopes, recipients(connection, spaceId).map { it.recipient to it.recipientId }.toSet())
        // Every device that holds the key hears of a new recipient at the same moment and wraps for
        // it; the first envelope stays, and the others are told that they added nothing.
        EnvelopesAdded(insert(connection, spaceId, keyId, upload.envelopes, self, clock.millis()))
    }

    /** The envelopes of [spaceId] that [principal]'s device can open: its own and its account's recovery key's. */
    public suspend fun envelopes(principal: Principal, spaceId: String): EnvelopeList = db.read { connection ->
        role(connection, principal, spaceId)
        EnvelopeList(
            connection.queryList(
                """SELECT * FROM key_envelopes WHERE space_id = ? AND ((recipient_kind = ? AND recipient_id = ?) OR (recipient_kind = ? AND recipient_id = ?))
                   ORDER BY created_at, key_id, recipient_kind""",
                spaceId, DEVICE, principal.sessionId.toString(), RECOVERY, principal.accountId.toString(),
            ) { envelopeRow(it) },
        )
    }

    /** Whether [spaceId] is end-to-end encrypted: it has a key, and the server reads no content there. */
    public suspend fun isEncrypted(spaceId: String): Boolean = db.read { connection ->
        connection.queryOne("SELECT key_id FROM spaces WHERE id = ?", spaceId) { it.getString(1) } != null
    }

    // ---- export and retention ----

    override suspend fun exportFiles(accountId: UUID): Map<String, String> {
        val account = accountId.toString()
        val export = db.read { connection ->
            val devices = connection.queryList(
                "SELECT * FROM device_keys WHERE account_id = ? ORDER BY session_id", account,
            ) { deviceRow(it) }
            // What was wrapped for the account: with the recovery secret (or a device's key), the
            // ciphertext of its spaces in the same export can be opened without the server.
            val envelopes = connection.queryList(
                """SELECT * FROM key_envelopes WHERE (recipient_kind = ? AND recipient_id = ?)
                   OR (recipient_kind = ? AND recipient_id IN (SELECT session_id FROM device_keys WHERE account_id = ?))
                   ORDER BY space_id, created_at, key_id, recipient_kind, recipient_id""",
                RECOVERY, account, DEVICE, account,
            ) { ExportedEnvelope(it.getString("space_id"), envelopeRow(it)) }
            KeysExport(devices, recoveryKey(connection, account), envelopes)
        }
        if (export.devices.isEmpty() && export.recoveryKey == null && export.envelopes.isEmpty()) return emptyMap()
        return mapOf("encryption-keys.json" to exportJson.encodeToString(KeysExport.serializer(), export))
    }

    /**
     * Drops envelopes of keys that are no longer current for devices whose session is gone: nobody
     * can fetch them any more. Envelopes of the current key stay, since they tell
     * [spaceKeys] that a rotation is needed.
     */
    override suspend fun purge(expiredBefore: Instant): Int = db.write { connection ->
        connection.update(
            """DELETE FROM key_envelopes WHERE recipient_kind = ?
               AND NOT EXISTS (SELECT 1 FROM sessions s WHERE s.id = key_envelopes.recipient_id)
               AND key_id <> COALESCE((SELECT sp.key_id FROM spaces sp WHERE sp.id = key_envelopes.space_id), '')""",
            DEVICE,
        )
    }

    // ---- helpers ----

    private fun state(connection: Connection, spaceId: String): SpaceKeysView {
        val current = connection.queryOne("SELECT key_id FROM spaces WHERE id = ?", spaceId) { it.getString(1) }
        val keys = connection.queryList("SELECT key_id, created_at FROM space_keys WHERE space_id = ? ORDER BY created_at, key_id", spaceId) {
            SpaceKeyView(it.getString(1), iso(it.getLong(2)))
        }
        val holders = current?.let { key ->
            connection.queryList("SELECT recipient_kind, recipient_id FROM key_envelopes WHERE space_id = ? AND key_id = ?", spaceId, key) {
                "${it.getString(1)}:${it.getString(2)}"
            }.toSet()
        }.orEmpty()
        val recipients = recipients(connection, spaceId).map { it.copy(hasCurrentKey = "${it.recipient}:${it.recipientId}" in holders) }
        val active = recipients.map { "${it.recipient}:${it.recipientId}" }.toSet()
        return SpaceKeysView(spaceId, current, rotationNeeded = (holders - active).isNotEmpty(), keys = keys, recipients = recipients)
    }

    /** Who may hold the space's key: the signed-in devices of its members that set keys, and the members' recovery keys. */
    private fun recipients(connection: Connection, spaceId: String): List<KeyRecipient> {
        val now = clock.millis()
        val devices = connection.queryList(
            """SELECT k.session_id, k.account_id, k.encryption_key, k.signing_key FROM device_keys k
               JOIN sessions s ON s.id = k.session_id
               JOIN space_members m ON m.account_id = k.account_id AND m.space_id = ?
               WHERE s.revoked_at IS NULL AND s.refresh_expires_at > ? AND s.kind = 'device'
               ORDER BY k.account_id, k.session_id""",
            spaceId, now,
        ) { KeyRecipient(DEVICE, it.getString(1), it.getString(2), it.getString(3), it.getString(4), hasCurrentKey = false) }
        val recovery = connection.queryList(
            """SELECT r.account_id, r.public_key FROM recovery_keys r JOIN space_members m ON m.account_id = r.account_id AND m.space_id = ?
               ORDER BY r.account_id""",
            spaceId,
        ) { KeyRecipient(RECOVERY, it.getString(1), it.getString(1), it.getString(2), null, hasCurrentKey = false) }
        return devices + recovery
    }

    private fun checkEnvelopes(envelopes: List<EnvelopeUpload>, recipients: Set<Pair<String, String>>) {
        val errors = mutableListOf<FieldError>()
        if (envelopes.size > MAX_ENVELOPES) errors += FieldError("envelopes", "must have at most $MAX_ENVELOPES items")
        val seen = HashSet<Pair<String, String>>()
        envelopes.forEachIndexed { i, envelope ->
            val at = "envelopes[$i]"
            if (envelope.recipient != DEVICE && envelope.recipient != RECOVERY) errors += FieldError("$at.recipient", "must be device or recovery")
            if (envelope.wrapped.isEmpty() || envelope.wrapped.length > MAX_WRAPPED || !BASE64URL.matches(envelope.wrapped)) {
                errors += FieldError("$at.wrapped", "must be base64url of at most $MAX_WRAPPED characters")
            }
            if (!seen.add(envelope.recipient to envelope.recipientId)) errors += FieldError("$at.recipient_id", "is named twice")
        }
        if (errors.isNotEmpty()) throw invalid(errors)
        val unknown = envelopes.withIndex().filter { (it.value.recipient to it.value.recipientId) !in recipients }
        if (unknown.isNotEmpty()) {
            throw ProblemException(
                Problem(
                    title = "Unknown recipient",
                    status = 422,
                    code = KeyCodes.RECIPIENT_UNKNOWN,
                    detail = "Every envelope must be for a signed-in device of a member that set its keys, or a member's recovery key.",
                    errors = unknown.map { FieldError("envelopes[${it.index}].recipient_id", "is not a recipient of the space") },
                ),
            )
        }
    }

    /** Stores [envelopes] for recipients that have none of [keyId] yet; returns how many were new. */
    private fun insert(connection: Connection, spaceId: String, keyId: String, envelopes: List<EnvelopeUpload>, byDevice: String, now: Long): Int =
        envelopes.sumOf { envelope ->
            connection.update(
                """INSERT INTO key_envelopes (space_id, key_id, recipient_kind, recipient_id, wrapped, by_device, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT (space_id, key_id, recipient_kind, recipient_id) DO NOTHING""",
                spaceId, keyId, envelope.recipient, envelope.recipientId, envelope.wrapped, byDevice, now,
            )
        }

    /** The role of [principal]'s account in [spaceId]; a space it is not in is not found. */
    private fun role(connection: Connection, principal: Principal, spaceId: String): String =
        connection.queryOne("SELECT role FROM space_members WHERE space_id = ? AND account_id = ?", spaceId, principal.accountId.toString()) { it.getString(1) }
            ?: throw notFound("No such space.")

    private fun memberIds(connection: Connection, spaceId: String): List<String> =
        connection.queryList("SELECT account_id FROM space_members WHERE space_id = ?", spaceId) { it.getString(1) }

    private fun deviceKeys(connection: Connection, sessionId: String): DeviceKeysView? =
        connection.queryOne("SELECT * FROM device_keys WHERE session_id = ?", sessionId) { deviceRow(it) }

    private fun deviceRow(row: java.sql.ResultSet) = DeviceKeysView(
        deviceId = row.getString("session_id"),
        accountId = row.getString("account_id"),
        encryptionKey = row.getString("encryption_key"),
        signingKey = row.getString("signing_key"),
        createdAt = iso(row.getLong("created_at")),
    )

    private fun envelopeRow(row: java.sql.ResultSet) = EnvelopeView(
        keyId = row.getString("key_id"),
        recipient = row.getString("recipient_kind"),
        recipientId = row.getString("recipient_id"),
        wrapped = row.getString("wrapped"),
        byDeviceId = row.getString("by_device"),
        createdAt = iso(row.getLong("created_at")),
    )

    private fun recoveryKey(connection: Connection, accountId: String): RecoveryKeyView? =
        connection.queryOne("SELECT public_key, created_at FROM recovery_keys WHERE account_id = ?", accountId) { RecoveryKeyView(it.getString(1), iso(it.getLong(2))) }

    private fun checkKeys(keys: List<Pair<String, String>>) {
        val errors = keys.filterNot { PUBLIC_KEY.matches(it.second) }.map { FieldError(it.first, "must be a 32-byte key in base64url without padding") }
        if (errors.isNotEmpty()) throw invalid(errors)
    }

    private fun invalid(errors: List<FieldError>) =
        ProblemException(Problem(title = "Invalid request", status = 400, code = ProblemCodes.REQUEST_INVALID, detail = "Some fields are invalid.", errors = errors))

    private fun notFound(detail: String) = ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = detail))

    private fun iso(millis: Long) = Instant.ofEpochMilli(millis).toString()

    /** What the export holds of encryption: public keys, and the space keys wrapped for the account. */
    @Serializable
    private data class KeysExport(val devices: List<DeviceKeysView>, val recoveryKey: RecoveryKeyView? = null, val envelopes: List<ExportedEnvelope> = emptyList())

    /** An envelope with the space it belongs to. */
    @Serializable
    private data class ExportedEnvelope(val spaceId: String, val envelope: EnvelopeView)

    public companion object {
        /** An envelope's recipient: a device, by its id. */
        public const val DEVICE: String = "device"

        /** An envelope's recipient: an account's recovery key, by the account's id. */
        public const val RECOVERY: String = "recovery"

        /** The most envelopes of one request: 50 members with many devices each, and their recovery keys. */
        public const val MAX_ENVELOPES: Int = 2000

        /** The longest wrapped key: an ephemeral public key, a nonce, a 32-byte key and a tag, with room to spare. */
        public const val MAX_WRAPPED: Int = 1024

        private val KEY_ID = Regex("^[A-Za-z0-9_-]{1,128}$")
        private val PUBLIC_KEY = Regex("^[A-Za-z0-9_-]{43}$")
        private val BASE64URL = Regex("^[A-Za-z0-9_-]+$")

        private val exportJson = Json {
            namingStrategy = JsonNamingStrategy.SnakeCase
            explicitNulls = false
            prettyPrint = true
        }
    }
}
