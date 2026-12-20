package dev.kpui.backend.auth

import java.time.Instant
import java.util.UUID

/**
 * What a feature module keeps about accounts in tables of its own (push endpoints, passkeys),
 * as the privacy module needs it (docs/PRIVACY.md, rule 6): its files of the export and what
 * the retention job removes. Feature modules do not depend on each other, so each hands its
 * part to `privacy` through this interface, and `server` wires them together.
 *
 * Erasure needs no method: such tables refer to `accounts` or `sessions` with
 * `ON DELETE CASCADE`, so their rows go in the transaction that deletes the account.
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
}
