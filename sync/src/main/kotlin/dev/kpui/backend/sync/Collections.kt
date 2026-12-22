package dev.kpui.backend.sync

import dev.kpui.backend.core.FieldError
import kotlinx.serialization.json.JsonObject
import java.sql.Connection

/**
 * A collection of the sync engine, as a feature module defines it: its name (the contract's
 * `CollectionName`), the largest payload it takes, and the check of a plaintext payload against
 * its schema in the contract. Encrypted payloads (`e2ee-v1`) are only checked for size.
 */
public class CollectionDefinition(
    /** The name, for example `notes`: lowercase letters, digits and `_`. */
    public val name: String,
    /** The largest payload in bytes: UTF-8 JSON text for `json`, the ciphertext's text for `e2ee-v1`. */
    public val maxPayloadBytes: Int,
    /** What else has to be true in the database once an entity of the collection is written. */
    public val index: EntityIndex? = null,
    /**
     * The errors of a plaintext payload, empty if it is valid. Field names are JSON paths within
     * the payload (`checklist[2].text`).
     */
    public val validate: (JsonObject) -> List<FieldError>,
) {
    init {
        require(NAME.matches(name)) { "Not a collection name: $name" }
        require(maxPayloadBytes > 0)
    }

    private companion object {
        val NAME = Regex("^[a-z][a-z0-9_]{0,47}$")
    }
}

/**
 * Tables that a feature module derives from the payloads of one of its collections, to find
 * entities by something other than their id (the contacts of an address book, B13).
 */
public fun interface EntityIndex {
    /**
     * The entity [id] of [spaceId] was written with revision [rev]. [payload] is null when the
     * server cannot read it: the entity was deleted, or it is encrypted. Called inside the
     * push's transaction, after the row of the entity: throwing fails the push.
     */
    public fun written(connection: Connection, spaceId: String, id: String, rev: Long, payload: JsonObject?)
}

/** The collections the server knows, filled by the feature modules at start. */
public class Collections(definitions: List<CollectionDefinition> = emptyList()) {
    private val byName = LinkedHashMap<String, CollectionDefinition>()

    init {
        definitions.forEach(::register)
    }

    /** Adds [definition]; a name may be registered once. */
    public fun register(definition: CollectionDefinition) {
        require(byName.putIfAbsent(definition.name, definition) == null) { "Collection ${definition.name} is registered twice" }
    }

    /** The collection named [name], if the server knows it. */
    public operator fun get(name: String): CollectionDefinition? = byName[name]

    /** The names of every known collection. */
    public val names: Set<String> get() = byName.keys
}
