package dev.kpui.backend.pim

import dev.kpui.backend.core.FieldError
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.EntityIndex
import dev.kpui.backend.sync.PayloadChecks
import dev.kpui.backend.sync.checkPayload
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.util.UUID

/**
 * The collections of contacts (roadmap B13): `address_books` and `contacts`, with the payload
 * schemas of the contract (`AddressBookPayload`, `ContactPayload`) and their size limits.
 *
 * kpui's apps use them through the sync engine like everything else, offline included; every
 * other app reads and writes the same entities over CardDAV ([AddressBooks]). A contact is its
 * vCard as text, so what one app writes and another does not know survives both ways.
 */
public object ContactsCollections {
    /** The largest contact: its vCard with the picture in it, as UTF-8 JSON. */
    public const val MAX_CONTACT_BYTES: Int = 2 * 1024 * 1024

    /** The largest vCard over CardDAV; the rest of [MAX_CONTACT_BYTES] is for writing it as JSON. */
    public const val MAX_VCARD_BYTES: Int = 1_900_000

    /** The largest address book payload: a name, a description and a few fields. */
    public const val MAX_BOOK_BYTES: Int = 16 * 1024

    internal const val BOOKS = "address_books"
    internal const val CONTACTS = "contacts"

    /** `address_books`: `AddressBookPayload`. */
    public val addressBooks: CollectionDefinition = CollectionDefinition(
        BOOKS, MAX_BOOK_BYTES,
        index = { connection, spaceId, id, rev, payload ->
            DavResources.written(connection, spaceId, id, rev, payload?.let { DavResources.Place(BOOKS, it.text("resource_name") ?: id, null) })
        },
    ) { payload ->
        checkPayload(payload) {
            string("name", required = true, maxLength = 200, pattern = XML_TEXT)
            string("description", maxLength = 1000, pattern = XML_TEXT)
            resourceName()
            fieldClock()
        }
    }

    /** `contacts`: `ContactPayload`. */
    public val contacts: CollectionDefinition = CollectionDefinition(
        CONTACTS, MAX_CONTACT_BYTES,
        index = { connection, spaceId, id, rev, payload ->
            DavResources.written(
                connection, spaceId, id, rev,
                payload?.let {
                    DavResources.Place(it.text("address_book_id")!!.lowercase(), it.text("resource_name") ?: "$id.vcf", VCard.parse(it.text("vcard")!!)?.first("UID"))
                },
            )
        },
    ) { payload ->
        val errors = checkPayload(payload) {
            id("address_book_id", required = true)
            string("vcard", required = true, maxLength = 2_000_000)
            resourceName()
            fieldClock()
        }
        // What a schema cannot say: that the text is one vCard that every client can read.
        val problem = payload.text("vcard")?.takeIf { errors.none { it.field == "vcard" } }?.let(VCard::problemWith)
        if (problem == null) errors else errors + FieldError("vcard", problem)
    }

    /** Both, for the server to register. */
    public val all: List<CollectionDefinition> = listOf(addressBooks, contacts)

    /**
     * The id of the address book every account starts with, in its personal space [spaceId]: the
     * UUIDv5 (RFC 9562) of `address_books` in the space's namespace. An app that makes the book
     * offline and the server that makes it for a CardDAV client so make the same one.
     */
    public fun defaultBookId(spaceId: String): String = uuidV5(UUID.fromString(spaceId), BOOKS)

    private fun PayloadChecks.resourceName() = string("resource_name", maxLength = 255, pattern = RESOURCE_NAME)

    /** One part of a path: not empty, no `/`, no control characters, not `.` or `..`. */
    internal val RESOURCE_NAME = Regex("^(?!\\.{1,2}$)[^/\\u0000-\\u001f\\u007f]+$")

    /** Text that XML can carry, for what a CardDAV client is shown. */
    private val XML_TEXT = Regex("^[^\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f]*$")
}

/** The string [name] of a payload, or null if it is absent or something else. */
internal fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The UUIDv5 (RFC 9562, 5.5) of [name] in [namespace]. */
internal fun uuidV5(namespace: UUID, name: String): String {
    val sha1 = MessageDigest.getInstance("SHA-1")
    sha1.update(ByteBuffer.allocate(16).putLong(namespace.mostSignificantBits).putLong(namespace.leastSignificantBits).array())
    val hash = ByteBuffer.wrap(sha1.digest(name.toByteArray()))
    val high = (hash.getLong() and 0xF000L.inv()) or 0x5000L
    val low = (hash.getLong() and 0x3FFF_FFFF_FFFF_FFFFL) or Long.MIN_VALUE
    return UUID(high, low).toString()
}

/** Keeps `dav_resources` and `dav_removed` true to the entities (see the migration `V15__dav`). */
internal object DavResources {
    /** Where an entity is: its container, its name in there, and its vCard's `UID`. */
    data class Place(val container: String, val name: String, val uid: String?)

    /** The entity [id] was written at [rev] and is now at [wanted], or nowhere. */
    fun written(connection: Connection, spaceId: String, id: String, rev: Long, wanted: Place?) {
        val before = connection.queryOne("SELECT container_id, name, uid FROM dav_resources WHERE space_id = ? AND entity_id = ?", spaceId, id) {
            Place(it.getString(1), it.getString(2), it.getString(3))
        }
        val now = wanted?.copy(name = free(connection, spaceId, id, wanted))
        if (now == before) return
        if (before != null) {
            connection.update("DELETE FROM dav_resources WHERE space_id = ? AND entity_id = ?", spaceId, id)
            if (now == null || now.container != before.container || now.name != before.name) {
                connection.update("INSERT INTO dav_removed (space_id, container_id, name, rev) VALUES (?, ?, ?, ?)", spaceId, before.container, before.name, rev)
            }
        }
        if (now != null) {
            connection.update("DELETE FROM dav_removed WHERE space_id = ? AND container_id = ? AND name = ?", spaceId, now.container, now.name)
            connection.update("INSERT INTO dav_resources (space_id, entity_id, container_id, name, uid) VALUES (?, ?, ?, ?, ?)", spaceId, id, now.container, now.name, now.uid)
        }
    }

    /**
     * The name [wanted] asks for, unless another entity has it: a contact that an app moves to
     * an address book where its name is taken gets its id as the name there.
     */
    private fun free(connection: Connection, spaceId: String, id: String, wanted: Place): String =
        sequenceOf(wanted.name, "$id.vcf").plus(generateSequence(2) { it + 1 }.map { "$id-$it.vcf" }).first { name ->
            connection.queryOne(
                "SELECT 1 FROM dav_resources WHERE space_id = ? AND container_id = ? AND name = ? AND entity_id <> ?",
                spaceId, wanted.container, name, id,
            ) { true } == null
        }
}
