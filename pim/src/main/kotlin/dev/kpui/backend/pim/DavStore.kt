package dev.kpui.backend.pim

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.core.Ids
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.ServerState
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import dev.kpui.backend.sync.Mutation
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.SyncEngine
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** An address book or a calendar as a DAV client sees it: one that the account can read, in any of its spaces. */
internal class Container(
    val kind: DavKind,
    val spaceId: String,
    val id: String,
    val rev: Long,
    /** The last part of its address. */
    val segment: String,
    val name: String,
    val description: String?,
    /** Whether the client may change it: its role in the space, and its token's scopes. */
    val writable: Boolean,
    val payload: JsonObject,
)

/** A contact, an event or a task in a [Container]; its [text] only where it was asked for. */
internal class Item(val kind: DavKind, val id: String, val name: String, val uid: String?, val rev: Long, val updatedAt: Instant, val payload: JsonObject?) {
    val text: String? get() = payload?.text(kind.text)
    val etag: String get() = "\"$rev\""
}

/** What changed in a [Container] since a token: items by their current state, and names that are gone. */
internal class DavChanges(val changed: List<Item>, val removed: List<String>, val token: String, val more: Boolean)

/** How writing over DAV went, for [DavStore.put] and the others. */
internal sealed interface Written {
    /** Done; [etag] is the item's new one. */
    class Done(val created: Boolean, val etag: String) : Written

    /** `If-Match` or `If-None-Match` does not hold, also when another device was faster. */
    data object PreconditionFailed : Written

    data object NotFound : Written

    /** The account (or its token) may read the container but not change it. */
    data object ReadOnly : Written

    data object TooLarge : Written

    /** The text cannot be stored. */
    class Invalid(val refusal: Refusal) : Written

    /** Another item of the container, or this one before, has another UID: [name] is where it is. */
    class UidConflict(val name: String) : Written
}

/** What a request says about the version it expects: `If-Match`, `If-None-Match: *`, or nothing. */
internal class Expected(val etags: Set<String>? = null, val absent: Boolean = false)

/**
 * Address books and calendars, with what is in them, as CardDAV (RFC 6352, roadmap B13) and
 * CalDAV (RFC 4791, B14) see them, over the entities of the sync engine: every change goes
 * through [SyncEngine.push], so a contact saved by DAVx⁵ reaches the kpui apps as any other
 * change does, and the other way round.
 *
 * End-to-end encrypted spaces have nothing here: DAV needs texts that the server can read.
 * kpui's apps still sync what is in them.
 */
public class DavStore(
    private val db: Database,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
) : AccountData {
    private val ids = Ids(clock)

    // ---- reading ----

    /** The containers of [kind] that [principal] can read, its own first; makes the first one if there never was any. */
    internal suspend fun containers(principal: Principal, kind: DavKind): List<Container> {
        val containers = db.read { containersOf(it, principal, kind) }
        if (containers.isNotEmpty() || !mayWrite(principal, kind)) return containers
        val space = db.read { personalSpace(it, principal) } ?: return containers
        // Applied once per account: where the user deleted this one, its tombstone is a conflict.
        val id = uuidV5(UUID.fromString(space), kind.containers)
        push(principal, space, kind.containers, id, JsonNull, JsonObject(mapOf("name" to JsonPrimitive(kind.first))))
        return db.read { containersOf(it, principal, kind) }
    }

    /** The container of [kind] whose address ends with [segment]. */
    internal suspend fun container(principal: Principal, kind: DavKind, segment: String): Container? = containers(principal, kind).firstOrNull { it.segment == segment }

    private fun containersOf(connection: Connection, principal: Principal, kind: DavKind): List<Container> = connection.queryList(
        """SELECT s.id AS space, s.kind, m.role, r.name, e.id, e.rev, e.payload
           FROM space_members m JOIN spaces s ON s.id = m.space_id
           JOIN dav_resources r ON r.space_id = s.id AND r.container_id = ?
           JOIN entities e ON e.space_id = r.space_id AND e.id = r.entity_id
           WHERE m.account_id = ? AND s.key_id IS NULL
           ORDER BY CASE s.kind WHEN 'personal' THEN 0 ELSE 1 END, s.id, e.id""",
        kind.containers, principal.accountId.toString(),
    ) { row ->
        val payload = Json.parseToJsonElement(row.getString("payload")).jsonObject
        val space = row.getString("space")
        val id = row.getString("id")
        Container(
            kind = kind,
            spaceId = space,
            id = id,
            rev = row.getLong("rev"),
            // A name is a client's choice, so only the account's own space may choose one: in a
            // shared space another member could take the address of one of its own.
            segment = if (row.getString("kind") == PERSONAL) row.getString("name") else "$space~$id",
            name = payload.text("name").orEmpty(),
            description = payload.text("description")?.takeIf { it.isNotEmpty() },
            writable = row.getString("role") in WRITERS && mayWrite(principal, kind),
            payload = payload,
        )
    }

    private fun personalSpace(connection: Connection, principal: Principal): String? = connection.queryOne(
        "SELECT s.id FROM spaces s JOIN space_members m ON m.space_id = s.id WHERE m.account_id = ? AND s.kind = '$PERSONAL' AND s.key_id IS NULL",
        principal.accountId.toString(),
    ) { it.getString(1) }

    /** Every item of [container] without its text, by name. */
    internal suspend fun items(container: Container): List<Item> = db.read { connection ->
        connection.queryList("SELECT $LISTED, NULL AS payload $FROM ORDER BY r.name", container.spaceId, container.key) { item(it, container.kind) }
    }

    /** The item [name] of [container] with its text. */
    internal suspend fun item(container: Container, name: String): Item? = db.read { find(it, container, name) }

    /**
     * Hands every item of [container] that is among [names] (null: all) to [each] with its text,
     * read a few at a time, since pictures make contacts large. Returns the names that are not there.
     */
    internal suspend fun forEachItem(container: Container, names: Collection<String>?, each: suspend (Item) -> Unit): List<String> {
        val missing = ArrayList<String>()
        for (page in (names?.distinct() ?: items(container).map { it.name }).chunked(PAGE)) {
            val found = db.read { connection ->
                connection.queryList("SELECT $LISTED, e.payload $FROM AND r.name IN (${page.joinToString { "?" }})", container.spaceId, container.key, *page.toTypedArray()) { item(it, container.kind) }
            }.associateBy { it.name }
            for (name in page) found[name]?.let { each(it) } ?: missing.add(name)
        }
        return missing
    }

    private fun find(connection: Connection, container: Container, name: String): Item? =
        connection.queryOne("SELECT $LISTED, e.payload $FROM AND r.name = ?", container.spaceId, container.key, name) { item(it, container.kind) }

    private fun item(row: ResultSet, kind: DavKind) = Item(
        kind = kind,
        id = row.getString("id"),
        name = row.getString("name"),
        uid = row.getString("uid"),
        rev = row.getLong("rev"),
        updatedAt = Instant.ofEpochMilli(row.getLong("updated_at")),
        payload = row.getString("payload")?.let { Json.parseToJsonElement(it).jsonObject },
    )

    // ---- what changed ----

    /** The sync token of [container] as it is now (RFC 6578); it changes when one of its items does. */
    internal suspend fun token(container: Container): String = token(epoch(), db.read { position(it, container) })

    /**
     * What changed in [container] since [token] (null: everything there is), at most [limit] items.
     * Null if the token is not one this server can go on from: it is from before a restore, or
     * older than the deletions the server still remembers. The client then starts anew.
     */
    internal suspend fun changes(container: Container, token: String?, limit: Int?): DavChanges? {
        val epoch = epoch()
        val since = if (token == null) 0L else TOKEN.matchEntire(token)?.takeIf { it.groupValues[1] == epoch }?.groupValues?.get(2)?.toLongOrNull() ?: return null
        return db.read { connection ->
            // Everything up to here goes into the answer; what is written meanwhile has a higher
            // revision and comes with the next one.
            val upTo = position(connection, container)
            val purged = connection.queryOne("SELECT purged_seq FROM spaces WHERE id = ?", container.spaceId) { it.getLong(1) } ?: 0
            if (token != null && (since < purged || since > upTo)) return@read null
            val max = limit?.let { it + 1 } ?: Int.MAX_VALUE
            val changed = connection.queryList(
                "SELECT $LISTED, NULL AS payload $FROM AND e.rev > ? AND e.rev <= ? ORDER BY e.rev LIMIT ?",
                container.spaceId, container.key, since, upTo, max,
            ) { item(it, container.kind) }
            // A client that has nothing yet has nothing to remove either.
            val removed = if (token == null) emptyList() else connection.queryList(
                "SELECT name, rev FROM dav_removed WHERE space_id = ? AND container_id = ? AND rev > ? AND rev <= ? ORDER BY rev LIMIT ?",
                container.spaceId, container.key, since, upTo, max,
            ) { it.getString(1) to it.getLong(2) }
            if (limit == null || changed.size + removed.size <= limit) {
                return@read DavChanges(changed, removed.map { it.first }, token(epoch, upTo), more = false)
            }
            // Every change has a revision of its own, so the answer can end after any of them.
            val last = (changed.map { it.rev } + removed.map { it.second }).sorted()[limit - 1]
            DavChanges(changed.filter { it.rev <= last }, removed.filter { it.second <= last }.map { it.first }, token(epoch, last), more = true)
        }
    }

    /**
     * The revision of the last change in [container]. Not the space's own, which every note moves on:
     * a phone would ask for changes each time and get none. Never below what was purged, so that
     * a new token is always one to go on from.
     */
    private fun position(connection: Connection, container: Container): Long = connection.queryOne(
        """SELECT (SELECT MAX(e.rev) $FROM), (SELECT MAX(rev) FROM dav_removed WHERE space_id = ? AND container_id = ?),
           (SELECT purged_seq FROM spaces WHERE id = ?)""",
        container.spaceId, container.key, container.spaceId, container.key, container.spaceId,
    ) { maxOf(it.getLong(1), it.getLong(2), it.getLong(3)) } ?: 0

    private suspend fun epoch(): String = ServerState.currentEpoch(db) ?: ServerState.epoch(db)

    private fun token(epoch: String, position: Long) = "urn:kpui:sync:$epoch:$position"

    // ---- writing ----

    /** Stores [text] as the item [name] of [container]. */
    internal suspend fun put(principal: Principal, container: Container, name: String, text: String, expected: Expected): Written {
        if (!container.writable) return Written.ReadOnly
        val kind = container.kind
        if (text.toByteArray().size > kind.maxBytes) return Written.TooLarge
        kind.refusal(container, text)?.let { return Written.Invalid(it) }
        val uid = kind.uid(text) ?: return Written.Invalid(Refusal(kind.invalid, "must have a UID"))
        val (current, holder, free) = db.read { connection ->
            val current = find(connection, container, name)
            val holder = connection.queryOne("SELECT name FROM dav_resources WHERE space_id = ? AND container_id = ? AND uid = ? AND name <> ?", container.spaceId, container.key, uid, name) { it.getString(1) }
            Triple(current, holder, if (current == null) newId(connection, container, name) else null)
        }
        if (!holds(expected, current)) return Written.PreconditionFailed
        if (holder != null) return Written.UidConflict(holder)
        if (current?.uid != null && current.uid != uid) return Written.UidConflict(name)
        val payload = JsonObject(
            current?.payload.orEmpty() + mapOf(
                kind.parent to JsonPrimitive(container.key),
                "resource_name" to JsonPrimitive(name),
                kind.text to JsonPrimitive(text),
                "field_clock" to clockOf(principal, current?.payload, kind.text),
            ),
        )
        // Without a condition the last writer wins, as HTTP has it; with one, the engine checks
        // the revision again in its transaction, so that nothing slips in between.
        val base = when {
            expected.etags == null && !expected.absent -> JsonPrimitive("*")
            current != null -> JsonPrimitive(current.rev)
            else -> free?.second?.let(::JsonPrimitive) ?: JsonNull
        }
        val id = current?.id ?: free!!.first
        val result = push(principal, container.spaceId, kind.items, id, base, payload)
        return written(kind, result, created = current == null)
    }

    /**
     * An id for the new item [name], with the revision of its tombstone if it was deleted
     * before. Made from its address, so that two requests that create it at once meet in one
     * entity and one of them is told, also if the other was done since this one looked for the
     * item; only where one that has moved to another container took that id along, it is a new one.
     */
    private fun newId(connection: Connection, container: Container, name: String): Pair<String, Long?> {
        val id = uuidV5(UUID.fromString(container.id), name)
        return connection.queryOne(
            """SELECT e.rev, e.deleted, e.collection, r.container_id, r.name FROM entities e
               LEFT JOIN dav_resources r ON r.space_id = e.space_id AND r.entity_id = e.id
               WHERE e.space_id = ? AND e.id = ?""",
            container.spaceId, id,
        ) { row ->
            when {
                row.getString("container_id") == container.key && row.getString("name") == name -> id to null
                row.getBoolean("deleted") && row.getString("collection") == container.kind.items -> id to row.getLong("rev")
                else -> ids.next().toString() to null
            }
        } ?: (id to null)
    }

    /** Deletes the item [name] of [container]. */
    internal suspend fun delete(principal: Principal, container: Container, name: String, expected: Expected): Written {
        val current = item(container, name) ?: return Written.NotFound
        if (!container.writable) return Written.ReadOnly
        if (!holds(expected, current)) return Written.PreconditionFailed
        val base = if (expected.etags == null) JsonPrimitive("*") else JsonPrimitive(current.rev)
        return written(container.kind, push(principal, container.spaceId, container.kind.items, current.id, base, null), created = false)
    }

    /** Makes a container of [kind] with [fields] at [segment] in the personal space; null if there is one already. */
    internal suspend fun create(principal: Principal, kind: DavKind, segment: String, fields: Map<String, JsonElement>): Written? {
        if (!mayWrite(principal, kind)) return Written.ReadOnly
        val space = db.read { personalSpace(it, principal) } ?: return Written.ReadOnly
        if (container(principal, kind, segment) != null) return null
        val payload = JsonObject(fields.filterValues { it != JsonNull } + ("resource_name" to JsonPrimitive(segment)))
        return written(kind, push(principal, space, kind.containers, ids.next().toString(), JsonNull, payload), created = true)
    }

    /** Changes the [fields] of [container]; [JsonNull] removes one. */
    internal suspend fun update(principal: Principal, container: Container, fields: Map<String, JsonElement>): Written {
        if (!container.writable) return Written.ReadOnly
        val payload = container.payload + fields + ("field_clock" to clockOf(principal, container.payload, *fields.keys.toTypedArray()))
        val result = push(principal, container.spaceId, container.kind.containers, container.id, JsonPrimitive(container.rev), JsonObject(payload.filterValues { it != JsonNull }))
        return written(container.kind, result, created = false)
    }

    /** Deletes [container] with everything in it. */
    internal suspend fun delete(principal: Principal, container: Container): Written {
        if (!container.writable) return Written.ReadOnly
        for (page in items(container).chunked(SyncEngine.MAX_MUTATIONS)) {
            sync.push(principal, page.map { mutation(container.spaceId, container.kind.items, it.id, JsonPrimitive("*"), null) })
        }
        return written(container.kind, push(principal, container.spaceId, container.kind.containers, container.id, JsonPrimitive("*"), null), created = false)
    }

    private suspend fun push(principal: Principal, spaceId: String, collection: String, id: String, base: JsonElement, payload: JsonObject?): MutationResult =
        sync.push(principal, listOf(mutation(spaceId, collection, id, base, payload))).results.single()

    private fun mutation(spaceId: String, collection: String, id: String, base: JsonElement, payload: JsonObject?) =
        Mutation(ids.next().toString(), spaceId, collection, id, if (payload == null) "delete" else "put", base, payload = payload)

    private fun written(kind: DavKind, result: MutationResult, created: Boolean): Written = when (result.status) {
        MutationResult.APPLIED -> Written.Done(created, "\"${result.rev}\"")
        MutationResult.CONFLICT -> Written.PreconditionFailed
        else -> when (result.problem?.status) {
            403 -> Written.ReadOnly
            413 -> Written.TooLarge
            else -> Written.Invalid(Refusal(kind.invalid, result.problem?.errors?.firstOrNull()?.message ?: result.problem?.detail.orEmpty()))
        }
    }

    private fun holds(expected: Expected, current: Item?): Boolean =
        if (expected.absent) current == null else expected.etags == null || (current != null && ("*" in expected.etags || current.etag in expected.etags))

    /**
     * The payload's `field_clock` with [fields] changed now (the contract's `FieldClock`), so
     * that an app that merges an offline edit sees that the change over DAV is the newer one.
     */
    private fun clockOf(principal: Principal, payload: JsonObject?, vararg fields: String): JsonObject {
        val before = (payload?.get("field_clock") as? JsonObject).orEmpty()
        val seen = before.values.mapNotNull { CLOCK.find((it as? JsonPrimitive)?.content.orEmpty()) }
            .maxOfOrNull { it.groupValues[1].toLong() * COUNTERS + it.groupValues[2].toLong() } ?: 0
        val next = maxOf(clock.millis() * COUNTERS, seen + 1)
        val value = JsonPrimitive("%013d-%04d-%s".format(next / COUNTERS, next % COUNTERS, principal.sessionId))
        return JsonObject(before + fields.associateWith { value })
    }

    // ---- export and retention ----

    /** `dav-removed.json`: the addresses of deleted contacts and calendar items; everything else is in the spaces' entities. */
    override suspend fun exportFiles(accountId: UUID): Map<String, String> {
        val removed = db.read { connection ->
            connection.queryList(
                """SELECT d.space_id, d.container_id, d.name FROM dav_removed d JOIN space_members m ON m.space_id = d.space_id
                   WHERE m.account_id = ? ORDER BY d.space_id, d.container_id, d.name""",
                accountId.toString(),
            ) { RemovedName(it.getString(1), it.getString(2), it.getString(3)) }
        }
        val addresses = db.read { connection ->
            connection.queryList(
                """SELECT d.space_id, d.entity_id, d.container_id, d.name, d.uid FROM dav_resources d JOIN space_members m ON m.space_id = d.space_id
                   WHERE m.account_id = ? ORDER BY d.space_id, d.container_id, d.name""",
                accountId.toString(),
            ) { ItemAddress(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5)) }
        }
        return buildMap {
            if (addresses.isNotEmpty()) put("dav-addresses.json", json.encodeToString(ListSerializer(ItemAddress.serializer()), addresses))
            if (removed.isNotEmpty()) put("dav-removed.json", json.encodeToString(ListSerializer(RemovedName.serializer()), removed))
        }
    }

    /** Forgets the names whose tombstones are purged; the retention job purges those first. */
    override suspend fun purge(expiredBefore: Instant): Int = db.write { connection ->
        connection.update("DELETE FROM dav_removed WHERE rev <= (SELECT s.purged_seq FROM spaces s WHERE s.id = dav_removed.space_id)")
    }

    @Serializable
    private data class ItemAddress(val spaceId: String, val entityId: String, val containerId: String, val resourceName: String, val uid: String?)

    @Serializable
    private data class RemovedName(val spaceId: String, val containerId: String, val resourceName: String)

    /** The container as `dav_resources` names it. */
    private val Container.key get() = id.lowercase()

    private fun mayWrite(principal: Principal, kind: DavKind) = principal.scopes?.contains(kind.write) ?: true

    private companion object {
        const val PERSONAL = "personal"
        val WRITERS = setOf("owner", "editor")

        /** How many items with their texts are in memory at once. */
        const val PAGE = 50

        const val COUNTERS = 10_000L
        val CLOCK = Regex("^([0-9]{13})-([0-9]{4})-")
        val TOKEN = Regex("^urn:kpui:sync:([0-9a-f-]{36}):([0-9]{1,18})$")

        const val LISTED = "e.id, e.rev, e.updated_at, r.name, r.uid"
        const val FROM = "FROM dav_resources r JOIN entities e ON e.space_id = r.space_id AND e.id = r.entity_id WHERE r.space_id = ? AND r.container_id = ?"

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val json = Json {
            namingStrategy = kotlinx.serialization.json.JsonNamingStrategy.SnakeCase
            prettyPrint = true
        }
    }
}
