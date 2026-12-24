package dev.kpui.backend.server

import dev.kpui.backend.db.Database
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.util.Comparator
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.streams.asSequence

/** `BackupsStatus`: when the server last backed itself up, and whether the last try worked. */
@Serializable
public data class BackupsStatus(
    /** Absent before the first one. */
    val lastAt: String? = null,
    val kept: Int,
    val failed: Boolean,
)

/**
 * The backups that a server on SQLite makes of itself, for whoever runs one without a cron job:
 * one a day, or as soon as it runs again, each in a folder of [dir] that is named by its time and
 * holds the database (`kpui.db`), the files and photos (`blobs`) and the certificate for the own
 * network. All of the last two days stay, of the last [KEEP_DAYS] days with a backup each day's
 * last one, and of the [KEEP_WEEKS] weeks before them each week's.
 *
 * Files and photos never change once they are stored, so a backup shares those that the one before
 * has (hard links) and takes space only for what is new. Beside the data the backups help against
 * mistakes and a failed update, not against a broken disk: for that [dir] is on another one.
 */
public class Backups(
    private val db: Database,
    /** Where the backups are kept. */
    public val dir: Path,
    /** The data directory, whose `blobs` and certificate are backed up with the database. */
    private val dataDir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(Backups::class.java)
    private val making = Mutex()

    @Volatile
    private var failed = false

    /** Backs up now, removes the backups that are no longer kept, and answers with the new one's folder. */
    public suspend fun make(): Path = making.withLock {
        withContext(Dispatchers.IO) {
            try {
                createPrivate(dir)
                // Two within a second (one before an update and one asked for): the later one's name moves on.
                var now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
                while (dir.resolve(nameOf(now)).exists()) now = now.plusSeconds(1)
                val before = all().lastOrNull()?.second
                val target = dir.resolve(nameOf(now))
                // Under another name until it is whole: what breaks off is never taken for a backup.
                val partial = dir.resolve(target.name + PARTIAL)
                deleteTree(partial)
                createPrivate(partial)
                // First the database. A file it names is deleted a week after nothing refers to it
                // any more, so those copied afterwards are all there.
                db.copyTo(partial.resolve("kpui.db"))
                copyFiles(dataDir.resolve("blobs"), partial.resolve("blobs"), before?.resolve("blobs"))
                val certificate = dataDir.resolve(HOME_NETWORK)
                if (certificate.exists()) Files.copy(certificate, partial.resolve(HOME_NETWORK), StandardCopyOption.COPY_ATTRIBUTES)
                Files.move(partial, target)
                removeOld(now)
                failed = false
                target
            } catch (e: Exception) {
                if (e !is CancellationException) failed = true
                throw e
            }
        }
    }

    /** What an admin sees of them. */
    internal suspend fun status(): BackupsStatus = withContext(Dispatchers.IO) {
        val all = runCatching { all() }.getOrDefault(emptyList())
        BackupsStatus(lastAt = all.lastOrNull()?.first?.toString(), kept = all.size, failed = failed)
    }

    /**
     * Backs up in [scope] whenever the last backup is a day old, also one that an earlier run made. It looks
     * [every] now and then instead of waiting for the day to pass, which a computer that sleeps
     * meanwhile would count wrongly. A failure is logged and tried again at the next look.
     */
    public fun start(scope: CoroutineScope, every: Duration = Duration.ofMinutes(30)): Job = scope.launch {
        while (isActive) {
            try {
                if (isDue()) log.atInfo().addKeyValue("backup", make().name).log("backup")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Backing up failed; trying again later", e)
            }
            delay(every.toMillis())
        }
    }

    /** Whether the last backup is a day old, or there is none. One from the future (a clock set back) counts for nothing. */
    internal suspend fun isDue(): Boolean = withContext(Dispatchers.IO) {
        val now = clock.instant()
        // A minute, as names move on by seconds.
        all().none { (at, _) -> at < now.plusSeconds(60) && at > now.minus(PERIOD) }
    }

    /** The backups there are, the oldest first. */
    private fun all(): List<Pair<Instant, Path>> {
        if (!dir.isDirectory()) return emptyList()
        return Files.list(dir).use { files -> files.asSequence().mapNotNull { path -> timeOf(path.name)?.let { it to path } }.toList() }.sortedBy { it.first }
    }

    private fun removeOld(now: Instant) {
        val all = all()
        val keep = kept(all.map { it.first }, now)
        for ((at, path) in all) if (at !in keep) deleteTree(path)
        // What a run that was killed left behind; a younger one may be another process's at work.
        Files.list(dir).use { files ->
            files.asSequence().filter { it.name.endsWith(PARTIAL) }
                .filter { path -> timeOf(path.name.removeSuffix(PARTIAL))?.let { it < now.minus(PERIOD) } == true }.toList()
        }.forEach(::deleteTree)
    }

    /**
     * The files of [from] in [to]: linked to the copy that [before], the last backup, has of them,
     * or else to the file itself, or copied where the file system has no links or it is another disk.
     */
    private fun copyFiles(from: Path, to: Path, before: Path?) {
        if (!from.isDirectory()) return
        val files = Files.walk(from).use { paths -> paths.asSequence().filter { Files.isRegularFile(it) && !it.name.endsWith(PARTIAL) }.map(from::relativize).toList() }
        for (file in files) {
            val target = to.resolve(file)
            Files.createDirectories(target.parent)
            if (before != null && link(before.resolve(file), target)) continue
            val source = from.resolve(file)
            try {
                if (!link(source, target)) Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
            } catch (_: NoSuchFileException) {
                // Deleted since the list was made, so nothing in the database names it.
            }
        }
    }

    private fun link(file: Path, target: Path): Boolean = try {
        Files.createLink(target, file)
        true
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }

    /** Creates [path] so that only the server's own user reads what is in it. */
    private fun createPrivate(path: Path) {
        if (path.isDirectory()) return
        if ("posix" !in path.fileSystem.supportedFileAttributeViews()) {
            Files.createDirectories(path)
            return
        }
        Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    }

    private fun deleteTree(path: Path) {
        if (!path.exists()) return
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }

    public companion object {
        /** On how many days with a backup the last of each day is kept. */
        internal const val KEEP_DAYS: Int = 7

        /** Of how many weeks before those the last of each week is kept: no backup outlives 30 days by much (docs/PRIVACY.md, rule 7). */
        internal const val KEEP_WEEKS: Int = 3

        /** The file with [HomeNetwork]'s certificate in the data directory. */
        internal const val HOME_NETWORK: String = "home-network.p12"

        private val KEEP_ALL = Duration.ofDays(2)
        private const val PARTIAL = ".partial"
        private val PERIOD = Duration.ofDays(1)

        // No colons, which not every file system takes (a USB stick's); sorted by name they are sorted by time.
        private val NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmmss'Z'")

        internal fun nameOf(at: Instant): String = NAME.format(at.atOffset(ZoneOffset.UTC))

        /** When the backup [name] was made, or null if it is something else: nothing else in the folder is touched. */
        internal fun timeOf(name: String): Instant? = try {
            LocalDateTime.parse(name, NAME).toInstant(ZoneOffset.UTC)
        } catch (_: DateTimeParseException) {
            null
        }

        /** Which of the backups made at [times] are kept [now]. */
        internal fun kept(times: List<Instant>, now: Instant): Set<Instant> {
            fun day(at: Instant) = at.atOffset(ZoneOffset.UTC).toLocalDate()
            // The last of each day, the newest first.
            val daily = times.sortedDescending().distinctBy(::day)
            val weekly = daily.drop(KEEP_DAYS).distinctBy { day(it).get(IsoFields.WEEK_BASED_YEAR) to day(it).get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) }
            // The morning's backup is the way back from the afternoon's mistake, also when one was
            // made after it: before an update, or by a restore of what it replaced.
            val fresh = times.filter { it > now.minus(KEEP_ALL) }
            return (fresh + daily.take(KEEP_DAYS) + weekly.take(KEEP_WEEKS)).toSet()
        }
    }
}
