package dev.kpui.backend.privacy

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.Auth
import dev.kpui.backend.blobs.Blobs
import dev.kpui.backend.sync.Spaces
import dev.kpui.backend.sync.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/** How long the server keeps what it no longer needs (docs/PRIVACY.md, rule 7). */
public data class RetentionConfig(
    /** Tombstones, after which devices that were offline longer get a full resync. */
    val tombstones: Duration = SyncEngine.TOMBSTONE_RETENTION,
    /** Remembered mutation results, after which a retry is applied as a new change. */
    val mutationResults: Duration = SyncEngine.MUTATION_RESULT_RETENTION,
    /** Revoked or expired sessions and expired or used invites, after their end. */
    val expired: Duration = Duration.ofDays(30),
    /** Blobs no entity refers to, after which they are deleted (the grace period of B6). */
    val unreferencedBlobs: Duration = Duration.ofDays(7),
)

/** What one run of the retention job removed. */
public data class RetentionResult(
    val tombstones: Int,
    val mutationResults: Int,
    val expired: Int,
    val blobs: Int = 0,
    val uploads: Int = 0,
    /** Deleted spaces whose files were still in the blob store. */
    val erasedSpaces: Int = 0,
)

/** The retention job: [runOnce] removes what [config] no longer allows; [start] runs it daily. */
public class Retention(
    private val auth: Auth,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
    private val config: RetentionConfig = RetentionConfig(),
    /** The blobs, whose unreferenced blobs and stale uploads go too; null without a blob store. */
    private val blobs: Blobs? = null,
    /** Shared spaces, whose expired invitations go with the other expired invites. */
    private val spaces: Spaces? = null,
    /** The feature modules with tables of their own; what they no longer need counts as expired. */
    private val parts: List<AccountData> = emptyList(),
) {
    private val log = LoggerFactory.getLogger(Retention::class.java)

    /** Removes everything past its retention now. */
    public suspend fun runOnce(): RetentionResult {
        val now = clock.instant()
        return RetentionResult(
            tombstones = sync.purgeTombstones(now.minus(config.tombstones)),
            mutationResults = sync.forgetMutationResults(now.minus(config.mutationResults)),
            // The modules first: they tell by its session that a row is over, and the next line deletes sessions.
            expired = parts.sumOf { it.purge(now.minus(config.expired)) } +
                auth.purgeExpired(now.minus(config.expired)) + (spaces?.purgeExpiredInvitations(now.minus(config.expired)) ?: 0),
            // Before the other blobs: what a person asked to have erased comes first.
            erasedSpaces = blobs?.forgetErased() ?: 0,
            blobs = blobs?.collect(now.minus(config.unreferencedBlobs)) ?: 0,
            uploads = blobs?.expireUploads(now) ?: 0,
        )
    }

    /** Runs [runOnce] at once and then every [every] in [scope]; a failure is logged and retried next time. */
    public fun start(scope: CoroutineScope, every: Duration = Duration.ofDays(1)): Job = scope.launch {
        while (isActive) {
            try {
                val result = runOnce()
                log.atInfo()
                    .addKeyValue("tombstones", result.tombstones)
                    .addKeyValue("mutation_results", result.mutationResults)
                    .addKeyValue("expired", result.expired)
                    .addKeyValue("blobs", result.blobs)
                    .addKeyValue("uploads", result.uploads)
                    .addKeyValue("erased_spaces", result.erasedSpaces)
                    .log("retention")
            } catch (e: Exception) {
                log.error("Retention failed; retrying at the next run", e)
            }
            delay(every.toMillis())
        }
    }
}
