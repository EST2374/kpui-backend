package dev.kpui.backend.privacy

import dev.kpui.backend.auth.Auth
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
)

/** What one run of the retention job removed. */
public data class RetentionResult(val tombstones: Int, val mutationResults: Int, val expired: Int)

/** The retention job: [runOnce] removes what [config] no longer allows; [start] runs it daily. */
public class Retention(
    private val auth: Auth,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
    private val config: RetentionConfig = RetentionConfig(),
) {
    private val log = LoggerFactory.getLogger(Retention::class.java)

    /** Removes everything past its retention now. */
    public suspend fun runOnce(): RetentionResult {
        val now = clock.instant()
        return RetentionResult(
            tombstones = sync.purgeTombstones(now.minus(config.tombstones)),
            mutationResults = sync.forgetMutationResults(now.minus(config.mutationResults)),
            expired = auth.purgeExpired(now.minus(config.expired)),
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
                    .log("retention")
            } catch (e: Exception) {
                log.error("Retention failed; retrying at the next run", e)
            }
            delay(every.toMillis())
        }
    }
}
