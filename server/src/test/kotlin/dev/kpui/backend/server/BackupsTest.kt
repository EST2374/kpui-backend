package dev.kpui.backend.server

import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.DatabaseConfig
import dev.kpui.backend.testing.Contract
import dev.kpui.backend.testing.TestClock
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The backups the server makes of itself. Always on SQLite: PostgreSQL has pg_dump. */
class BackupsTest {
    private val clock = TestClock()
    private val data: Path = Files.createTempDirectory("kpui-data")
    private val dir: Path = data.resolve("backups")

    private fun open(file: Path) = Database.connect(DatabaseConfig("jdbc:sqlite:$file")).also { it.migrate() }

    private fun backupsTest(block: suspend (Services, Backups) -> Unit) {
        open(data.resolve("kpui.db")).use { db ->
            val backups = Backups(db, dir, data, clock)
            runBlocking { block(Services(db, clock, Passwords.forTests(), liveView = true, backups = backups), backups) }
        }
    }

    private fun blob(name: String): Path = data.resolve("blobs/space/ab/$name").also {
        Files.createDirectories(it.parent)
        it.writeText(name)
    }

    private fun names() = Files.list(dir).use { files -> files.map { it.name }.sorted().toList() }

    @Test
    fun aBackupHoldsTheDatabaseTheFilesAndTheCertificate() = backupsTest { services, backups ->
        services.auth.createAccount("alice", "Alice", "alice-password", "admin")
        val photo = blob("photo")
        data.resolve("home-network.p12").writeText("certificate")
        val backup = backups.make()
        assertEquals("2026-01-15T100000Z", backup.name)
        services.auth.createAccount("bob", "Bob", "bob-password", "member")
        open(backup.resolve("kpui.db")).use { copy ->
            val auth = Services(copy, clock, Passwords.forTests()).auth
            assertEquals("Alice", auth.findAccount("alice")?.displayName)
            assertNull(auth.findAccount("bob"))
        }
        assertEquals("photo", backup.resolve("blobs/space/ab/photo").readText())
        assertTrue(Files.isSameFile(photo, backup.resolve("blobs/space/ab/photo")), "no second copy of the bytes")
        assertEquals("certificate", backup.resolve("home-network.p12").readText())
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(backup)))
        // Deleted on the server, it is still in the backup.
        Files.delete(photo)
        assertEquals("photo", backup.resolve("blobs/space/ab/photo").readText())
    }

    @Test
    fun aBackupSharesTheFilesOfTheOneBefore() = backupsTest { _, backups ->
        val photo = blob("photo")
        val first = backups.make()
        // As on another disk, where the store's own file cannot be linked.
        Files.delete(photo)
        blob("photo")
        clock.advance(Duration.ofDays(1))
        val second = backups.make()
        assertTrue(Files.isSameFile(first.resolve("blobs/space/ab/photo"), second.resolve("blobs/space/ab/photo")))
    }

    @Test
    fun oneADayAndOldOnesGo() = backupsTest { _, backups ->
        assertTrue(backups.isDue())
        backups.make()
        backups.make()
        assertEquals(2, names().size, "all of the last two days stay")
        assertFalse(backups.isDue())
        clock.advance(Duration.ofHours(23))
        assertFalse(backups.isDue())
        clock.advance(Duration.ofMinutes(61))
        assertTrue(backups.isDue())
        // Something else in the folder is nobody's business, but what a killed run left goes.
        dir.resolve("notes.txt").writeText("mine")
        Files.createDirectories(dir.resolve("2026-01-14T100000Z.partial"))
        repeat(60) {
            backups.make()
            clock.advance(Duration.ofDays(1))
        }
        val times = names().mapNotNull(Backups::timeOf)
        assertEquals(Backups.KEEP_DAYS + Backups.KEEP_WEEKS, times.size, "of older days the last one, and one a week")
        assertTrue(times.first() > clock.instant().minus(Duration.ofDays(31)), "the oldest is of ${times.first()}")
        assertTrue(dir.resolve("notes.txt").exists())
        assertFalse(dir.resolve("2026-01-14T100000Z.partial").exists())
    }

    @Test
    fun aComputerThatIsRarelyOnKeepsItsLastBackups() {
        // Once a month: a day each, however long ago.
        val times = (0L until 12).map { Instant.parse("2026-01-15T10:00:00Z").plus(Duration.ofDays(30 * it)) }
        assertEquals(times.takeLast(Backups.KEEP_DAYS + Backups.KEEP_WEEKS).toSet(), Backups.kept(times, times.last()))
        assertEquals(emptySet(), Backups.kept(emptyList(), clock.instant()))
    }

    @Test
    fun anAdminSeesWhenTheLastOneWasAndThatOneFailed() = backupsTest { services, backups ->
        testApplication {
            application { kpuiModule(services) }
            services.auth.createAccount("alice", "Alice", "alice-password", "admin")
            val session = services.auth.login("alice", "alice-password", DeviceInfo("Laptop", "linux"))
            suspend fun status(): ServerStatus {
                val text = client.get("/api/v1/server/status") { bearerAuth(session.accessToken) }.bodyAsText()
                assertEquals(emptyList(), Contract.problemsWithSchema("ServerStatus", text))
                return KpuiJson.decodeFromString(ServerStatus.serializer(), text)
            }
            assertEquals(BackupsStatus(null, 0, false), status().backups)
            backups.make()
            assertEquals(BackupsStatus("2026-01-15T10:00:00Z", 1, false), status().backups)
            // The disk is gone: a file stands where the folder was.
            dir.toFile().deleteRecursively()
            dir.writeText("")
            assertFailsWith<Exception> { backups.make() }
            assertEquals(BackupsStatus(null, 0, true), status().backups)
        }
    }

    @Test
    fun anAdminAsksForOne() = backupsTest { services, backups ->
        testApplication {
            application { kpuiModule(services) }
            services.auth.createAccount("alice", "Alice", "alice-password", "admin")
            services.auth.createAccount("bob", "Bob", "bob-password", "member")
            val alice = services.auth.login("alice", "alice-password", DeviceInfo("Laptop", "linux"))
            val bob = services.auth.login("bob", "bob-password", DeviceInfo("Phone", "android"))
            suspend fun ask(token: String) = client.post("/api/v1/server/backups") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, ask(bob.accessToken).status)
            assertFalse(dir.exists())
            val made = ask(alice.accessToken)
            assertEquals(HttpStatusCode.Created, made.status)
            val text = made.bodyAsText()
            assertEquals(emptyList(), Contract.problemsWithSchema("BackupsStatus", text))
            assertEquals(BackupsStatus("2026-01-15T10:00:00Z", 1, false), KpuiJson.decodeFromString(BackupsStatus.serializer(), text))
            assertEquals(listOf("2026-01-15T100000Z"), names())
            assertFalse(backups.isDue(), "it counts as the day's backup")

            // The disk is gone: a file stands where the folder was.
            dir.toFile().deleteRecursively()
            dir.writeText("")
            val failed = ask(alice.accessToken)
            assertEquals(HttpStatusCode.InternalServerError, failed.status)
            assertTrue(ServerCodes.BACKUP_FAILED in failed.bodyAsText())
            assertTrue(backups.status().failed)
        }
    }

    @Test
    fun aServerThatMakesNoneSaysSo() = runBlocking {
        open(data.resolve("kpui.db")).use { db ->
            val services = Services(db, clock, Passwords.forTests(), liveView = true)
            testApplication {
                application { kpuiModule(services) }
                services.auth.createAccount("alice", "Alice", "alice-password", "admin")
                val alice = services.auth.login("alice", "alice-password", DeviceInfo("Laptop", "linux"))
                assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/server/backups") { bearerAuth(alice.accessToken) }.status)
            }
        }
    }

    @Test
    fun backupsAreForSqliteWithItsFilesBesideIt() {
        fun folder(vararg settings: Pair<String, String>) = ServerConfig.load(CommandLine(), mapOf("KPUI_DATA_DIR" to "/data", *settings)).backupsDir
        assertNull(folder())
        assertEquals(Path.of("/data/backups"), folder("KPUI_BACKUPS" to "true"))
        assertEquals(Path.of("/stick"), folder("KPUI_BACKUPS" to "true", "KPUI_BACKUPS_DIR" to "/stick"))
        assertFailsWith<IllegalArgumentException> { folder("KPUI_BACKUPS" to "true", "KPUI_DB_URL" to "jdbc:postgresql://db/kpui") }
        val s3 = arrayOf("KPUI_BLOBS_STORE" to "s3", "KPUI_S3_ENDPOINT" to "https://s3.example", "KPUI_S3_BUCKET" to "kpui")
        assertFailsWith<IllegalArgumentException> { folder("KPUI_BACKUPS" to "true", *s3) }
    }
}
