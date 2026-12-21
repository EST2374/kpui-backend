package dev.kpui.backend.files

import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.PayloadChecks
import dev.kpui.backend.sync.checkPayload

/**
 * The collections of Files (roadmap B8): `files` and `folders`, with the payload schemas of the
 * contract (`FilePayload`, `FolderPayload`) and their size limits.
 *
 * A file's bytes are blobs (B6): the payload names the current content and the versions kept
 * by its SHA-256, and the entity lists all of them in `blob_refs`, so that a blob stays while
 * a version needs it and is collected when the last reference goes. The tree, moving,
 * renaming, the trash and the 30 days of versions are the clients' rules (the contract's
 * descriptions of the payloads): the server only stores them, which is what lets the payloads
 * be ciphertext once end-to-end encryption (B12) arrives.
 */
public object FilesCollections {
    /** The largest file payload: a name, the content's description and up to [MAX_VERSIONS] versions. */
    public const val MAX_FILE_BYTES: Int = 64 * 1024

    /** The largest folder payload: a name and a few fields. */
    public const val MAX_FOLDER_BYTES: Int = 16 * 1024

    /** The most versions a file keeps besides its current content. */
    public const val MAX_VERSIONS: Int = 50

    /** The largest file: 1 TiB, far beyond what a blob may be (`KPUI_BLOBS_MAX_SIZE`). */
    private const val MAX_SIZE: Long = 1L shl 40

    /** `files`: `FilePayload`. */
    public val files: CollectionDefinition = CollectionDefinition("files", MAX_FILE_BYTES) { payload ->
        checkPayload(payload) {
            string("name", required = true, maxLength = 255, pattern = NAME)
            id("folder_id", nullable = true)
            content()
            string("media_type", maxLength = 255)
            timestamp("trashed_at", nullable = true)
            objectArray("versions", maxItems = MAX_VERSIONS) {
                content()
                timestamp("replaced_at", required = true)
            }
            fieldClock()
        }
    }

    /** `folders`: `FolderPayload`. */
    public val folders: CollectionDefinition = CollectionDefinition("folders", MAX_FOLDER_BYTES) { payload ->
        checkPayload(payload) {
            string("name", required = true, maxLength = 255, pattern = NAME)
            id("parent_id", nullable = true)
            timestamp("trashed_at", nullable = true)
            fieldClock()
        }
    }

    /** Both, for the server to register. */
    public val all: List<CollectionDefinition> = listOf(files, folders)

    /** What a file's content and each of its versions say: the blob, its size, when it was written. */
    private fun PayloadChecks.content() {
        string("sha256", required = true, maxLength = 64, pattern = SHA256)
        integer("size", required = true, min = 0, max = MAX_SIZE)
        timestamp("modified_at")
    }

    /**
     * A name as every file system of the apps' platforms takes it: not empty, no `/` and no NUL,
     * and not `.` or `..`. Other characters that some systems refuse (`\`, `:` on Windows) are
     * the client's to replace when it writes a file there.
     */
    private val NAME = Regex("^(?!\\.{1,2}$)[^/\\u0000]+$")

    private val SHA256 = Regex("^[0-9a-f]{64}$")
}
