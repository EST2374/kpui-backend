package dev.kpui.backend.sync

import dev.kpui.backend.core.Problem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/*
 * The bodies of the spaces and sync routes, as the contract names them. Field names are
 * camelCase here and snake_case on the wire.
 */

/** The problem codes of the sync engine (the contract's `Problem.code`). */
public object SyncCodes {
    /** The account may not write (or read) the space. */
    public const val NO_ACCESS: String = "sync.no_access"

    /** The payload does not fit the collection's schema, or the mutation contradicts itself. */
    public const val PAYLOAD_INVALID: String = "sync.payload_invalid"

    /** The payload is larger than the collection allows. */
    public const val PAYLOAD_TOO_LARGE: String = "sync.payload_too_large"

    /** The server does not know the collection. */
    public const val UNKNOWN_COLLECTION: String = "sync.unknown_collection"

    /**
     * A blob the mutation refers to is not (yet) stored in the space. Not remembered, so that
     * the same mutation applies once the upload is done.
     */
    public const val BLOB_MISSING: String = "sync.blob_missing"
}

/** The payload formats (`PayloadFormat`). */
public object PayloadFormats {
    /** A JSON object of the collection's schema. */
    public const val JSON: String = "json"

    /** Base64url ciphertext under a space key (roadmap B12). */
    public const val E2EE_V1: String = "e2ee-v1"
}

/** `Space`. */
@Serializable
public data class SpaceView(val id: String, val kind: String, val name: String, val role: String)

/** `SpacePage`. */
@Serializable
public data class SpacePage(val items: List<SpaceView>, val nextCursor: String? = null)

/** `Entity`: an item of a collection in its latest state, or its tombstone. */
@Serializable
public data class Entity(
    val spaceId: String,
    val collection: String,
    val id: String,
    val rev: Long,
    val deleted: Boolean,
    val payloadFormat: String? = null,
    val keyId: String? = null,
    val payload: JsonElement? = null,
    val updatedAt: String,
    val updatedByDevice: String? = null,
    /** The blobs of the space the entity refers to, by SHA-256; absent when none. */
    val blobRefs: List<String>? = null,
)

/** `ChangeBatch`: the answer of a pull. */
@Serializable
public data class ChangeBatch(
    val changes: List<Entity>,
    val token: String,
    val hasMore: Boolean,
    val reset: Boolean,
)

/**
 * `Mutation`: one change a device pushes. [baseRev] stays a JSON element because the contract
 * allows three kinds of value: a revision, null (a new entity) and `"*"` (last writer wins).
 */
@Serializable
public data class Mutation(
    val mutationId: String,
    val spaceId: String,
    val collection: String,
    val id: String,
    val op: String,
    val baseRev: JsonElement? = null,
    val payloadFormat: String? = null,
    val keyId: String? = null,
    val payload: JsonElement? = null,
    /** The blobs of the space the entity refers to after a `put`; they must be uploaded first. */
    val blobRefs: List<String>? = null,
)

/** `PushRequest`. */
@Serializable
public data class PushRequest(val mutations: List<Mutation>)

/** `MutationResult`. */
@Serializable
public data class MutationResult(
    val mutationId: String,
    val status: String,
    val rev: Long? = null,
    val current: Entity? = null,
    val problem: Problem? = null,
) {
    public companion object {
        /** The mutation changed the entity; [rev] is its new revision. */
        public const val APPLIED: String = "applied"

        /** The server's version differs from the base; merge with [current] and push again. */
        public const val CONFLICT: String = "conflict"

        /** The mutation cannot be applied; [problem] says why. */
        public const val REJECTED: String = "rejected"
    }
}

/** `PushResponse`. */
@Serializable
public data class PushResponse(val results: List<MutationResult>)

/** `ChangeEvent`: a space changed; its sequence is now [seq]. */
@Serializable
public data class ChangeEvent(val spaceId: String, val seq: Long)

/** A remembered result of a device's mutation, as the export lists it. */
@Serializable
public data class RememberedResult(val deviceId: String, val createdAt: String, val result: MutationResult)
