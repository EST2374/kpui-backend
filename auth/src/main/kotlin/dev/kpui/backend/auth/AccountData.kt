package dev.kpui.backend.auth

import java.time.Instant
import java.util.UUID

/**
 * What a feature module keeps about accounts in tables of its own (push endpoints, passkeys),
 * as the privacy module needs it (docs/PRIVACY.md, rule 6): its files of the export and what
 * the retention job removes. Feature modules do not depend on each other, so each hands its
 * part to `privacy` through this interface, and `server` wires them together.
 *
 * Erasure needs no method for the database: such tables refer to `accounts` or `sessions` with
 * `ON DELETE CASCADE`, so their rows go in the transaction that deletes the account.
 * [accountErased] is for a module that keeps something about accounts elsewhere.
 */
public interface AccountData {
    /**
     * The files this module adds to the export of [accountId], by name (`push-subscriptions.json`),
     * each as JSON text. Empty when it stores nothing for the account.
     */
    public suspend fun exportFiles(accountId: UUID): Map<String, String>

    /**
     * Removes what the module no longer needs; rows that are merely expired are kept until
     * [expiredBefore] (the retention setting `expired`). Returns how many rows went.
     */
    public suspend fun purge(expiredBefore: Instant): Int

    /**
     * An account was just erased and the transaction is committed. For a module that has
     * something to erase outside the database; it must be able to find out by itself what,
     * since this call is lost when the server stops at that moment.
     */
    public fun accountErased() {}
}
