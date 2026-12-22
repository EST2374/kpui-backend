package dev.kpui.backend.pim

import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import dev.kpui.backend.sync.EntityIndex
import dev.kpui.backend.sync.PayloadChecks
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.util.UUID

/** One part of a path: not empty, no `/`, no control characters, not `.` or `..`. */
internal val RESOURCE_NAME = Regex("^(?!\\.{1,2}$)[^/\\u0000-\\u001f\\u007f]+$")

/** Text that XML can carry, for what a DAV client is shown. */
internal val XML_TEXT = Regex("^[^\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f]*$")

/** The contract's `ResourceName`: the last part of an item's address. */
internal fun PayloadChecks.resourceName() = string("resource_name", maxLength = 255, pattern = RESOURCE_NAME)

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

    /** The index of a collection whose readable payloads are at [place]. */
    fun index(place: (id: String, payload: JsonObject) -> Place): EntityIndex = EntityIndex { connection, spaceId, id, rev, payload ->
        written(connection, spaceId, id, rev, payload?.let { place(id, it) })
    }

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
     * an address book where its name is taken gets its id as the name there, with the same ending.
     */
    private fun free(connection: Connection, spaceId: String, id: String, wanted: Place): String =
        sequenceOf(wanted.name).plus(generateSequence(1) { it + 1 }.map { (if (it == 1) id else "$id-$it") + ending(wanted) }).first { name ->
            connection.queryOne(
                "SELECT 1 FROM dav_resources WHERE space_id = ? AND container_id = ? AND name = ? AND entity_id <> ?",
                spaceId, wanted.container, name, id,
            ) { true } == null
        }

    private fun ending(place: Place) = EXTENSION.find(place.name)?.value.orEmpty()

    private val EXTENSION = Regex("\\.(vcf|ics)$")
}
