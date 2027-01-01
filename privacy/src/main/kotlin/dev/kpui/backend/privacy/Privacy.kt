package dev.kpui.backend.privacy

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.AccountExport
import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.blobs.BlobInfo
import dev.kpui.backend.blobs.Blobs
import dev.kpui.backend.blobs.ExportedUpload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.kpui.backend.db.Database
import dev.kpui.backend.sync.Entity
import dev.kpui.backend.sync.ExportedSpace
import dev.kpui.backend.sync.RememberedResult
import dev.kpui.backend.sync.SpaceInvitation
import dev.kpui.backend.sync.Spaces
import dev.kpui.backend.sync.SyncEngine
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.slf4j.LoggerFactory
import java.io.OutputStream
import java.nio.file.NoSuchFileException
import java.time.Clock
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The rights of the data subject (docs/PRIVACY.md, rule 6): the export of everything stored for
 * an account (GDPR Art. 15 and 20) and its erasure (Art. 17). Every module that stores data
 * about an account adds it to both here, in the pull request that adds the data.
 */
public class Privacy(
    private val db: Database,
    private val auth: Auth,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
    /** The blobs of the account's spaces; null without a blob store. */
    private val blobs: Blobs? = null,
    /** Shared spaces, for the invitations the account made; null where there are none. */
    private val spaces: Spaces? = null,
    /** What the feature modules keep about accounts in tables of their own (push endpoints). */
    private val parts: List<AccountData> = emptyList(),
) {
    private val log = LoggerFactory.getLogger(Privacy::class.java)

    /**
     * Writes the export of [principal]'s account to [out] as a ZIP: `account.json` (the account,
     * its devices, the invites it made), `spaces.json`, one `entities/<space id>.json` per space
     * with every entity in it (tombstones included) and its blobs under `blobs/`, `uploads.json`,
     * `mutation-results.json`, the files of the feature modules, and a README.
     */
    public suspend fun export(principal: Principal, out: OutputStream) {
        val zip = ZipOutputStream(out)
        zip.entry("README.txt") { it.write(README.format(clock.instant().toString()).toByteArray()) }
        val account = auth.exportData(principal)
        zip.entry("account.json") { it.write(json.encodeToString(AccountExport.serializer(), account).toByteArray()) }
        val spaces = sync.spacesOf(principal.accountId)
        zip.entry("spaces.json") { it.write(json.encodeToString(ListSerializer(ExportedSpace.serializer()), spaces).toByteArray()) }
        this.spaces?.invitationsBy(principal.accountId)?.takeIf { it.isNotEmpty() }?.let { invitations ->
            zip.entry("space-invitations.json") { it.write(json.encodeToString(ListSerializer(SpaceInvitation.serializer()), invitations).toByteArray()) }
        }
        for (space in spaces) {
            // Written as a JSON array entity by entity, so that a large space is never in memory whole.
            zip.putNextEntry(ZipEntry("entities/${space.id}.json"))
            zip.write("[".toByteArray())
            var first = true
            sync.forEachEntity(space.id) { entity ->
                if (!first) zip.write(",\n".toByteArray())
                first = false
                zip.write(json.encodeToString(Entity.serializer(), entity).toByteArray())
            }
            zip.write("]\n".toByteArray())
            zip.closeEntry()
            exportBlobs(space.id, zip)
        }
        blobs?.uploadsOf(principal)?.takeIf { it.isNotEmpty() }?.let { uploads ->
            zip.entry("uploads.json") { it.write(json.encodeToString(ListSerializer(ExportedUpload.serializer()), uploads).toByteArray()) }
        }
        val results = sync.mutationResultsOf(principal.accountId)
        zip.entry("mutation-results.json") { it.write(json.encodeToString(ListSerializer(RememberedResult.serializer()), results).toByteArray()) }
        for (part in parts) {
            for ((name, text) in part.exportFiles(principal.accountId)) zip.entry(name) { it.write(text.toByteArray()) }
        }
        zip.finish()
        zip.flush()
    }

    /**
     * Erases [principal]'s account after checking its [password] again: the spaces where it was
     * the only member with all their entities, the account, its sessions and memberships, at
     * once and without tombstones. Its devices are signed out by that.
     */
    public suspend fun erase(principal: Principal, password: String) {
        if (!auth.checkPassword(principal, password)) {
            throw Auth.passwordMismatch()
        }
        val erased = db.write { connection ->
            sync.eraseSpacesOf(connection, principal.accountId).also {
                auth.deleteAccount(connection, principal.accountId)
            }
        }
        // The bytes are outside the database, so they go once its rows are gone for good. If the
        // store does not answer now, the retention job deletes them by the note the rows left.
        blobs?.forgetSpaces(erased)
        parts.forEach { it.accountErased() }
    }

    /**
     * Every blob's bytes as `blobs/<space>/<sha256>`, and `blobs/<space>.json` (what the space
     * holds). One whose bytes are gone from the store is listed as missing: the person gets
     * everything else, instead of no export at all.
     */
    private suspend fun exportBlobs(spaceId: String, zip: ZipOutputStream) {
        val list = blobs?.blobsOf(spaceId)?.takeIf { it.isNotEmpty() } ?: return
        val listed = list.map { blob ->
            val bytes = try {
                blobs.open(spaceId, blob.sha256, 0, blob.size)
            } catch (_: NoSuchFileException) {
                return@map blob.copy(missing = true)
            }
            zip.putNextEntry(ZipEntry("blobs/$spaceId/${blob.sha256}"))
            bytes.use { input -> withContext(Dispatchers.IO) { input.copyTo(zip) } }
            zip.closeEntry()
            blob
        }
        val missing = listed.count { it.missing }
        if (missing > 0) log.atWarn().addKeyValue("missing", missing).log("The blob store lacks files that the database lists")
        zip.entry("blobs/$spaceId.json") { it.write(json.encodeToString(ListSerializer(BlobInfo.serializer()), listed).toByteArray()) }
    }

    private inline fun ZipOutputStream.entry(name: String, write: (ZipOutputStream) -> Unit) {
        putNextEntry(ZipEntry(name))
        write(this)
        closeEntry()
    }

    private companion object {
        @OptIn(ExperimentalSerializationApi::class)
        val json = Json {
            namingStrategy = JsonNamingStrategy.SnakeCase
            explicitNulls = false
            prettyPrint = true
        }

        val README = """
            Everything kpui-backend stores for your account, exported at %s.

            account.json           your account, your devices (signed-out ones too, while the server
                                   keeps them), API tokens, passkeys and authenticator app, and the
                                   invites you made
            spaces.json            the spaces you belong to, with your role in each and since when
            space-invitations.json the open invitations to shared spaces you made (without their
                                   secret tokens), if there are any
            entities/<space>.json  every item in each space as the apps sync it: notes, tasks,
                                   contacts (each as a vCard) and more, with deleted items as
                                   tombstones ("deleted": true)
            mutation-results.json  the answers the server remembers to your devices' recent changes,
                                   so that a change sent twice is applied once
            uploads.json           files you began to upload that are not complete yet, without the
                                   part that arrived, if there are any
            blobs/<space>.json     the files and photos stored in each space, by SHA-256 and size;
                                   "missing": true says that the server has lost the file itself
            blobs/<space>/<sha256> each of them, byte for byte as uploaded (encrypted ones stay
                                   encrypted); the items in entities/ name them in "blob_refs"
            push-subscriptions.json where the server sends push messages for your devices, if any
                                   registered an endpoint (without the encryption keys, which
                                   only that device can use)
            encryption-keys.json   the public keys of your devices and of your recovery key, the
                                   encrypted space keys made for them and the signatures over them,
                                   if you use end-to-end encryption
            dav-addresses.json     the addresses of your contacts and calendar items for other apps
                                   (CardDAV and CalDAV), if there are any
            dav-removed.json       the addresses that contacts and calendar items you deleted had for other apps, while
                                   the server still tells those apps that they are gone
            chat.json              your Matrix id, if you ever opened the chat. Your messages are
                                   not here: the homeserver has them encrypted, and only your
                                   devices can read them

            Not included: your password and the tokens and codes of your devices, invites and
            invitations. The server keeps only hashes of them, which are useless outside it. Nor
            the secret of your authenticator app and the keys of your passkeys, which nobody
            should have twice, and nor who else is in your shared spaces, which is about them.
        """.trimIndent() + "\n"
    }
}
