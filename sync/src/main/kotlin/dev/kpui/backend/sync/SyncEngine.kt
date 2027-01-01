package dev.kpui.backend.sync

import dev.kpui.backend.auth.Principal
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.Validation
import dev.kpui.backend.core.invalidRequest
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.Dialect
import dev.kpui.backend.db.ServerState
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The sync engine (docs/architecture.md, "Sync"): spaces, the entities of every collection in
 * them, push with optimistic concurrency and idempotent retries, pull by sync token, tombstones
 * and their purge, and the change events that tell open apps to pull.
 *
 * The server never merges or reads payloads beyond the collection's schema check: conflicts go
 * back to the client with the server's version, and encrypted payloads pass through untouched.
 */
public class SyncEngine(
    private val db: Database,
    private val collections: Collections,
    private val clock: Clock = Clock.systemUTC(),
    /** The blob module's side of `blob_refs`; without one, no mutation may refer to a blob. */
    private val blobLinks: BlobLinks = BlobLinks.None,
) {
    private val changes = MutableSharedFlow<ChangeEvent>(extraBufferCapacity = 1024)

    /** Every committed change, as a space and its new sequence; the events stream reads it. */
    public val changeEvents: SharedFlow<ChangeEvent> = changes.asSharedFlow()

    // As a tree a payload takes up to forty times its size: two of the largest ones at a time, for
    // however many devices push at once.
    private val largePayloads = Semaphore(2)

    private val memberships = MutableSharedFlow<MembershipEvent>(extraBufferCapacity = 256)

    /** Every change of who is in a space; the events streams of those accounts read it. */
    public val membershipEvents: SharedFlow<MembershipEvent> = memberships.asSharedFlow()

    /** Tells the events streams of [accountIds] that their membership of [spaceId] changed. */
    internal fun membershipChanged(accountIds: Collection<String>, spaceId: String) {
        val accounts = accountIds.toSet()
        memberships.tryEmit(MembershipEvent(accounts, spaceId))
        listeners.forEach { it.membershipChanged(accounts, spaceId) }
    }

    private val listeners = CopyOnWriteArrayList<SyncListener>()

    /**
     * Has [listener] told of every committed change, beside the events streams: push (B10) uses
     * it to reach devices that have no stream open.
     */
    public fun addListener(listener: SyncListener) {
        listeners += listener
    }

    private val streams = ConcurrentHashMap<String, Int>()

    /** Whether the device session [sessionId] has an events stream open, as far as the server can tell. */
    public fun hasOpenStream(sessionId: String): Boolean = streams.containsKey(sessionId)

    /** The device sessions (and API tokens) with an events stream open. */
    public fun openStreams(): Set<String> = streams.keys.toSet()

    /** Counts the events stream of [sessionId] for [hasOpenStream] while [block] serves it. */
    internal suspend fun <T> streaming(sessionId: String, block: suspend () -> T): T {
        streams.merge(sessionId, 1, Int::plus)
        try {
            return block()
        } finally {
            streams.computeIfPresent(sessionId) { _, open -> if (open > 1) open - 1 else null }
        }
    }

    // ---- spaces ----

    /** A page of the spaces [principal]'s account can read, by id, after [cursor]. */
    public suspend fun spaces(principal: Principal, cursor: String?, limit: Int): SpacePage {
        val after = cursor?.let(::decodeCursor) ?: ""
        val rows = db.read { connection ->
            connection.queryList(
                """SELECT s.id, s.kind, s.name, m.role FROM spaces s JOIN space_members m ON m.space_id = s.id
                   WHERE m.account_id = ? AND s.id > ? ORDER BY s.id LIMIT ?""",
                principal.accountId.toString(), after, limit + 1,
            ) { SpaceView(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
        }
        val page = rows.take(limit)
        return SpacePage(page, if (rows.size > limit) encodeCursor(page.last().id) else null)
    }

    /** The ids of the spaces [accountId] can read. */
    public suspend fun readableSpaces(accountId: UUID): Set<String> = db.read { readable(it, accountId).keys }

    // ---- pull ----

    /**
     * The changes since [token] in the spaces the account can read, at most [limit], restricted
     * to [only] (null: every collection the server knows). See `pullChanges` in the contract.
     */
    public suspend fun pull(principal: Principal, token: String?, only: List<String>?, limit: Int): ChangeBatch {
        val wanted = only?.distinct()?.sorted()
        wanted?.firstOrNull { collections[it] == null }?.let { unknown ->
            throw ProblemException(
                Problem(
                    title = "Unknown collection",
                    status = 400,
                    code = SyncCodes.UNKNOWN_COLLECTION,
                    detail = "The server does not know the collection $unknown.",
                    errors = listOf(FieldError("collections", "the server does not know $unknown")),
                ),
            )
        }
        val epoch = ServerState.currentEpoch(db) ?: ServerState.epoch(db)
        val previous = token?.let(SyncToken::decode)

        return db.read { connection ->
            val spaces = readable(connection, principal.accountId)
            // A token the server cannot serve starts a full snapshot: a restore (another epoch),
            // other collections than before, a garbled token, or purged tombstones it would miss.
            val reset = token != null && (
                previous == null || previous.epoch != epoch || previous.collections != wanted ||
                    previous.positions.any { (space, seq) ->
                        val state = spaces[space] ?: return@any false
                        seq < state.purgedSeq && state.purgedSeq > (previous.purged[space] ?: 0)
                    }
                )
            val start = if (previous == null || reset) emptyMap() else previous.positions
            val positions = LinkedHashMap<String, Long>()
            val out = ArrayList<Entity>()
            var hasMore = false
            for ((spaceId, space) in spaces.toSortedMap()) {
                val since = start[spaceId] ?: 0
                if (hasMore) {
                    positions[spaceId] = since
                    continue
                }
                val remaining = limit - out.size
                val batch = changesOf(connection, spaceId, since, space.seq, wanted, remaining + 1)
                if (batch.size > remaining) {
                    val taken = batch.subList(0, remaining)
                    out += taken
                    positions[spaceId] = taken.lastOrNull()?.rev ?: since
                    hasMore = true
                } else {
                    out += batch
                    // Everything up to the sequence read above is now with the client; a change
                    // committed after that read has a higher rev and comes with the next pull.
                    positions[spaceId] = space.seq
                }
            }
            val purged = spaces.mapValues { it.value.purgedSeq }.filterValues { it > 0 }
            ChangeBatch(out, SyncToken(epoch = epoch, collections = wanted, positions = positions, purged = purged).encode(), hasMore, reset, restored = previous != null && previous.epoch != epoch)
        }
    }

    private fun changesOf(connection: Connection, spaceId: String, since: Long, upTo: Long, wanted: List<String>?, max: Int): List<Entity> {
        if (since >= upTo || max <= 0) return emptyList()
        val params = mutableListOf<Any?>(spaceId, since, upTo)
        val sql = StringBuilder("SELECT * FROM entities WHERE space_id = ? AND rev > ? AND rev <= ?")
        if (wanted != null) {
            sql.append(" AND collection IN (").append(wanted.joinToString { "?" }).append(')')
            params.addAll(wanted)
        }
        // A first sync (or a snapshot) needs no tombstones: the client has nothing to delete.
        if (since == 0L) sql.append(" AND deleted = ?").also { params.add(false) }
        sql.append(" ORDER BY rev LIMIT ?")
        params.add(max)
        return connection.queryList(sql.toString(), *params.toTypedArray()) { entityRow(it) }
    }

    // ---- push ----

    /**
     * Applies [mutations] of [principal]'s device in order, each in a transaction of its own.
     * Malformed mutations fail the whole request (400) before anything is applied; mutations that
     * cannot be applied (no access, an invalid payload) are `rejected` one by one.
     */
    public suspend fun push(principal: Principal, mutations: List<Mutation>): PushResponse = push(principal, PushBody.of(mutations))

    /** The same for the mutations of a request's body, whose payloads are read one after the other. */
    internal suspend fun push(principal: Principal, body: PushBody): PushResponse {
        checkShape(body)
        return PushResponse(body.mutations.map { pushOne(principal, it) })
    }

    /**
     * Reads the payload of [incoming] and applies it. A payload that is not looked at, because it
     * is too large or its collection unknown or the entity deleted, is never read.
     */
    private suspend fun pushOne(principal: Principal, incoming: IncomingMutation): MutationResult {
        val bare = incoming.mutation
        val refusal = sizeProblem(bare, incoming.payload?.size ?: 0)
        val payload = incoming.payload
        if (refusal != null || payload == null || bare.op == OP_DELETE) return pushOne(principal, bare, null, refusal)
        // Checked outside the transaction: schema checks of large payloads must not hold the
        // (SQLite) writer.
        suspend fun read(): MutationResult {
            val mutation = bare.copy(payload = payload.read())
            return pushOne(principal, mutation, mutation.payload.toString(), payloadProblem(mutation))
        }
        return if (payload.size < LARGE_PAYLOAD) read() else largePayloads.withPermit { read() }
    }

    /** Applies [mutation], whose payload is [payloadText] as it is stored, unless there is a [rejection] of it. */
    private suspend fun pushOne(principal: Principal, mutation: Mutation, payloadText: String?, rejection: MutationResult?): MutationResult {
        val session = principal.sessionId.toString()
        var event: ChangeEvent? = null
        val result = db.write { connection ->
            lock(connection, mutation.spaceId)
            remembered(connection, session, mutation.mutationId)?.let { return@write it }
            val access = connection.queryOne(
                "SELECT role FROM space_members WHERE space_id = ? AND account_id = ?",
                mutation.spaceId, principal.accountId.toString(),
            ) { it.getString(1) }
            val outcome = when {
                access == null || access !in WRITERS -> rejected(mutation, SyncCodes.NO_ACCESS, 403, "The account cannot write to this space.")
                rejection != null -> rejection
                else -> encryptionProblem(connection, mutation) ?: run {
                    val (applied, seq) = apply(connection, principal, mutation, payloadText)
                    if (seq != null) event = ChangeEvent(mutation.spaceId, seq)
                    applied
                }
            }
            // Conflicts are not remembered: a retry should see the server's version as it is then.
            // Nor are missing blobs: the same mutation applies once the upload is done.
            if (outcome.status != MutationResult.CONFLICT && outcome.problem?.code != SyncCodes.BLOB_MISSING && outcome.problem?.code != SyncCodes.UNKNOWN_KEY) {
                connection.update(
                    "INSERT INTO mutation_results (session_id, mutation_id, result, created_at) VALUES (?, ?, ?, ?)",
                    session, mutation.mutationId, storage.encodeToString(MutationResult.serializer(), outcome), clock.millis(),
                )
            }
            outcome
        }
        event?.let { committed ->
            changes.tryEmit(committed)
            listeners.forEach { it.changed(committed.spaceId, session) }
        }
        return result
    }

    /**
     * Makes the pushes to [spaceId], and the changes of who its members are, wait for each other
     * until their transactions end, before they look at what is there. Otherwise two devices that
     * change the same version of an entity at once would both find it unchanged, and the second
     * would overwrite the first instead of getting a conflict; and two changes of the members
     * would both go by what was true before the other. SQLite has one writer at a time anyway.
     */
    internal fun lock(connection: Connection, spaceId: String) {
        if (db.dialect == Dialect.POSTGRESQL) connection.queryOne("SELECT id FROM spaces WHERE id = ? FOR UPDATE", spaceId) { }
    }

    /** Applies a mutation that passed every check but the revision; returns the result and the new seq. */
    private fun apply(connection: Connection, principal: Principal, mutation: Mutation, payloadText: String?): Pair<MutationResult, Long?> {
        val current = connection.queryOne("SELECT * FROM entities WHERE space_id = ? AND id = ?", mutation.spaceId, mutation.id) { entityRow(it) }
        if (current != null && current.collection != mutation.collection) {
            return rejected(mutation, SyncCodes.PAYLOAD_INVALID, 422, "The id belongs to an entity of the collection ${current.collection}.") to null
        }
        val delete = mutation.op == OP_DELETE
        // Deleting what is deleted already changes nothing, whatever the base.
        if (delete && current != null && current.deleted) return applied(mutation, current.rev) to null

        val base = mutation.baseRev
        val force = base is JsonPrimitive && base.isString
        val baseRev = (base as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        val conflict = when {
            force -> false
            baseRev == null -> current != null
            // The base is gone (a purged tombstone, an erased space): nothing on the server to
            // lose, so the change applies.
            else -> current != null && current.rev != baseRev
        }
        if (conflict) return MutationResult(mutation.mutationId, MutationResult.CONFLICT, current = current) to null

        val refs = if (delete) emptyList() else mutation.blobRefs.orEmpty()
        if (refs.isNotEmpty()) {
            val missing = blobLinks.missing(connection, mutation.spaceId, refs)
            if (missing.isNotEmpty()) {
                val problem = Problem(
                    title = "Blob missing",
                    status = 422,
                    code = SyncCodes.BLOB_MISSING,
                    detail = "Upload the blobs first; the same mutation applies afterwards.",
                    errors = refs.mapIndexedNotNull { i, hash -> if (hash in missing) FieldError("blob_refs[$i]", "is not stored in the space") else null },
                )
                return MutationResult(mutation.mutationId, MutationResult.REJECTED, problem = problem) to null
            }
        }

        connection.update("UPDATE spaces SET seq = seq + 1 WHERE id = ?", mutation.spaceId)
        val seq = connection.queryOne("SELECT seq FROM spaces WHERE id = ?", mutation.spaceId) { it.getLong(1) } ?: error("a space without a row")
        val format = if (delete) null else mutation.payloadFormat ?: PayloadFormats.JSON
        val keyId = if (delete) null else mutation.keyId
        val payload = if (delete) null else payloadText
        val now = clock.millis()
        val device = principal.sessionId.toString()
        val refsText = refs.takeIf { it.isNotEmpty() }?.joinToString(" ")
        if (current == null) {
            connection.update(
                """INSERT INTO entities (space_id, id, collection, rev, deleted, payload_format, key_id, payload, updated_at, updated_by_device, blob_refs)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                mutation.spaceId, mutation.id, mutation.collection, seq, delete, format, keyId, payload, now, device, refsText,
            )
        } else {
            connection.update(
                """UPDATE entities SET rev = ?, deleted = ?, payload_format = ?, key_id = ?, payload = ?, updated_at = ?, updated_by_device = ?, blob_refs = ?
                   WHERE space_id = ? AND id = ?""",
                seq, delete, format, keyId, payload, now, device, refsText, mutation.spaceId, mutation.id,
            )
        }
        relink(connection, mutation.spaceId, mutation.id, current?.blobRefs.orEmpty(), refs, now)
        collections[mutation.collection]?.index?.written(connection, mutation.spaceId, mutation.id, seq, if (delete) null else mutation.payload as? JsonObject)
        return applied(mutation, seq) to seq
    }

    /** Moves the references of an entity from [before] to [after], and tells the blob module. */
    private fun relink(connection: Connection, spaceId: String, entityId: String, before: List<String>, after: List<String>, now: Long) {
        val added = after.toSet() - before.toSet()
        val removed = before.toSet() - after.toSet()
        for (hash in removed) connection.update("DELETE FROM entity_blobs WHERE space_id = ? AND entity_id = ? AND hash = ?", spaceId, entityId, hash)
        for (hash in added) connection.update("INSERT INTO entity_blobs (space_id, entity_id, hash) VALUES (?, ?, ?)", spaceId, entityId, hash)
        if (added.isNotEmpty()) blobLinks.linked(connection, spaceId, added)
        if (removed.isNotEmpty()) blobLinks.unlinked(connection, spaceId, removed, now)
    }

    /**
     * Why [mutation] may not be stored in an end-to-end encrypted space (B12, `Keys`), or null if
     * it may: a plaintext payload, or a key the space does not have. Deleting needs no key.
     */
    private fun encryptionProblem(connection: Connection, mutation: Mutation): MutationResult? {
        if (mutation.op == OP_DELETE) return null
        val current = connection.queryOne("SELECT key_id FROM spaces WHERE id = ?", mutation.spaceId) { it.getString(1) } ?: return null
        if ((mutation.payloadFormat ?: PayloadFormats.JSON) != PayloadFormats.E2EE_V1) {
            return rejected(mutation, SyncCodes.ENCRYPTION_REQUIRED, 422, "The space is encrypted; encrypt the payload under its key $current.")
        }
        val known = connection.queryOne("SELECT 1 FROM space_keys WHERE space_id = ? AND key_id = ?", mutation.spaceId, mutation.keyId) { true } ?: false
        return if (known) null else rejected(mutation, SyncCodes.UNKNOWN_KEY, 422, "The space has no key ${mutation.keyId}; its current key is $current.")
    }

    /** Why a payload of [size] bytes cannot be stored for [mutation], whatever is in it, or null. */
    private fun sizeProblem(mutation: Mutation, size: Int): MutationResult? {
        val collection = collections[mutation.collection]
            ?: return rejected(mutation, SyncCodes.UNKNOWN_COLLECTION, 422, "The server does not know the collection ${mutation.collection}.")
        if (mutation.op == OP_DELETE || size <= collection.maxPayloadBytes) return null
        return rejected(mutation, SyncCodes.PAYLOAD_TOO_LARGE, 413, "The payload has $size bytes; ${collection.name} takes at most ${collection.maxPayloadBytes}.")
    }

    /** Why the payload of [mutation], which passed [sizeProblem], cannot be stored, or null if it can. */
    private fun payloadProblem(mutation: Mutation): MutationResult? {
        val collection = collections[mutation.collection] ?: error("a collection that is gone")
        val payload = mutation.payload
        return when (mutation.payloadFormat ?: PayloadFormats.JSON) {
            PayloadFormats.JSON -> {
                if (payload !is JsonObject) return invalidPayload(mutation, listOf(FieldError("payload", "must be an object for payload_format json")))
                val errors = collection.validate(payload)
                if (errors.isEmpty()) null else invalidPayload(mutation, errors)
            }
            PayloadFormats.E2EE_V1 -> when {
                payload !is JsonPrimitive || !payload.isString || !BASE64URL.matches(payload.content) ->
                    invalidPayload(mutation, listOf(FieldError("payload", "must be a base64url string for payload_format e2ee-v1")))
                mutation.keyId.isNullOrEmpty() -> invalidPayload(mutation, listOf(FieldError("key_id", "is required for payload_format e2ee-v1")))
                else -> null
            }
            else -> invalidPayload(mutation, listOf(FieldError("payload_format", "must be json or e2ee-v1")))
        }
    }

    /** The checks that need no database; a failure is the client's bug and fails the request. */
    private fun checkShape(body: PushBody) {
        val errors = mutableListOf<FieldError>()
        if (body.count == 0 || body.count > MAX_MUTATIONS) errors += FieldError("mutations", "must have 1 to $MAX_MUTATIONS items")
        body.mutations.forEachIndexed { index, incoming ->
            val m = incoming.mutation
            val at = "mutations[$index]"
            if (!isUuid(m.mutationId)) errors += FieldError("$at.mutation_id", "must be a UUID")
            if (!isUuid(m.spaceId)) errors += FieldError("$at.space_id", "must be a UUID")
            if (!isUuid(m.id)) errors += FieldError("$at.id", "must be a UUID")
            if (!COLLECTION.matches(m.collection)) errors += FieldError("$at.collection", "is not a collection name")
            if (m.op != OP_PUT && m.op != OP_DELETE) errors += FieldError("$at.op", "must be put or delete")
            if (m.op == OP_PUT && incoming.payload == null) errors += FieldError("$at.payload", "is required for put")
            if ((m.keyId?.length ?: 0) > 128) errors += FieldError("$at.key_id", "must have at most 128 characters")
            if (m.keyId?.contains(Validation.NUL) == true) errors += FieldError("$at.key_id", "must not have a NUL character")
            m.blobRefs?.let { refs ->
                if (refs.size > MAX_BLOB_REFS) errors += FieldError("$at.blob_refs", "must have at most $MAX_BLOB_REFS items")
                if (refs.toSet().size != refs.size) errors += FieldError("$at.blob_refs", "must not repeat a blob")
                refs.forEachIndexed { i, hash -> if (!SHA256.matches(hash)) errors += FieldError("$at.blob_refs[$i]", "must be a SHA-256 in lowercase hex") }
            }
            val base = m.baseRev
            val baseOk = base == null || base is JsonNull ||
                (base is JsonPrimitive && base.isString && base.content == "*") ||
                (base is JsonPrimitive && !base.isString && (base.longOrNull ?: 0) >= 1)
            if (!baseOk) errors += FieldError("$at.base_rev", "must be a revision, null or \"*\"")
        }
        if (body.mutations.distinctBy { it.mutation.mutationId }.size != body.mutations.size) errors += FieldError("mutations", "mutation_id must be unique within a push")
        if (errors.isNotEmpty()) throw invalidRequest(errors)
    }

    private fun remembered(connection: Connection, session: String, mutationId: String): MutationResult? =
        connection.queryOne("SELECT result FROM mutation_results WHERE session_id = ? AND mutation_id = ?", session, mutationId) {
            storage.decodeFromString(MutationResult.serializer(), it.getString(1))
        }

    // ---- export and erasure ----

    /** Every space [accountId] belongs to, with its role, for the export. */
    public suspend fun spacesOf(accountId: UUID): List<ExportedSpace> = db.read { connection ->
        connection.queryList(
            "SELECT s.id, s.kind, s.name, m.role, s.created_at, m.joined_at FROM spaces s JOIN space_members m ON m.space_id = s.id WHERE m.account_id = ? ORDER BY s.id",
            accountId.toString(),
        ) {
            ExportedSpace(
                it.getString(1), it.getString(2), it.getString(3), it.getString(4),
                createdAt = Instant.ofEpochMilli(it.getLong(5)).toString(), joinedAt = Instant.ofEpochMilli(it.getLong(6)).toString(),
            )
        }
    }

    /**
     * Hands every entity of [spaceId] to [each], tombstones included, in revision order and in
     * pages, so that an export of a large space never holds it in memory at once.
     */
    public suspend fun forEachEntity(spaceId: String, each: (Entity) -> Unit) {
        var after = 0L
        while (true) {
            val page = db.read { connection ->
                connection.queryList("SELECT * FROM entities WHERE space_id = ? AND rev > ? ORDER BY rev LIMIT ?", spaceId, after, EXPORT_PAGE) { entityRow(it) }
            }
            page.forEach(each)
            if (page.size < EXPORT_PAGE) return
            after = page.last().rev
        }
    }

    /** The mutation results remembered for the devices of [accountId], for the export. */
    public suspend fun mutationResultsOf(accountId: UUID): List<RememberedResult> = db.read { connection ->
        connection.queryList(
            """SELECT r.session_id, r.created_at, r.result FROM mutation_results r JOIN sessions s ON s.id = r.session_id
               WHERE s.account_id = ? ORDER BY r.created_at""",
            accountId.toString(),
        ) { RememberedResult(it.getString(1), Instant.ofEpochMilli(it.getLong(2)).toString(), storage.decodeFromString(MutationResult.serializer(), it.getString(3))) }
    }

    /**
     * Inside the caller's transaction, deletes the spaces whose only member is [accountId], with
     * all their entities and without tombstones (GDPR Art. 17); returns their ids. Spaces shared
     * with others (B7) stay, and only the membership goes with the account; one it owned gets
     * a new owner.
     */
    public fun eraseSpacesOf(connection: Connection, accountId: UUID): List<String> {
        // Two members erased at once would each leave the space to the other, and nobody would
        // have it. In the order of the ids, so that the two never wait for each other in a circle.
        connection.queryList("SELECT space_id FROM space_members WHERE account_id = ? ORDER BY space_id", accountId.toString()) { it.getString(1) }
            .forEach { lock(connection, it) }
        // A shared space the account owns goes to the member who has been in it longest,
        // editors before viewers, so that it keeps an owner.
        val owned = connection.queryList(
            "SELECT space_id FROM space_members WHERE account_id = ? AND role = 'owner'",
            accountId.toString(),
        ) { it.getString(1) }
        for (space in owned) {
            val heir = connection.queryOne(
                """SELECT account_id FROM space_members WHERE space_id = ? AND account_id <> ?
                   ORDER BY CASE role WHEN 'editor' THEN 0 ELSE 1 END, joined_at, account_id""",
                space, accountId.toString(),
            ) { it.getString(1) } ?: continue
            connection.update("UPDATE space_members SET role = 'owner' WHERE space_id = ? AND account_id = ?", space, heir)
        }
        val alone = connection.queryList(
            """SELECT m.space_id FROM space_members m WHERE m.account_id = ?
               AND NOT EXISTS (SELECT 1 FROM space_members o WHERE o.space_id = m.space_id AND o.account_id <> ?)""",
            accountId.toString(), accountId.toString(),
        ) { it.getString(1) }
        alone.forEach { deleteSpace(connection, it) }
        return alone
    }

    /**
     * Inside the caller's transaction, deletes [spaceId]. Entities, references, blobs' rows,
     * memberships and invitations go with it (ON DELETE CASCADE); its blobs' bytes afterwards.
     */
    internal fun deleteSpace(connection: Connection, spaceId: String) {
        blobLinks.spaceDeleted(connection, spaceId)
        connection.update("DELETE FROM spaces WHERE id = ?", spaceId)
    }

    // ---- retention ----

    /**
     * Purges tombstones last changed before [olderThan] (180 days by the retention rules) and
     * raises each space's `purged_seq`, so that tokens older than the purge get a reset. Returns
     * how many were purged. B5's retention job calls it daily.
     */
    public suspend fun purgeTombstones(olderThan: Instant): Int = db.write { connection ->
        val cutoff = olderThan.toEpochMilli()
        val bySpace = connection.queryList(
            "SELECT space_id, MAX(rev) FROM entities WHERE deleted = ? AND updated_at < ? GROUP BY space_id",
            true, cutoff,
        ) { it.getString(1) to it.getLong(2) }
        for ((space, maxRev) in bySpace) {
            connection.update("UPDATE spaces SET purged_seq = ? WHERE id = ? AND purged_seq < ?", maxRev, space, maxRev)
        }
        connection.update("DELETE FROM entities WHERE deleted = ? AND updated_at < ?", true, cutoff)
    }

    /** Forgets mutation results older than [olderThan] (30 days by the retention rules). */
    public suspend fun forgetMutationResults(olderThan: Instant): Int = db.write {
        it.update("DELETE FROM mutation_results WHERE created_at < ?", olderThan.toEpochMilli())
    }

    // ---- helpers ----

    private class SpaceState(val seq: Long, val purgedSeq: Long)

    private fun readable(connection: Connection, accountId: UUID): Map<String, SpaceState> =
        connection.queryList(
            "SELECT s.id, s.seq, s.purged_seq FROM spaces s JOIN space_members m ON m.space_id = s.id WHERE m.account_id = ?",
            accountId.toString(),
        ) { it.getString(1) to SpaceState(it.getLong(2), it.getLong(3)) }.toMap()

    private fun entityRow(row: ResultSet): Entity {
        val format = row.getString("payload_format")
        val text = row.getString("payload")
        return Entity(
            spaceId = row.getString("space_id"),
            collection = row.getString("collection"),
            id = row.getString("id"),
            rev = row.getLong("rev"),
            deleted = row.getBoolean("deleted"),
            payloadFormat = format,
            keyId = row.getString("key_id"),
            payload = text?.let { Json.parseToJsonElement(it) },
            updatedAt = Instant.ofEpochMilli(row.getLong("updated_at")).toString(),
            updatedByDevice = row.getString("updated_by_device"),
            blobRefs = row.getString("blob_refs")?.split(' '),
        )
    }

    private fun applied(mutation: Mutation, rev: Long) = MutationResult(mutation.mutationId, MutationResult.APPLIED, rev = rev)

    private fun invalidPayload(mutation: Mutation, errors: List<FieldError>) = MutationResult(
        mutation.mutationId,
        MutationResult.REJECTED,
        problem = Problem(title = "Invalid payload", status = 422, code = SyncCodes.PAYLOAD_INVALID, detail = "The payload does not fit the collection's schema.", errors = errors),
    )

    private fun rejected(mutation: Mutation, code: String, status: Int, detail: String) = MutationResult(
        mutation.mutationId,
        MutationResult.REJECTED,
        problem = Problem(title = "Mutation rejected", status = status, code = code, detail = detail),
    )

    public companion object {
        private const val EXPORT_PAGE = 500

        /** The most mutations one push may carry (`PushRequest.mutations`). */
        public const val MAX_MUTATIONS: Int = 500

        /** The most blobs one entity may refer to (`Mutation.blob_refs`). */
        public const val MAX_BLOB_REFS: Int = 100

        /** A blob's name: the SHA-256 of its bytes in lowercase hex. */
        public val SHA256: Regex = Regex("^[0-9a-f]{64}$")

        /** How long tombstones are kept by default (docs/PRIVACY.md, "Retention"). */
        public val TOMBSTONE_RETENTION: Duration = Duration.ofDays(180)

        /** How long mutation results are remembered by default. */
        public val MUTATION_RESULT_RETENTION: Duration = Duration.ofDays(30)

        /** From this many bytes on, only so many payloads are read at once ([largePayloads]). */
        private const val LARGE_PAYLOAD = 256 * 1024

        private const val OP_PUT = "put"
        internal const val OP_DELETE = "delete"
        private val WRITERS = setOf("owner", "editor")
        private val COLLECTION = Regex("^[a-z][a-z0-9_]{0,47}$")
        private val BASE64URL = Regex("^[A-Za-z0-9_-]*={0,2}$")

        /** JSON as the contract writes it, for what the engine stores and streams itself. */
        @OptIn(ExperimentalSerializationApi::class)
        internal val storage = Json {
            namingStrategy = JsonNamingStrategy.SnakeCase
            explicitNulls = false
            ignoreUnknownKeys = true
        }

        private fun isUuid(text: String) = text.length == 36 && runCatching { UUID.fromString(text) }.isSuccess

        private fun encodeCursor(lastId: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(lastId.toByteArray())

        private fun decodeCursor(cursor: String): String = runCatching {
            String(Base64.getUrlDecoder().decode(cursor)).also { UUID.fromString(it) }
        }.getOrElse { throw invalidRequest(listOf(FieldError("cursor", "is not a cursor of this list"))) }
    }
}
