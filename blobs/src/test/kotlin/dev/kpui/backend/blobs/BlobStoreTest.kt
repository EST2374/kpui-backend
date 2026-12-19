package dev.kpui.backend.blobs

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.time.Duration
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The same checks for every [BlobStore]: the file system always, S3 (SeaweedFS) where Docker runs. */
abstract class BlobStoreContract {
    abstract fun store(): BlobStore

    private fun file(bytes: ByteArray) = Files.createTempFile("blob", ".bin").also { Files.write(it, bytes) }

    @Test
    fun storesReadsInRangesAndDeletes() = runBlocking {
        val store = store()
        val space = UUID.randomUUID().toString()
        val bytes = Random(1).nextBytes(300_000)
        val hash = "ab" + "0".repeat(62)
        store.put(space, hash, file(bytes))
        assertContentEquals(bytes, store.open(space, hash, 0, bytes.size.toLong()).use { it.readBytes() })
        assertContentEquals(bytes.copyOfRange(1000, 1100), store.open(space, hash, 1000, 100).use { it.readBytes() })
        assertContentEquals(ByteArray(0), store.open(space, hash, 5, 0).use { it.readBytes() })
        store.delete(space, hash)
        assertFailsWith<NoSuchFileException> { store.open(space, hash, 0, 10).use { it.readBytes() } }
        store.delete(space, hash) // deleting twice is fine
    }

    @Test
    fun deletingASpaceLeavesOthers() = runBlocking {
        val store = store()
        val (one, two) = UUID.randomUUID().toString() to UUID.randomUUID().toString()
        val hashes = (1..3).map { "%064x".format(it) }
        for (hash in hashes) store.put(one, hash, file(hash.toByteArray()))
        store.put(two, hashes[0], file("other".toByteArray()))
        store.deleteSpace(one)
        for (hash in hashes) assertFailsWith<NoSuchFileException> { store.open(one, hash, 0, 1).use { it.readBytes() } }
        assertContentEquals("other".toByteArray(), store.open(two, hashes[0], 0, 5).use { it.readBytes() })
        assertTrue(store.isReady())
    }
}

class FileBlobStoreTest : BlobStoreContract() {
    override fun store(): BlobStore = FileBlobStore(Files.createTempDirectory("kpui-blobs"))
}

class S3BlobStoreTest : BlobStoreContract() {
    override fun store(): BlobStore {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "S3 tests need Docker")
        return S3BlobStore(SeaweedFs.config)
    }

    @Test
    fun aWrongSecretIsRefused() = runBlocking {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "S3 tests need Docker")
        val wrong = S3BlobStore(SeaweedFs.config.copy(secretKey = "not-the-secret"))
        kotlin.test.assertFalse(wrong.isReady(), "the signature is checked, so a wrong key is refused")
    }

    /** One SeaweedFS for the test JVM: a small S3 server that checks Signature Version 4. */
    private object SeaweedFs {
        private const val ACCESS = "kpui"
        private const val SECRET = "kpui-secret-key"

        val config: S3Config by lazy {
            val container = GenericContainer(DockerImageName.parse("chrislusf/seaweedfs:3.97"))
                .withCopyToContainer(
                    Transferable.of(
                        """{"identities":[{"name":"kpui","credentials":[{"accessKey":"$ACCESS","secretKey":"$SECRET"}],"actions":["Admin","Read","Write","List"]}]}""",
                    ),
                    "/etc/s3.json",
                )
                .withCommand("server", "-dir=/data", "-s3", "-s3.port=8333", "-s3.config=/etc/s3.json", "-master.volumeSizeLimitMB=64", "-volume.max=20")
                .withExposedPorts(8333)
                .waitingFor(Wait.forLogMessage(".*Start Seaweed S3 API Server.*", 1).withStartupTimeout(Duration.ofMinutes(2)))
            container.start()
            // The filer may need a moment after the S3 server is up.
            val deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos()
            while (true) {
                val result = container.execInContainer("sh", "-c", "echo 's3.bucket.create -name kpui' | weed shell -filer=localhost:8888")
                val output = result.stdout + result.stderr
                if ("created bucket" in output || "already exist" in output) break
                check(System.nanoTime() < deadline) { "SeaweedFS made no bucket: ${result.stdout} ${result.stderr}" }
                Thread.sleep(1000)
            }
            S3Config(
                endpoint = "http://${container.host}:${container.getMappedPort(8333)}",
                region = "us-east-1",
                bucket = "kpui",
                accessKey = ACCESS,
                secretKey = SECRET,
                prefix = "test/",
            )
        }
    }
}
