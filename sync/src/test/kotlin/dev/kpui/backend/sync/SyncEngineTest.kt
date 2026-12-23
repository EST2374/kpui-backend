package dev.kpui.backend.sync

import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.ServerState
import dev.kpui.backend.db.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncEngineTest {
    private suspend fun SyncFixture.pullAll(device: SyncFixture.Device, token: String? = null, only: List<String>? = null): ChangeBatch =
        engine.pull(device.principal, token, only, 1000)

    @Test
    fun aPushedEntityReachesTheOtherDevice() = SyncFixture.run {
        val laptop = device(name = "Laptop")
        val phone = device(name = "Phone")
        val id = newId()
        val result = engine.push(laptop.principal, listOf(put(laptop.space, id, text("hello")))).results.single()
        assertEquals(MutationResult.APPLIED, result.status)
        assertEquals(1, result.rev)

        val first = pullAll(phone)
        assertFalse(first.reset)
        assertFalse(first.hasMore)
        val entity = first.changes.single()
        assertEquals(id, entity.id)
        assertEquals(text("hello"), entity.payload)
        assertEquals("json", entity.payloadFormat)
        assertEquals(laptop.principal.sessionId.toString(), entity.updatedByDevice)

        assertTrue(pullAll(phone, first.token).changes.isEmpty(), "nothing new since the token")
    }

    @Test
    fun aPullHasTheLatestStateOnceInSequenceOrder() = SyncFixture.run {
        val device = device()
        val (a, b) = newId() to newId()
        engine.push(device.principal, listOf(put(device.space, a, text("a1")), put(device.space, b, text("b1"))))
        val token = pullAll(device).token
        engine.push(device.principal, listOf(put(device.space, a, text("a2"), base = 1)))
        engine.push(device.principal, listOf(put(device.space, b, text("b2"), base = 2)))
        engine.push(device.principal, listOf(put(device.space, a, text("a3"), base = 3)))
        val changes = pullAll(device, token).changes
        assertEquals(listOf(b to 4L, a to 5L), changes.map { it.id to it.rev })
        assertEquals(text("a3"), changes.last().payload)
    }

    @Test
    fun aStaleBaseIsAConflictWithTheServersVersion() = SyncFixture.run {
        val laptop = device(name = "Laptop")
        val phone = device(name = "Phone")
        val id = newId()
        engine.push(laptop.principal, listOf(put(laptop.space, id, text("v1"))))
        engine.push(laptop.principal, listOf(put(laptop.space, id, text("v2 laptop"), base = 1)))

        val conflict = engine.push(phone.principal, listOf(put(phone.space, id, text("v2 phone"), base = 1))).results.single()
        assertEquals(MutationResult.CONFLICT, conflict.status)
        assertEquals(text("v2 laptop"), assertNotNull(conflict.current).payload)
        assertEquals(2, conflict.current.rev)

        val merged = engine.push(phone.principal, listOf(put(phone.space, id, text("merged"), base = 2))).results.single()
        assertEquals(MutationResult.APPLIED, merged.status)
        assertEquals(3, merged.rev)
    }

    @Test
    fun aNewEntityWhoseIdExistsIsAConflict() = SyncFixture.run {
        val device = device()
        val id = newId()
        engine.push(device.principal, listOf(put(device.space, id)))
        assertEquals(MutationResult.CONFLICT, engine.push(device.principal, listOf(put(device.space, id))).results.single().status)
    }

    @Test
    fun ofTwoPushesAtTheSameMomentOneIsAConflict() = SyncFixture.run {
        val devices = (1..6).map { device(name = "Device $it") }
        val id = newId()
        for (base in listOf<Long?>(null, 1, 2)) {
            val statuses = coroutineScope {
                devices.map { device ->
                    async { engine.push(device.principal, listOf(put(device.space, id, text(device.principal.sessionId.toString()), base = base))).results.single().status }
                }.awaitAll()
            }
            assertEquals(1, statuses.count { it == MutationResult.APPLIED }, "on base $base: $statuses")
            assertEquals(5, statuses.count { it == MutationResult.CONFLICT }, "on base $base: $statuses")
        }
        assertEquals(3, pullAll(devices.first()).changes.single().rev)
    }

    @Test
    fun aMutationSentTwiceAtTheSameMomentIsAppliedOnce() = SyncFixture.run {
        val device = device()
        val mutation = put(device.space, newId())
        val results = coroutineScope { (1..6).map { async { engine.push(device.principal, listOf(mutation)).results.single() } }.awaitAll() }
        assertEquals(setOf(1L), results.map { it.rev }.toSet())
    }

    @Test
    fun aStarBaseWinsOverWhateverIsThere() = SyncFixture.run {
        val device = device()
        val id = newId()
        engine.push(device.principal, listOf(put(device.space, id, text("v1"))))
        val forced = put(device.space, id, text("forced")).copy(baseRev = JsonPrimitive("*"))
        assertEquals(MutationResult.APPLIED, engine.push(device.principal, listOf(forced)).results.single().status)
        assertEquals(text("forced"), pullAll(device).changes.single().payload)
    }

    @Test
    fun aRetryReturnsTheFirstResultWithoutApplyingTwice() = SyncFixture.run {
        val device = device()
        val id = newId()
        val mutation = put(device.space, id, text("once"))
        val first = engine.push(device.principal, listOf(mutation)).results.single()
        val retry = engine.push(device.principal, listOf(mutation)).results.single()
        assertEquals(first, retry)
        val next = engine.push(device.principal, listOf(put(device.space, newId()))).results.single()
        assertEquals(2, next.rev, "the retry took no revision")
    }

    @Test
    fun aRejectedMutationIsRememberedToo() = SyncFixture.run {
        val device = device()
        val mutation = put(device.space, newId(), text("x".repeat(300)))
        val first = engine.push(device.principal, listOf(mutation)).results.single()
        assertEquals(MutationResult.REJECTED, first.status)
        assertEquals(SyncCodes.PAYLOAD_TOO_LARGE, first.problem!!.code)
        assertEquals(first, engine.push(device.principal, listOf(mutation)).results.single())
    }

    @Test
    fun aDeletionTravelsAsATombstone() = SyncFixture.run {
        val laptop = device(name = "Laptop")
        val phone = device(name = "Phone")
        val id = newId()
        engine.push(laptop.principal, listOf(put(laptop.space, id)))
        val token = pullAll(phone).token
        val deleted = engine.push(laptop.principal, listOf(delete(laptop.space, id, base = 1))).results.single()
        assertEquals(MutationResult.APPLIED, deleted.status)

        val tombstone = pullAll(phone, token).changes.single()
        assertTrue(tombstone.deleted)
        assertNull(tombstone.payload)
        assertTrue(pullAll(device(name = "New")).changes.isEmpty(), "a first sync has no tombstones")

        val again = engine.push(phone.principal, listOf(delete(phone.space, id, base = 1))).results.single()
        assertEquals(MutationResult.APPLIED, again.status, "deleting what is deleted is no conflict")
        assertEquals(2, again.rev)
    }

    @Test
    fun anEditAfterADeletionIsAConflictWithTheTombstone() = SyncFixture.run {
        val device = device()
        val id = newId()
        engine.push(device.principal, listOf(put(device.space, id)))
        engine.push(device.principal, listOf(delete(device.space, id, base = 1)))
        val edit = engine.push(device.principal, listOf(put(device.space, id, text("edited"), base = 1))).results.single()
        assertEquals(MutationResult.CONFLICT, edit.status)
        assertTrue(edit.current!!.deleted)
    }

    @Test
    fun purgedTombstonesResetOlderTokens() = SyncFixture.run {
        val device = device()
        val (kept, gone) = newId() to newId()
        engine.push(device.principal, listOf(put(device.space, kept), put(device.space, gone)))
        val old = pullAll(device).token
        engine.push(device.principal, listOf(delete(device.space, gone, base = 2)))
        val current = pullAll(device, old).token

        clock.advance(Duration.ofDays(181))
        assertEquals(1, engine.purgeTombstones(clock.instant().minus(SyncEngine.TOMBSTONE_RETENTION)))

        val reset = pullAll(device, old)
        assertTrue(reset.reset, "the old token would miss the deletion")
        assertEquals(listOf(kept), reset.changes.map { it.id })
        assertFalse(pullAll(device, current).reset, "a token that saw the deletion goes on")
    }

    @Test
    fun aRestoreResetsEveryToken() = SyncFixture.run {
        val device = device()
        engine.push(device.principal, listOf(put(device.space, newId())))
        val token = pullAll(device).token
        ServerState.renewEpoch(db)
        val batch = pullAll(device, token)
        assertTrue(batch.reset && batch.restored)
        assertEquals(1, batch.changes.size, "the reset is a full snapshot")
        assertFalse(pullAll(device, batch.token).let { it.reset || it.restored })
    }

    @Test
    fun aGarbledTokenResetsInsteadOfFailing() = SyncFixture.run {
        val device = device()
        assertTrue(pullAll(device, "not-a-token").let { it.reset && !it.restored })
    }

    @Test
    fun anotherAccountsSpaceIsNeitherReadNorWritten() = SyncFixture.run {
        val alice = device("alice")
        val bob = device("bob")
        engine.push(alice.principal, listOf(put(alice.space, newId())))
        val result = engine.push(bob.principal, listOf(put(alice.space, newId()))).results.single()
        assertEquals(MutationResult.REJECTED, result.status)
        assertEquals(SyncCodes.NO_ACCESS, result.problem!!.code)
        assertTrue(pullAll(bob).changes.isEmpty())
        assertEquals(listOf(bob.space), engine.spaces(bob.principal, null, 100).items.map { it.id })
    }

    @Test
    fun payloadsAreCheckedAgainstTheirCollection() = SyncFixture.run {
        val device = device()
        fun status(m: Mutation) = kotlinx.coroutines.runBlocking { engine.push(device.principal, listOf(m)).results.single() }

        val invalid = status(put(device.space, newId(), kotlinx.serialization.json.buildJsonObject { put("text", JsonPrimitive(3)) }))
        assertEquals(SyncCodes.PAYLOAD_INVALID, invalid.problem!!.code)
        assertEquals("text", invalid.problem.errors!!.single().field)

        assertEquals(SyncCodes.UNKNOWN_COLLECTION, status(put(device.space, newId(), collection = "nope")).problem!!.code)

        val encrypted = put(device.space, newId(), JsonPrimitive("c2VjcmV0")).copy(payloadFormat = "e2ee-v1", keyId = "k1")
        assertEquals(MutationResult.APPLIED, status(encrypted).status, "ciphertext is only checked for size")
        assertEquals(SyncCodes.PAYLOAD_INVALID, status(encrypted.copy(mutationId = newId(), id = newId(), keyId = null)).problem!!.code)

        val sameIdOtherCollection = put(device.space, encrypted.id, collection = "other_items").copy(baseRev = JsonPrimitive("*"))
        assertEquals(SyncCodes.PAYLOAD_INVALID, status(sameIdOtherCollection).problem!!.code)
    }

    @Test
    fun malformedMutationsFailTheWholePush() = SyncFixture.run {
        val device = device()
        val good = put(device.space, newId())
        val bad = put(device.space, "not-a-uuid").copy(op = "upsert")
        val failure = assertFailsWith<ProblemException> { engine.push(device.principal, listOf(good, bad)) }
        assertEquals(setOf("mutations[1].id", "mutations[1].op"), failure.problem.errors!!.map { it.field }.toSet())
        assertTrue(pullAll(device).changes.isEmpty(), "nothing was applied")
    }

    @Test
    fun pullsComeInPagesAcrossSpaces() = SyncFixture.run {
        val device = device()
        // A second space the account belongs to, as shared spaces (B7) will make them.
        val shared = newId()
        db.write {
            it.update("INSERT INTO spaces (id, kind, name, created_at) VALUES (?, 'shared', 'Family', 0)", shared)
            it.update("INSERT INTO space_members (space_id, account_id, role) VALUES (?, ?, 'editor')", shared, device.principal.accountId.toString())
        }
        val ids = (1..7).map { newId() }
        engine.push(device.principal, ids.take(4).map { put(device.space, it) })
        engine.push(device.principal, ids.drop(4).map { put(shared, it) })

        val seen = mutableListOf<String>()
        var token: String? = null
        var pages = 0
        do {
            val batch = engine.pull(device.principal, token, null, 3)
            assertTrue(batch.changes.size <= 3)
            seen += batch.changes.map { it.id }
            token = batch.token
            pages++
        } while (batch.hasMore)
        assertEquals(ids.toSet(), seen.toSet())
        assertEquals(7, seen.size, "nothing twice")
        assertTrue(pages >= 3)
        assertTrue(engine.pull(device.principal, token, null, 3).changes.isEmpty())
    }

    @Test
    fun aCollectionFilterLimitsThePullAndChangingItResets() = SyncFixture.run {
        val device = device()
        val item = newId()
        engine.push(device.principal, listOf(put(device.space, item), put(device.space, newId(), collection = "other_items")))
        val tests = pullAll(device, only = listOf("test_items"))
        assertEquals(listOf(item), tests.changes.map { it.id })
        val both = pullAll(device, tests.token, only = listOf("test_items", "other_items"))
        assertTrue(both.reset)
        assertEquals(2, both.changes.size)
        assertFailsWith<ProblemException> { pullAll(device, only = listOf("unknown")) }
    }

    @Test
    fun committedChangesAreAnnounced() = SyncFixture.run {
        val device = device()
        val events = mutableListOf<ChangeEvent>()
        kotlinx.coroutines.coroutineScope {
            val job = launch(kotlinx.coroutines.Dispatchers.Unconfined) { engine.changeEvents.collect { events += it } }
            engine.push(device.principal, listOf(put(device.space, newId()), put(device.space, newId(), text("x".repeat(500)))))
            job.cancel()
        }
        assertEquals(listOf(ChangeEvent(device.space, 1)), events, "one event per applied change, none for a rejection")
    }

    @Test
    fun oldMutationResultsAreForgotten() = SyncFixture.run {
        val device = device()
        engine.push(device.principal, listOf(put(device.space, newId())))
        clock.advance(Duration.ofDays(31))
        assertEquals(1, engine.forgetMutationResults(clock.instant().minus(SyncEngine.MUTATION_RESULT_RETENTION)))
        assertEquals(0, engine.forgetMutationResults(Instant.EPOCH))
    }

    @Test
    fun blobReferencesNeedStoredBlobsAndFollowTheEntity() = SyncFixture.run {
        val alice = device()
        val (a, b) = "a".repeat(64) to "b".repeat(64)
        storeBlob(alice.space, a)
        val id = newId()
        val first = put(alice.space, id).copy(blobRefs = listOf(a, b))
        val missing = engine.push(alice.principal, listOf(first)).results.single()
        assertEquals(MutationResult.REJECTED, missing.status)
        assertEquals(SyncCodes.BLOB_MISSING, missing.problem?.code)
        assertEquals(emptySet(), references(alice.space))

        storeBlob(alice.space, b)
        val applied = engine.push(alice.principal, listOf(first)).results.single()
        assertEquals(MutationResult.APPLIED, applied.status, "the same mutation applies once the blob is there")
        assertEquals(setOf(id to a, id to b), references(alice.space))
        assertEquals(listOf(a, b), engine.pull(alice.principal, null, null, 10).changes.single().blobRefs)

        val rev = engine.push(alice.principal, listOf(put(alice.space, id, base = applied.rev).copy(blobRefs = listOf(b)))).results.single().rev
        assertEquals(setOf(id to b), references(alice.space))
        assertEquals(mapOf(a to 0, b to 1), blobs.links)

        engine.push(alice.principal, listOf(delete(alice.space, id, rev)))
        assertEquals(emptySet(), references(alice.space))
        assertNull(engine.pull(alice.principal, null, null, 10).changes.singleOrNull())
        assertEquals(mapOf(a to 0, b to 0), blobs.links)
    }

    @Test
    fun malformedBlobReferencesFailThePush() = SyncFixture.run {
        val alice = device()
        val bad = put(alice.space, newId()).copy(blobRefs = listOf("not-a-hash", "c".repeat(64), "c".repeat(64)))
        val problem = assertFailsWith<ProblemException> { engine.push(alice.principal, listOf(bad)) }.problem
        assertEquals(setOf("mutations[0].blob_refs[0]", "mutations[0].blob_refs"), problem.errors.orEmpty().map { it.field }.toSet())
    }
}
