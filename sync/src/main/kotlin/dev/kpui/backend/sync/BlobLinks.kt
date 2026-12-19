package dev.kpui.backend.sync

import java.sql.Connection

/**
 * What the sync engine asks of the blob module (B6) to keep entities' `blob_refs` true: whether
 * the blobs a mutation names are stored in the space, and which blobs gained or lost a
 * reference. Every call runs inside the push's transaction. The engine itself keeps the
 * references (`entity_blobs`); the blob module decides what an unreferenced blob means.
 */
public interface BlobLinks {
    /** Of [hashes], those that are not stored in [spaceId]. */
    public fun missing(connection: Connection, spaceId: String, hashes: Collection<String>): Set<String>

    /** [hashes] of [spaceId] got a reference from an entity. */
    public fun linked(connection: Connection, spaceId: String, hashes: Collection<String>)

    /** [hashes] of [spaceId] lost a reference at [now] (Unix milliseconds); some may have none left. */
    public fun unlinked(connection: Connection, spaceId: String, hashes: Collection<String>, now: Long)

    /** No blob store: every reference is missing. */
    public object None : BlobLinks {
        override fun missing(connection: Connection, spaceId: String, hashes: Collection<String>): Set<String> = hashes.toSet()

        override fun linked(connection: Connection, spaceId: String, hashes: Collection<String>) {}

        override fun unlinked(connection: Connection, spaceId: String, hashes: Collection<String>, now: Long) {}
    }
}
