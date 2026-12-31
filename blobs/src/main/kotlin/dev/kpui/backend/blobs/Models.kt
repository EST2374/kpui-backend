package dev.kpui.backend.blobs

import kotlinx.serialization.Serializable

/** The problem codes of blobs and uploads (the contract's `Problem.code`). */
public object BlobCodes {
    /** The blob is larger than the server takes. */
    public const val TOO_LARGE: String = "blobs.too_large"

    /** The space owner's storage would exceed the quota. */
    public const val QUOTA_EXCEEDED: String = "blobs.quota_exceeded"

    /** A chunk's `Upload-Offset` is not where the upload stands; the header of the answer says where. */
    public const val OFFSET_MISMATCH: String = "blobs.offset_mismatch"

    /** The uploaded bytes do not have the announced SHA-256; the upload is discarded. */
    public const val CHECKSUM_MISMATCH: String = "blobs.checksum_mismatch"

    /** The `Range` asks for bytes the blob does not have. */
    public const val RANGE_NOT_SATISFIABLE: String = "blobs.range_not_satisfiable"
}

/** `UploadRequest`: the blob a device is about to send. */
@Serializable
public data class UploadRequest(val sha256: String, val size: Long)

/**
 * `Upload`: where an upload stands. [complete] means the blob is stored; then [id] is absent if
 * no upload was needed (the space had the blob already).
 */
@Serializable
public data class Upload(
    val id: String? = null,
    val spaceId: String,
    val sha256: String,
    val size: Long,
    val offset: Long,
    val complete: Boolean,
    val expiresAt: String? = null,
)

/** `Storage`: what the account's spaces take, against its quota. */
@Serializable
public data class Storage(val usedBytes: Long, val pendingBytes: Long, val quotaBytes: Long? = null)

/** A blob as the export lists it; [missing] when the store does not have its bytes, which then are not in the export. */
@Serializable
public data class BlobInfo(val sha256: String, val size: Long, val createdAt: String, val referenced: Boolean, val missing: Boolean = false)

/** An upload in progress as the export lists it, without the bytes received so far. */
@Serializable
public data class ExportedUpload(
    val id: String,
    val spaceId: String,
    val sha256: String,
    val size: Long,
    val receivedBytes: Long,
    val createdAt: String,
    val expiresAt: String,
)
