package dev.kpui.backend.photos

import dev.kpui.backend.auth.Principal
import dev.kpui.backend.blobs.Blobs
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** The limits of the server's picture analysis. */
public data class PhotosConfig(
    /** The largest blob the server reads as a picture; larger ones are the phone's to analyse. */
    val maxBytes: Long = 256L * 1024 * 1024,
    /** The most pixels a picture may have (width × height); 250 MP covers a stitched panorama. */
    val maxPixels: Long = 250_000_000,
    /** The most pixels of a progressive JPEG, which is decoded as a whole ([PictureLimits.maxProgressivePixels]). */
    val maxProgressivePixels: Long = 36_000_000,
    /** How many pictures are decoded at once; the rest wait, so memory stays bounded. */
    val concurrent: Int = 2,
)

/**
 * The server's side of B9 for plaintext uploads from clients that cannot read pictures
 * themselves (a browser, a desktop folder sync): reads a blob of a space as a picture, stores
 * its two thumbnails as blobs of the same space, and answers what the payload of a `photos`
 * entity should say. It writes no entity: the client puts the answer into its payload and
 * lists the thumbnails in `blob_refs`, or the thumbnails are collected after the grace period.
 * The phone makes its own thumbnails and reads EXIF itself, so it needs none of this, and an
 * encrypted space (B12) never does.
 */
public class PhotoAnalyzer(
    private val blobs: Blobs,
    private val config: PhotosConfig = PhotosConfig(),
    /** Whether a space is end-to-end encrypted (`Keys.isEncrypted`); the server reads no content there. */
    private val encrypted: suspend (spaceId: String) -> Boolean = { false },
) {
    private val permits = Semaphore(config.concurrent)

    /** Analyses blob [hash] of [spaceId] for [principal], who must be able to write there. */
    public suspend fun analyze(principal: Principal, spaceId: String, hash: String): PhotoAnalysis {
        blobs.requireWriter(principal, spaceId)
        if (encrypted(spaceId)) {
            // Its blobs are ciphertext; one stored in plaintext by mistake is still not the server's to read.
            throw ProblemException(
                Problem(
                    title = "The space is encrypted",
                    status = 422,
                    code = PhotoCodes.UNSUPPORTED,
                    detail = "The space is end-to-end encrypted; its devices make the thumbnails.",
                ),
            )
        }
        val size = blobs.sizeOf(principal, spaceId, hash)
        if (size > config.maxBytes) throw tooLarge("The server reads pictures of at most ${config.maxBytes} bytes.")
        val limits = PictureLimits(maxPixels = config.maxPixels, maxProgressivePixels = config.maxProgressivePixels)
        val picture = permits.withPermit {
            blobs.withFile(spaceId, hash, size) { file ->
                try {
                    withContext(Dispatchers.IO) { Thumbnails.make(file, limits) }
                } catch (e: PictureTooLargeException) {
                    throw tooLarge(e.detail)
                } catch (e: UnsupportedPictureException) {
                    throw ProblemException(
                        Problem(
                            title = "Not a picture the server reads",
                            status = 422,
                            code = PhotoCodes.UNSUPPORTED,
                            detail = "The server reads JPEG, PNG, GIF, BMP and TIFF; the client makes thumbnails of anything else.",
                        ),
                    )
                }
            }
        }
        val small = store(principal, spaceId, picture.small)
        val large = store(principal, spaceId, picture.large)
        val exif = picture.exif
        return PhotoAnalysis(
            mediaType = picture.mediaType,
            width = picture.width,
            height = picture.height,
            orientation = exif?.orientation,
            takenAt = exif?.takenAt,
            camera = exif?.takeIf { it.make != null || it.model != null }?.let { PhotoAnalysis.Camera(it.make, it.model) },
            location = exif?.let { e -> e.latitude?.let { PhotoAnalysis.Location(it, e.longitude!!, e.altitude) } },
            thumbnails = PhotoAnalysis.ThumbnailPair(small, large),
        )
    }

    private suspend fun store(principal: Principal, spaceId: String, thumbnail: Thumbnail): ThumbnailRef {
        val hash = blobs.storeBytes(principal, spaceId, thumbnail.bytes)
        return ThumbnailRef(hash, thumbnail.bytes.size.toLong(), thumbnail.width, thumbnail.height, "image/jpeg")
    }

    private fun tooLarge(detail: String) = ProblemException(Problem(title = "Picture too large", status = 413, code = PhotoCodes.TOO_LARGE, detail = detail))
}
