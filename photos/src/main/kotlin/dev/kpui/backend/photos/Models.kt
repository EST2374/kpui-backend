package dev.kpui.backend.photos

import kotlinx.serialization.Serializable

/** The problem codes of photos (the contract's `Problem.code`). */
public object PhotoCodes {
    /** The blob is not a picture the server can read; the phone makes the thumbnails. */
    public const val UNSUPPORTED: String = "photos.unsupported"

    /** The blob or its pixels are more than the server decodes. */
    public const val TOO_LARGE: String = "photos.too_large"
}

/** `PhotoAnalysis`: what the server read from a picture and the thumbnails it stored. */
@Serializable
public data class PhotoAnalysis(
    val mediaType: String,
    val width: Int,
    val height: Int,
    val orientation: Int? = null,
    val takenAt: String? = null,
    val camera: Camera? = null,
    val location: Location? = null,
    val thumbnails: ThumbnailPair,
) {
    /** `Camera`. */
    @Serializable
    public data class Camera(val make: String? = null, val model: String? = null)

    /** `Location`. */
    @Serializable
    public data class Location(val latitude: Double, val longitude: Double, val altitude: Double? = null)

    /** The two thumbnails. */
    @Serializable
    public data class ThumbnailPair(val small: ThumbnailRef, val large: ThumbnailRef)
}

/** `ThumbnailRef`: a thumbnail blob of the space. */
@Serializable
public data class ThumbnailRef(val sha256: String, val size: Long, val width: Int, val height: Int, val mediaType: String)
