package dev.kpui.backend.blobs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists

/**
 * Where the bytes of blobs live: a blob is named by its space and the SHA-256 of its bytes, and
 * never changes. The database knows which blobs exist; a store only holds bytes, so the two are
 * backed up separately and stay consistent by name.
 */
public interface BlobStore {
    /** Takes the complete, verified [file] as blob [hash] of [spaceId]; the file may be moved away. */
    public suspend fun put(spaceId: String, hash: String, file: Path)

    /** Opens [length] bytes of the blob from [offset]; throws [NoSuchFileException] if it is not stored. */
    public suspend fun open(spaceId: String, hash: String, offset: Long, length: Long): InputStream

    /**
     * The blob as a file of this machine, for work that seeks in it (decoding a picture), or null
     * if the store keeps none: the caller then copies what [open] gives. The file is the store's
     * own and must not be changed.
     */
    public suspend fun file(spaceId: String, hash: String): Path? = null

    /** Deletes the blob, if it is stored. */
    public suspend fun delete(spaceId: String, hash: String)

    /** Deletes every blob of [spaceId] (erasure, GDPR Art. 17). */
    public suspend fun deleteSpace(spaceId: String)

    /** Whether the store answers (`/readyz`). */
    public suspend fun isReady(): Boolean
}

/**
 * Blobs as files under [root]: `<space id>/<first two hex digits>/<hash>`. Uploads are written
 * next to it in the same data directory, so that taking a finished upload is a rename.
 */
public class FileBlobStore(private val root: Path) : BlobStore {
    init {
        Files.createDirectories(root)
    }

    private fun pathOf(spaceId: String, hash: String): Path = root.resolve(spaceId).resolve(hash.substring(0, 2)).resolve(hash)

    override suspend fun put(spaceId: String, hash: String, file: Path): Unit = withContext(Dispatchers.IO) {
        val target = pathOf(spaceId, hash)
        Files.createDirectories(target.parent)
        try {
            Files.move(file, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            // Another file system: copy beside the target first, so that a reader never sees half a blob.
            val partial = target.resolveSibling("$hash.partial")
            Files.copy(file, partial, StandardCopyOption.REPLACE_EXISTING)
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING)
            file.deleteIfExists()
        }
    }

    override suspend fun open(spaceId: String, hash: String, offset: Long, length: Long): InputStream = withContext(Dispatchers.IO) {
        val channel = FileChannel.open(pathOf(spaceId, hash), StandardOpenOption.READ)
        channel.position(offset)
        BoundedInputStream(Channels.newInputStream(channel), length)
    }

    override suspend fun file(spaceId: String, hash: String): Path = pathOf(spaceId, hash)

    override suspend fun delete(spaceId: String, hash: String): Unit = withContext(Dispatchers.IO) {
        val path = pathOf(spaceId, hash)
        path.deleteIfExists()
        // Leave no empty folders behind, but never fail because another blob arrived meanwhile.
        runCatching { Files.deleteIfExists(path.parent) }
    }

    override suspend fun deleteSpace(spaceId: String): Unit = withContext(Dispatchers.IO) {
        deleteTree(root.resolve(spaceId))
    }

    override suspend fun isReady(): Boolean = withContext(Dispatchers.IO) { root.exists() && Files.isWritable(root) }
}

/** Deletes [path] and everything below it, if it exists. */
internal fun deleteTree(path: Path) {
    if (!path.exists()) return
    Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { it.deleteIfExists() } }
}

/** At most [remaining] bytes of [input]; closing it closes [input]. */
internal class BoundedInputStream(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        return input.read().also { if (it >= 0) remaining-- }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n > 0) remaining -= n
        return n
    }

    override fun close(): Unit = input.close()
}
