package dev.kpui.backend.photos

import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.PayloadChecks
import dev.kpui.backend.sync.checkPayload

/**
 * The collections of Photos (roadmap B9): `photos`, `albums` and `album_photos`, with the
 * payload schemas of the contract (`PhotoPayload`, `AlbumPayload`, `AlbumPhotoPayload`).
 *
 * A photo's bytes and its two thumbnails are blobs (B6) that the entity lists in `blob_refs`.
 * What the payload says about the picture (when, with which camera, where, how large) comes
 * from the phone, which reads it while backing up, or from the server's analysis
 * ([PhotoAnalyzer]) for plaintext uploads from elsewhere; either way the client writes it into
 * the payload, so the server never writes entities and the same collections work with
 * encrypted payloads (B12).
 */
public object PhotosCollections {
    /** The largest photo payload: what the picture is, its thumbnails and a caption. */
    public const val MAX_PHOTO_BYTES: Int = 16 * 1024

    /** The largest album payload: a name and a cover. */
    public const val MAX_ALBUM_BYTES: Int = 16 * 1024

    /** The largest membership payload: two ids and a time. */
    public const val MAX_ALBUM_PHOTO_BYTES: Int = 4 * 1024

    /** The largest picture or video: 1 TiB, as for files. */
    private const val MAX_SIZE: Long = 1L shl 40

    /** Pixels along one side; far beyond any camera, small enough to stay a sane number. */
    private const val MAX_SIDE: Long = 1_000_000

    /** `photos`: `PhotoPayload`. */
    public val photos: CollectionDefinition = CollectionDefinition("photos", MAX_PHOTO_BYTES) { payload ->
        checkPayload(payload) {
            string("sha256", required = true, maxLength = 64, pattern = SHA256)
            integer("size", required = true, min = 0, max = MAX_SIZE)
            string("media_type", maxLength = 255)
            string("file_name", maxLength = 255)
            string("taken_at", maxLength = 64, pattern = LOCAL_TIME)
            integer("width", min = 1, max = MAX_SIDE)
            integer("height", min = 1, max = MAX_SIDE)
            integer("orientation", min = 1, max = 8)
            integer("duration_ms", min = 0, max = Long.MAX_VALUE)
            obj("camera") {
                string("make", maxLength = 100)
                string("model", maxLength = 100)
            }
            obj("location", nullable = true) {
                number("latitude", required = true, min = -90.0, max = 90.0)
                number("longitude", required = true, min = -180.0, max = 180.0)
                number("altitude", min = -20_000.0, max = 100_000.0)
            }
            obj("thumbnails") {
                obj("small") { thumbnail() }
                obj("large") { thumbnail() }
            }
            boolean("favorite")
            string("caption", maxLength = 2000)
            timestamp("trashed_at", nullable = true)
            fieldClock()
        }
    }

    /** `albums`: `AlbumPayload`. */
    public val albums: CollectionDefinition = CollectionDefinition("albums", MAX_ALBUM_BYTES) { payload ->
        checkPayload(payload) {
            string("name", required = true, maxLength = 200)
            id("cover_photo_id", nullable = true)
            fieldClock()
        }
    }

    /** `album_photos`: `AlbumPhotoPayload`, one photo in one album. */
    public val albumPhotos: CollectionDefinition = CollectionDefinition("album_photos", MAX_ALBUM_PHOTO_BYTES) { payload ->
        checkPayload(payload) {
            id("album_id", required = true)
            id("photo_id", required = true)
            timestamp("added_at")
        }
    }

    /** All three, for the server to register. */
    public val all: List<CollectionDefinition> = listOf(photos, albums, albumPhotos)

    /** A thumbnail: a blob with its size in bytes and pixels. */
    private fun PayloadChecks.thumbnail() {
        string("sha256", required = true, maxLength = 64, pattern = SHA256)
        integer("size", required = true, min = 0, max = MAX_SIZE)
        integer("width", required = true, min = 1, max = MAX_SIDE)
        integer("height", required = true, min = 1, max = MAX_SIDE)
        string("media_type", maxLength = 255)
    }

    private val SHA256 = Regex("^[0-9a-f]{64}$")

    /**
     * When a picture was taken, as the camera's clock said: a local date and time, with the
     * offset from UTC when the camera wrote one (EXIF 2.31's `OffsetTimeOriginal`).
     */
    private val LOCAL_TIME = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})?$")
}
