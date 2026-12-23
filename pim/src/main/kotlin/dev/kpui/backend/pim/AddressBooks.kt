package dev.kpui.backend.pim

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Scopes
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

/** An address book as a CardDAV client sees it: one that the account can read, in any of its spaces. */
internal class Book(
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

/** A contact of a [Book]; [vcard] only where it was asked for. */
internal class Contact(val id: String, val name: String, val uid: String?, val rev: Long, val updatedAt: Instant, val payload: JsonObject?) {
    val vcard: String? get() = payload?.text("vcard")
    val etag: String get() = "\"$rev\""
}

/** What changed in a [Book] since a token: contacts by their current state, and names that are gone. */
internal class BookChanges(val changed: List<Contact>, val removed: List<String>, val token: String, val more: Boolean)

/** How writing over CardDAV went, for [AddressBooks.put] and the others. */
internal sealed interface Written {
    /** Done; [etag] is the contact's new one. */
    class Done(val created: Boolean, val etag: String) : Written

    /** `If-Match` or `If-None-Match` does not hold, also when another device was faster. */
    data object PreconditionFailed : Written

    data object NotFound : Written

    /** The account (or its token) may read the address book but not change it. */
    data object ReadOnly : Written

    data object TooLarge : Written

    /** The vCard cannot be stored, for the reason [why]. */
    class Invalid(val why: String) : Written

    /** Another contact of the address book, or this one before, has another UID: [name] is where it is. */
    class UidConflict(val name: String) : Written
}

/** What a request says about the version it expects: `If-Match`, `If-None-Match: *`, or nothing. */
internal class Expected(val etags: Set<String>? = null, val absent: Boolean = false)

/**
 * Address books and their contacts as CardDAV (RFC 6352) sees them (roadmap B13), over the
 * entities of the sync engine: every change goes through [SyncEngine.push], so a contact saved
 * by DAVx⁵ reaches the kpui apps as any other change does, and the other way round.
 *
 * End-to-end encrypted spaces have no address books here: CardDAV needs vCards that the server
 * can read. kpui's apps still sync the contacts in them.
 */
public class AddressBooks(
    private val db: Database,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
) : AccountData {
    private val ids = Ids(clock)

    // ---- reading ----

    /** The address books [principal] can read, its own first; makes the first one if there never was any. */
    internal suspend fun books(principal: Principal): List<Book> {
        val books = db.read { booksOf(it, principal) }
        if (books.isNotEmpty() || !mayWrite(principal)) return books
        val space = db.read { personalSpace(it, principal) } ?: return books
        // Applied once per account: where the user deleted this book, its tombstone is a conflict.
        push(principal, space, ContactsCollections.BOOKS, ContactsCollections.defaultBookId(space), JsonNull, JsonObject(mapOf("name" to JsonPrimitive("Contacts"))))
        return db.read { booksOf(it, principal) }
    }

    /** The address book whose address ends with [segment]. */
    internal suspend fun book(principal: Principal, segment: String): Book? = books(principal).firstOrNull { it.segment == segment }

    private fun booksOf(connection: Connection, principal: Principal): List<Book> = connection.queryList(
        """SELECT s.id AS space, s.kind, m.role, r.name, e.id, e.rev, e.payload
           FROM space_members m JOIN spaces s ON s.id = m.space_id
           JOIN dav_resources r ON r.space_id = s.id AND r.container_id = ?
           JOIN entities e ON e.space_id = r.space_id AND e.id = r.entity_id
           WHERE m.account_id = ? AND s.key_id IS NULL
           ORDER BY CASE s.kind WHEN 'personal' THEN 0 ELSE 1 END, s.id, e.id""",
        ContactsCollections.BOOKS, principal.accountId.toString(),
    ) { row ->
        val payload = Json.parseToJsonElement(row.getString("payload")).jsonObject
        val space = row.getString("space")
        val id = row.getString("id")
        Book(
            spaceId = space,
            id = id,
            rev = row.getLong("rev"),
            // A name is a client's choice, so only the account's own space may choose one: in a
            // shared space another member could take the address of one of its own books.
            segment = if (row.getString("kind") == PERSONAL) row.getString("name") else "$space~$id",
            name = payload.text("name").orEmpty(),
            description = payload.text("description")?.takeIf { it.isNotEmpty() },
            writable = row.getString("role") in WRITERS && mayWrite(principal),
            payload = payload,
        )
    }

    private fun personalSpace(connection: Connection, principal: Principal): String? = connection.queryOne(
        "SELECT s.id FROM spaces s JOIN space_members m ON m.space_id = s.id WHERE m.account_id = ? AND s.kind = '$PERSONAL' AND s.key_id IS NULL",
        principal.accountId.toString(),
    ) { it.getString(1) }

    /** Every contact of [book] without its vCard, by name. */
    internal suspend fun contacts(book: Book): List<Contact> = db.read { connection ->
        connection.queryList("SELECT $LISTED, NULL AS payload $FROM ORDER BY r.name", book.spaceId, book.container) { contact(it) }
    }

    /** The contact [name] of [book] with its vCard. */
    internal suspend fun contact(book: Book, name: String): Contact? = db.read { find(it, book, name) }

    /**
     * Hands every contact of [book] that is among [names] (null: all) to [each] with its vCard,
     * read a few at a time, since pictures make them large. Returns the names that are not there.
     */
    internal suspend fun forEachContact(book: Book, names: Collection<String>?, each: suspend (Contact) -> Unit): List<String> {
        val missing = ArrayList<String>()
        for (page in (names?.distinct() ?: contacts(book).map { it.name }).chunked(PAGE)) {
            val found = db.read { connection ->
                connection.queryList("SELECT $LISTED, e.payload $FROM AND r.name IN (${page.joinToString { "?" }})", book.spaceId, book.container, *page.toTypedArray()) { contact(it) }
            }.associateBy { it.name }
            for (name in page) found[name]?.let { each(it) } ?: missing.add(name)
        }
        return missing
    }

    private fun find(connection: Connection, book: Book, name: String): Contact? =
        connection.queryOne("SELECT $LISTED, e.payload $FROM AND r.name = ?", book.spaceId, book.container, name) { contact(it) }

    private fun contact(row: ResultSet) = Contact(
        id = row.getString("id"),
        name = row.getString("name"),
        uid = row.getString("uid"),
        rev = row.getLong("rev"),
        updatedAt = Instant.ofEpochMilli(row.getLong("updated_at")),
        payload = row.getString("payload")?.let { Json.parseToJsonElement(it).jsonObject },
    )

    // ---- what changed ----

    /** The sync token of [book] as it is now (RFC 6578); it changes when one of its contacts does. */
    internal suspend fun token(book: Book): String = token(epoch(), db.read { position(it, book) })

    /**
     * What changed in [book] since [token] (null: everything there is), at most [limit] items.
     * Null if the token is not one this server can go on from: it is from before a restore, or
     * older than the deletions the server still remembers. The client then starts anew.
     */
    internal suspend fun changes(book: Book, token: String?, limit: Int?): BookChanges? {
        val epoch = epoch()
        val since = if (token == null) 0L else TOKEN.matchEntire(token)?.takeIf { it.groupValues[1] == epoch }?.groupValues?.get(2)?.toLongOrNull() ?: return null
        return db.read { connection ->
            // Everything up to here goes into the answer; what is written meanwhile has a higher
            // revision and comes with the next one.
            val upTo = position(connection, book)
            val purged = connection.queryOne("SELECT purged_seq FROM spaces WHERE id = ?", book.spaceId) { it.getLong(1) } ?: 0
            if (token != null && (since < purged || since > upTo)) return@read null
            val max = limit?.let { it + 1 } ?: Int.MAX_VALUE
            val changed = connection.queryList(
                "SELECT $LISTED, NULL AS payload $FROM AND e.rev > ? AND e.rev <= ? ORDER BY e.rev LIMIT ?",
                book.spaceId, book.container, since, upTo, max,
            ) { contact(it) }
            // A client that has nothing yet has nothing to remove either.
            val removed = if (token == null) emptyList() else connection.queryList(
                "SELECT name, rev FROM dav_removed WHERE space_id = ? AND container_id = ? AND rev > ? AND rev <= ? ORDER BY rev LIMIT ?",
                book.spaceId, book.container, since, upTo, max,
            ) { it.getString(1) to it.getLong(2) }
            if (limit == null || changed.size + removed.size <= limit) {
                return@read BookChanges(changed, removed.map { it.first }, token(epoch, upTo), more = false)
            }
            // Every change has a revision of its own, so the answer can end after any of them.
            val last = (changed.map { it.rev } + removed.map { it.second }).sorted()[limit - 1]
            BookChanges(changed.filter { it.rev <= last }, removed.filter { it.second <= last }.map { it.first }, token(epoch, last), more = true)
        }
    }

    /**
     * The revision of the last change in [book]. Not the space's own, which every note moves on:
     * a phone would ask for changes each time and get none. Never below what was purged, so that
     * a new token is always one to go on from.
     */
    private fun position(connection: Connection, book: Book): Long = connection.queryOne(
        """SELECT (SELECT MAX(e.rev) $FROM), (SELECT MAX(rev) FROM dav_removed WHERE space_id = ? AND container_id = ?),
           (SELECT purged_seq FROM spaces WHERE id = ?)""",
        book.spaceId, book.container, book.spaceId, book.container, book.spaceId,
    ) { maxOf(it.getLong(1), it.getLong(2), it.getLong(3)) } ?: 0

    private suspend fun epoch(): String = ServerState.currentEpoch(db) ?: ServerState.epoch(db)

    private fun token(epoch: String, position: Long) = "urn:kpui:sync:$epoch:$position"

    // ---- writing ----

    /** Stores [vcard] as the contact [name] of [book]. */
    internal suspend fun put(principal: Principal, book: Book, name: String, vcard: String, expected: Expected): Written {
        if (!book.writable) return Written.ReadOnly
        if (vcard.toByteArray().size > ContactsCollections.MAX_VCARD_BYTES) return Written.TooLarge
        VCard.problemWith(vcard)?.let { return Written.Invalid(it) }
        val uid = VCard.parse(vcard)?.first("UID") ?: return Written.Invalid("must have one UID")
        val (current, holder, free) = db.read { connection ->
            val current = find(connection, book, name)
            val holder = connection.queryOne("SELECT name FROM dav_resources WHERE space_id = ? AND container_id = ? AND uid = ? AND name <> ?", book.spaceId, book.container, uid, name) { it.getString(1) }
            Triple(current, holder, if (current == null) newId(connection, book, name) else null)
        }
        if (!holds(expected, current)) return Written.PreconditionFailed
        if (holder != null) return Written.UidConflict(holder)
        if (current?.uid != null && current.uid != uid) return Written.UidConflict(name)
        val payload = JsonObject(
            current?.payload.orEmpty() + mapOf(
                "address_book_id" to JsonPrimitive(book.container),
                "resource_name" to JsonPrimitive(name),
                "vcard" to JsonPrimitive(vcard),
                "field_clock" to clockOf(principal, current?.payload, "vcard"),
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
        val result = push(principal, book.spaceId, ContactsCollections.CONTACTS, id, base, payload)
        return written(result, created = current == null)
    }

    /**
     * An id for the new contact [name], with the revision of its tombstone if it was deleted
     * before. Made from its address, so that two requests that create it at once meet in one
     * entity and one of them is told, also if the other was done since this one looked for the
     * contact; only where one that has moved to another address book took that id along, it is a
     * new one.
     */
    private fun newId(connection: Connection, book: Book, name: String): Pair<String, Long?> {
        val id = uuidV5(UUID.fromString(book.id), name)
        return connection.queryOne(
            """SELECT e.rev, e.deleted, e.collection, r.container_id, r.name FROM entities e
               LEFT JOIN dav_resources r ON r.space_id = e.space_id AND r.entity_id = e.id
               WHERE e.space_id = ? AND e.id = ?""",
            book.spaceId, id,
        ) { row ->
            when {
                row.getString("container_id") == book.container && row.getString("name") == name -> id to null
                row.getBoolean("deleted") && row.getString("collection") == ContactsCollections.CONTACTS -> id to row.getLong("rev")
                else -> ids.next().toString() to null
            }
        } ?: (id to null)
    }

    /** Deletes the contact [name] of [book]. */
    internal suspend fun delete(principal: Principal, book: Book, name: String, expected: Expected): Written {
        val current = contact(book, name) ?: return Written.NotFound
        if (!book.writable) return Written.ReadOnly
        if (!holds(expected, current)) return Written.PreconditionFailed
        val base = if (expected.etags == null) JsonPrimitive("*") else JsonPrimitive(current.rev)
        return written(push(principal, book.spaceId, ContactsCollections.CONTACTS, current.id, base, null), created = false)
    }

    /** Makes an address book at [segment] in the personal space; null if there is one already. */
    internal suspend fun createBook(principal: Principal, segment: String, name: String, description: String?): Written? {
        if (!mayWrite(principal)) return Written.ReadOnly
        val space = db.read { personalSpace(it, principal) } ?: return Written.ReadOnly
        if (book(principal, segment) != null) return null
        val fields = mapOf("name" to name, "description" to description, "resource_name" to segment).filterValues { it != null }.mapValues { JsonPrimitive(it.value) }
        return written(push(principal, space, ContactsCollections.BOOKS, ids.next().toString(), JsonNull, JsonObject(fields)), created = true)
    }

    /** Changes the fields of [book] named in [fields]; null removes one. */
    internal suspend fun updateBook(principal: Principal, book: Book, fields: Map<String, String?>): Written {
        if (!book.writable) return Written.ReadOnly
        val payload = book.payload + fields.mapValues { JsonPrimitive(it.value) } + ("field_clock" to clockOf(principal, book.payload, *fields.keys.toTypedArray()))
        return written(push(principal, book.spaceId, ContactsCollections.BOOKS, book.id, JsonPrimitive(book.rev), JsonObject(payload.filterValues { it != JsonNull })), created = false)
    }

    /** Deletes [book] with every contact in it. */
    internal suspend fun deleteBook(principal: Principal, book: Book): Written {
        if (!book.writable) return Written.ReadOnly
        for (page in contacts(book).chunked(SyncEngine.MAX_MUTATIONS)) {
            sync.push(principal, page.map { mutation(book.spaceId, ContactsCollections.CONTACTS, it.id, JsonPrimitive("*"), null) })
        }
        return written(push(principal, book.spaceId, ContactsCollections.BOOKS, book.id, JsonPrimitive("*"), null), created = false)
    }

    private suspend fun push(principal: Principal, spaceId: String, collection: String, id: String, base: JsonElement, payload: JsonObject?): MutationResult =
        sync.push(principal, listOf(mutation(spaceId, collection, id, base, payload))).results.single()

    private fun mutation(spaceId: String, collection: String, id: String, base: JsonElement, payload: JsonObject?) =
        Mutation(ids.next().toString(), spaceId, collection, id, if (payload == null) "delete" else "put", base, payload = payload)

    private fun written(result: MutationResult, created: Boolean): Written = when (result.status) {
        MutationResult.APPLIED -> Written.Done(created, "\"${result.rev}\"")
        MutationResult.CONFLICT -> Written.PreconditionFailed
        else -> when (result.problem?.status) {
            403 -> Written.ReadOnly
            413 -> Written.TooLarge
            else -> Written.Invalid(result.problem?.errors?.firstOrNull()?.let { "${it.field} ${it.message}" } ?: result.problem?.detail.orEmpty())
        }
    }

    private fun holds(expected: Expected, current: Contact?): Boolean =
        if (expected.absent) current == null else expected.etags == null || (current != null && ("*" in expected.etags || current.etag in expected.etags))

    /**
     * The payload's `field_clock` with [fields] changed now (the contract's `FieldClock`), so
     * that an app that merges an offline edit sees that the change over CardDAV is the newer one.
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

    /** `contacts-removed.json`: the addresses of deleted contacts; everything else is in the spaces' entities. */
    override suspend fun exportFiles(accountId: UUID): Map<String, String> {
        val removed = db.read { connection ->
            connection.queryList(
                """SELECT d.space_id, d.container_id, d.name FROM dav_removed d JOIN space_members m ON m.space_id = d.space_id
                   WHERE m.account_id = ? ORDER BY d.space_id, d.container_id, d.name""",
                accountId.toString(),
            ) { RemovedName(it.getString(1), it.getString(2), it.getString(3)) }
        }
        return if (removed.isEmpty()) emptyMap() else mapOf("contacts-removed.json" to json.encodeToString(ListSerializer(RemovedName.serializer()), removed))
    }

    /** Forgets the names whose tombstones are purged; the retention job purges those first. */
    override suspend fun purge(expiredBefore: Instant): Int = db.write { connection ->
        connection.update("DELETE FROM dav_removed WHERE rev <= (SELECT s.purged_seq FROM spaces s WHERE s.id = dav_removed.space_id)")
    }

    @Serializable
    private data class RemovedName(val spaceId: String, val addressBookId: String, val resourceName: String)

    private val Book.container get() = id.lowercase()

    private fun mayWrite(principal: Principal) = principal.scopes?.contains(Scopes.CONTACTS_WRITE) ?: true

    private companion object {
        const val PERSONAL = "personal"
        val WRITERS = setOf("owner", "editor")

        /** How many contacts with their pictures are in memory at once. */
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
