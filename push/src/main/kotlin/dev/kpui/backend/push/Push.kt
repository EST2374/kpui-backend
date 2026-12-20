package dev.kpui.backend.push

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.invalidRequest
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.ServerState
import dev.kpui.backend.db.getLongOrNull
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import dev.kpui.backend.sync.SyncEngine
import dev.kpui.backend.sync.SyncListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.slf4j.LoggerFactory
import java.net.URI
import java.security.SecureRandom
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** How the server sends push messages. */
public data class PushConfig(
    /**
     * Hosts the server may post to over plain HTTP and at private addresses: a distributor's
     * server on the same network (`ntfy` under Compose). Every other endpoint must be an
     * `https` URL of a host with public addresses.
     */
    val allowedHosts: Set<String> = emptySet(),
    /** The least time between two messages to one device; changes in between are told by one. */
    val minInterval: Duration = Duration.ofSeconds(30),
    /**
     * A `mailto:` or `https:` address of the operator, sent to push servers in the VAPID token
     * (RFC 8292 asks for one so that they can reach whoever sends); none if null.
     */
    val contact: String? = null,
)

/**
 * Push without Google (B10; docs/architecture.md, "Notifications"). A device registers the
 * endpoint its UnifiedPush distributor gave it; when something it syncs changes while it has no
 * events stream open, the server posts a message to that endpoint, which wakes the app to pull.
 *
 * A message never carries content, only that something changed, and it is encrypted for the
 * device when the device gave keys (RFC 8291), so the push server learns nothing but that a
 * message went by. Changes are gathered: a device gets at most one message per
 * [PushConfig.minInterval], however much happened.
 */
public class Push(
    private val db: Database,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
    private val config: PushConfig = PushConfig(),
    sender: PushSender? = null,
) : AccountData, SyncListener {
    private val log = LoggerFactory.getLogger(Push::class.java)
    private val random = SecureRandom()
    private val endpoints = Endpoints(config.allowedHosts)
    private val sender: PushSender = sender ?: HttpPushSender(endpoints)

    @Volatile
    private var vapidKeys: Vapid? = null

    // What the next flush has to look at. Guarded by `lock`; none of it survives a restart, and
    // none of it needs to: a message is a hint, and the apps pull at start and on a timer too.
    private val lock = Any()
    private val changedSpaces = HashMap<String, MutableSet<String>>()
    private val changedAccounts = HashSet<String>()
    private val waiting = HashSet<String>()
    private val notBefore = HashMap<String, Long>()
    private val failures = HashMap<String, Int>()
    private val toldByStream = HashMap<String, Long>()

    init {
        sync.addListener(this)
    }

    // ---- the device's subscription ----

    /** What a device needs before it registers with its distributor. */
    public suspend fun configView(): PushConfigView = PushConfigView(vapid().publicKey)

    /** Stores (or replaces) the endpoint of [principal]'s device. */
    public suspend fun register(principal: Principal, registration: PushRegistration): PushSubscription {
        val errors = mutableListOf<FieldError>()
        endpoints.problem(registration.endpoint)?.let { errors += FieldError("endpoint", it) }
        registration.keys?.let { keys ->
            val point = keys.p256dh.takeIf { it.length <= 100 }?.let(Base64Url::decode)
            if (point == null || P256.publicKey(point) == null) errors += FieldError("keys.p256dh", "must be a P-256 public key as an uncompressed point in base64url")
            val auth = keys.auth.takeIf { it.length <= 32 }?.let(Base64Url::decode)
            if (auth == null || auth.size != 16) errors += FieldError("keys.auth", "must be 16 bytes in base64url")
        }
        if (errors.isNotEmpty()) throw invalidRequest(errors)
        val session = principal.sessionId.toString()
        val now = clock.millis()
        val stored = db.write { connection ->
            // One statement on both databases, so that two requests of a device cannot both insert.
            connection.update(
                """INSERT INTO push_subscriptions (session_id, endpoint, p256dh, auth, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT (session_id) DO UPDATE SET endpoint = excluded.endpoint, p256dh = excluded.p256dh, auth = excluded.auth,
                   updated_at = excluded.updated_at, failing_since = NULL""",
                session, registration.endpoint, registration.keys?.p256dh, registration.keys?.auth, now, now,
            )
            connection.queryOne("SELECT * FROM push_subscriptions WHERE session_id = ?", session) { row(it) } ?: error("a subscription without a row")
        }
        synchronized(lock) {
            // A new endpoint starts without the old one's waiting time.
            notBefore.remove(session)
            failures.remove(session)
        }
        return stored.view()
    }

    /** The subscription of [principal]'s device, or a 404 problem. */
    public suspend fun get(principal: Principal): PushSubscription =
        (db.read { find(it, principal.sessionId.toString()) } ?: throw noSubscription()).view()

    /** Forgets the endpoint of [principal]'s device; nothing to do if it has none. */
    public suspend fun remove(principal: Principal) {
        val session = principal.sessionId.toString()
        db.write { it.update("DELETE FROM push_subscriptions WHERE session_id = ?", session) }
        forget(session)
    }

    /**
     * Sends a `test` message to [principal]'s device now, so that the app can show whether push
     * works: a 404 problem without a subscription, a 502 one if the push server did not take it.
     */
    public suspend fun test(principal: Principal) {
        val session = principal.sessionId.toString()
        val subscription = db.read { find(it, session) } ?: throw noSubscription()
        if (deliver(subscription, PushMessage.TEST) != PushOutcome.DELIVERED) {
            throw ProblemException(
                Problem(title = "Delivery failed", status = 502, code = PushCodes.DELIVERY_FAILED, detail = "The device's push server did not take the message."),
            )
        }
    }

    // ---- what changed ----

    override fun changed(spaceId: String, byDevice: String?) {
        synchronized(lock) { changedSpaces.getOrPut(spaceId) { HashSet() }.add(byDevice ?: "") }
    }

    override fun membershipChanged(accountIds: Set<String>, spaceId: String) {
        synchronized(lock) { changedAccounts.addAll(accountIds) }
    }

    /** Sends what is due every [every] in [scope], until the scope ends. */
    public fun start(scope: CoroutineScope, every: Duration = Duration.ofSeconds(1)): Job = scope.launch {
        while (isActive) {
            delay(every.toMillis())
            try {
                flush()
            } catch (e: Exception) {
                log.error("Sending push messages failed; trying again", e)
            }
        }
    }

    /**
     * Sends a message to every device that is owed one and may get one now: its account can
     * read a space that changed (and the change was not the device's own), it has no events
     * stream open, and its last message is [PushConfig.minInterval] ago. Returns how many
     * messages the push servers took. [start] calls it every second; tests call it themselves.
     */
    public suspend fun flush(): Int {
        val spaces: Map<String, Set<String>>
        val accounts: Set<String>
        synchronized(lock) {
            spaces = changedSpaces.mapValues { it.value.toSet() }
            accounts = changedAccounts.toSet()
            changedSpaces.clear()
            changedAccounts.clear()
        }
        val now = clock.millis()
        if (spaces.isNotEmpty() || accounts.isNotEmpty()) {
            val owed = db.read { connection ->
                buildSet {
                    for ((space, devices) in spaces) {
                        // A change of one device is news to all others; changes of several, to all.
                        val self = devices.singleOrNull()
                        connection.queryList(
                            """SELECT p.session_id FROM push_subscriptions p
                               JOIN sessions s ON s.id = p.session_id
                               JOIN space_members m ON m.account_id = s.account_id
                               WHERE m.space_id = ? AND s.revoked_at IS NULL AND s.refresh_expires_at > ?""",
                            space, now,
                        ) { it.getString(1) }.filterTo(this) { it != self }
                    }
                    for (chunk in accounts.chunked(100)) {
                        connection.queryList(
                            """SELECT p.session_id FROM push_subscriptions p JOIN sessions s ON s.id = p.session_id
                               WHERE s.revoked_at IS NULL AND s.refresh_expires_at > ? AND s.account_id IN (${chunk.joinToString { "?" }})""",
                            now, *chunk.toTypedArray(),
                        ) { it.getString(1) }.let(::addAll)
                    }
                }
            }
            synchronized(lock) { waiting.addAll(owed) }
        }

        val due = synchronized(lock) {
            // A stream that ends soon after a change it carried may have been dead already (a
            // phone that left the network without closing it): that device gets a message after all.
            val ended = toldByStream.filterKeys { !sync.hasOpenStream(it) }
            for ((session, at) in ended) {
                toldByStream.remove(session)
                if (now - at <= STREAM_GRACE.toMillis()) waiting.add(session)
            }
            val streaming = waiting.filter { sync.hasOpenStream(it) }
            for (session in streaming) {
                waiting.remove(session)
                toldByStream[session] = now
            }
            notBefore.entries.removeIf { it.value <= now && it.key !in waiting && it.key !in failures }
            waiting.filter { (notBefore[it] ?: 0) <= now }.also { waiting.removeAll(it.toSet()) }
        }
        if (due.isEmpty()) return 0

        val limit = Semaphore(PARALLEL)
        return coroutineScope {
            due.map { session ->
                async {
                    limit.withPermit {
                        val subscription = db.read { find(it, session, activeAt = now) }
                        if (subscription == null) {
                            forget(session)
                            return@withPermit 0
                        }
                        when (deliver(subscription, PushMessage.CHANGED)) {
                            PushOutcome.DELIVERED -> 1
                            PushOutcome.GONE -> 0
                            // The device is still owed the message; `deliver` set when to try again.
                            PushOutcome.FAILED -> 0.also { synchronized(lock) { waiting.add(session) } }
                        }
                    }
                }
            }.awaitAll().sum()
        }
    }

    /** Sends one message and records what became of it. */
    private suspend fun deliver(subscription: Row, type: String): PushOutcome {
        val now = clock.instant()
        val outcome = try {
            sender.send(message(subscription, type, now))
        } catch (e: IllegalArgumentException) {
            // An endpoint or key that no longer passes (stored before a rule changed).
            PushOutcome.FAILED
        }
        val session = subscription.sessionId
        when (outcome) {
            PushOutcome.DELIVERED -> {
                if (subscription.failingSince != null) db.write { it.update("UPDATE push_subscriptions SET failing_since = NULL WHERE session_id = ?", session) }
                synchronized(lock) {
                    failures.remove(session)
                    notBefore[session] = now.toEpochMilli() + config.minInterval.toMillis()
                }
            }
            PushOutcome.GONE -> {
                // The distributor dropped the endpoint (the app was removed, or registered anew).
                db.write { it.update("DELETE FROM push_subscriptions WHERE session_id = ? AND endpoint = ?", session, subscription.endpoint) }
                forget(session)
            }
            PushOutcome.FAILED -> {
                if (subscription.failingSince == null) {
                    db.write { it.update("UPDATE push_subscriptions SET failing_since = ? WHERE session_id = ? AND failing_since IS NULL", now.toEpochMilli(), session) }
                }
                synchronized(lock) {
                    // Twice as long after every failure in a row, up to an hour.
                    val count = (failures[session] ?: 0) + 1
                    failures[session] = count
                    val wait = config.minInterval.toMillis().coerceAtLeast(1000).shl((count - 1).coerceAtMost(20)).coerceIn(1000, MAX_BACKOFF.toMillis())
                    notBefore[session] = now.toEpochMilli() + wait
                }
            }
        }
        return outcome
    }

    private suspend fun message(subscription: Row, type: String, now: Instant): OutgoingPush {
        val endpoint = URI.create(subscription.endpoint)
        val plain = json.encodeToString(PushMessage.serializer(), PushMessage(type)).toByteArray()
        val headers = LinkedHashMap<String, String>()
        // Kept a day for a device that is offline; a newer message replaces one not delivered yet.
        headers["TTL"] = "86400"
        headers["Urgency"] = "normal"
        headers["Topic"] = "kpui-sync"
        headers["Authorization"] = vapid().authorization(endpoint, now)
        val body = if (subscription.p256dh != null && subscription.auth != null) {
            val key = Base64Url.decode(subscription.p256dh)?.let(P256::publicKey) ?: throw IllegalArgumentException("not a public key")
            val auth = Base64Url.decode(subscription.auth) ?: throw IllegalArgumentException("not a secret")
            headers["Content-Encoding"] = "aes128gcm"
            headers["Content-Type"] = "application/octet-stream"
            WebPush.encrypt(plain, key, auth, random)
        } else {
            headers["Content-Type"] = "application/json"
            plain
        }
        return OutgoingPush(endpoint, body, headers)
    }

    /** The server's VAPID identity, made at the first use and kept in the database. */
    private suspend fun vapid(): Vapid {
        vapidKeys?.let { return it }
        val stored = ServerState.valueOrPut(db, VAPID_STATE) { Vapid.generate(random, config.contact).stored() }
        return Vapid.of(stored, config.contact).also { vapidKeys = it }
    }

    private fun forget(session: String) {
        synchronized(lock) {
            waiting.remove(session)
            notBefore.remove(session)
            failures.remove(session)
            toldByStream.remove(session)
        }
    }

    // ---- privacy: export and retention ----

    override suspend fun exportFiles(accountId: UUID): Map<String, String> {
        val subscriptions = db.read { connection ->
            connection.queryList(
                """SELECT p.* FROM push_subscriptions p JOIN sessions s ON s.id = p.session_id
                   WHERE s.account_id = ? ORDER BY p.session_id""",
                accountId.toString(),
            ) { row(it) }
        }
        if (subscriptions.isEmpty()) return emptyMap()
        val exported = subscriptions.map { ExportedSubscription(it.sessionId, it.endpoint, it.p256dh != null, iso(it.createdAt), iso(it.updatedAt), it.failingSince?.let(::iso)) }
        return mapOf("push-subscriptions.json" to exportJson.encodeToString(ListSerializer(ExportedSubscription.serializer()), exported))
    }

    /**
     * Deletes the endpoints of devices that are signed out or whose session expired, at once
     * (they get no messages any more), and those that have failed since before [expiredBefore].
     */
    override suspend fun purge(expiredBefore: Instant): Int = db.write { connection ->
        connection.update(
            "DELETE FROM push_subscriptions WHERE session_id IN (SELECT id FROM sessions WHERE revoked_at IS NOT NULL OR refresh_expires_at <= ?)",
            clock.millis(),
        ) + connection.update("DELETE FROM push_subscriptions WHERE failing_since < ?", expiredBefore.toEpochMilli())
    }

    // ---- helpers ----

    private class Row(
        val sessionId: String,
        val endpoint: String,
        val p256dh: String?,
        val auth: String?,
        val createdAt: Long,
        val updatedAt: Long,
        val failingSince: Long?,
    ) {
        fun view() = PushSubscription(endpoint, p256dh != null, iso(createdAt), iso(updatedAt), failingSince?.let(::iso))
    }

    private fun row(row: ResultSet) = Row(
        sessionId = row.getString("session_id"),
        endpoint = row.getString("endpoint"),
        p256dh = row.getString("p256dh"),
        auth = row.getString("auth"),
        createdAt = row.getLong("created_at"),
        updatedAt = row.getLong("updated_at"),
        failingSince = row.getLongOrNull("failing_since"),
    )

    /** The subscription of a device; with [activeAt], only while the device is signed in. */
    private fun find(connection: java.sql.Connection, session: String, activeAt: Long? = null): Row? =
        if (activeAt == null) {
            connection.queryOne("SELECT * FROM push_subscriptions WHERE session_id = ?", session) { row(it) }
        } else {
            connection.queryOne(
                """SELECT p.* FROM push_subscriptions p JOIN sessions s ON s.id = p.session_id
                   WHERE p.session_id = ? AND s.revoked_at IS NULL AND s.refresh_expires_at > ?""",
                session, activeAt,
            ) { row(it) }
        }

    private fun noSubscription() = ProblemException(
        Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "This device has no push endpoint."),
    )

    public companion object {
        /** How long after a change that only a stream carried the end of that stream still earns a message. */
        public val STREAM_GRACE: Duration = Duration.ofMinutes(20)

        private val MAX_BACKOFF: Duration = Duration.ofHours(1)
        private const val PARALLEL = 8
        private const val VAPID_STATE = "push.vapid"

        private fun iso(millis: Long): String = Instant.ofEpochMilli(millis).toString()

        @OptIn(ExperimentalSerializationApi::class)
        private val json = Json { namingStrategy = JsonNamingStrategy.SnakeCase }

        @OptIn(ExperimentalSerializationApi::class)
        private val exportJson = Json {
            namingStrategy = JsonNamingStrategy.SnakeCase
            explicitNulls = false
            prettyPrint = true
        }
    }
}
