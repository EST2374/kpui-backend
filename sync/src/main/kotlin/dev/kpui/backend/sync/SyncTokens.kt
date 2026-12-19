package dev.kpui.backend.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Base64

/**
 * What a sync token holds (docs/architecture.md, "Pulling changes"): its format's version, the
 * server's epoch, the collections the client pulls, and per space the position (`seq`) up to
 * which the client has every change. Opaque to clients: base64url of compact JSON.
 *
 * It is not signed: a client that edits its token only harms its own sync, since every pull
 * checks the account's access to each space again.
 */
@Serializable
internal data class SyncToken(
    @SerialName("v") val version: Int = VERSION,
    @SerialName("e") val epoch: String,
    /** Sorted; null for every collection the server knows. */
    @SerialName("c") val collections: List<String>? = null,
    @SerialName("s") val positions: Map<String, Long> = emptyMap(),
    /**
     * Per space, the `purged_seq` when the token was made. A later purge above a position means
     * the client may have missed a deletion; a position below a purge the token already knew of
     * is the middle of a snapshot, which needs no tombstones.
     */
    @SerialName("p") val purged: Map<String, Long> = emptyMap(),
) {
    fun encode(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(json.encodeToString(serializer(), this).toByteArray())

    companion object {
        const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true }

        /** The token in [text], or null if it is not one (garbage, or another version). */
        fun decode(text: String): SyncToken? = try {
            json.decodeFromString(serializer(), String(Base64.getUrlDecoder().decode(text))).takeIf { it.version == VERSION }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: kotlinx.serialization.SerializationException) {
            null
        }
    }
}
