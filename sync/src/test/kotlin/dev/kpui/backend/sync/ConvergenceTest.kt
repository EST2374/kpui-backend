package dev.kpui.backend.sync

import dev.kpui.backend.db.ServerState
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Several devices edit the same space offline in random ways, sync in random orders, lose
 * answers and retry, and live through purges and a restore; at the end every device holds
 * exactly what the server holds. The client side here is the simplest correct one: a queue of
 * the latest change per entity, "my change wins" on conflict (push again on the server's
 * revision), and a full snapshot after a reset.
 */
class ConvergenceTest {
    @Test
    fun devicesEndEqualToTheServer() {
        for (seed in 0 until 12) SyncFixture.run { converge(Random(seed), seed) }
    }

    private class Pending(val delete: Boolean, val text: String?, val refs: List<String> = emptyList())

    private inner class SimulatedDevice(val device: SyncFixture.Device) {
        /** What the device shows: id to text and the blobs it refers to, deleted entities absent. */
        val items = HashMap<String, Pair<String, List<String>>>()

        /** The revision of each entity as the device last got it from the server. */
        val serverRev = HashMap<String, Long>()
        val pending = LinkedHashMap<String, Pending>()
        var token: String? = null
    }

    private suspend fun SyncFixture.converge(random: Random, seed: Int) {
        val devices = (1..3).map { SimulatedDevice(device(name = "Device $it")) }
        val space = devices.first().device.space
        var counter = 0
        // Items refer to some of these blobs, which the space has.
        val hashes = (1..4).map { "%064x".format(it) }
        hashes.forEach { storeBlob(space, it) }
        fun someBlobs() = hashes.filter { random.nextInt(3) == 0 }

        fun editOffline(sim: SimulatedDevice) {
            val existing = sim.items.keys.sorted()
            when {
                existing.isEmpty() || random.nextInt(3) == 0 -> {
                    val id = UUID.randomUUID().toString()
                    val text = "new ${counter++}"
                    val refs = someBlobs()
                    sim.items[id] = text to refs
                    sim.pending[id] = Pending(delete = false, text = text, refs = refs)
                }
                random.nextInt(4) == 0 -> {
                    val id = existing.random(random)
                    sim.items.remove(id)
                    sim.pending[id] = Pending(delete = true, text = null)
                }
                else -> {
                    val id = existing.random(random)
                    val text = "edit ${counter++}"
                    val refs = someBlobs()
                    sim.items[id] = text to refs
                    sim.pending[id] = Pending(delete = false, text = text, refs = refs)
                }
            }
        }

        suspend fun sync(sim: SimulatedDevice) {
            var rounds = 0
            while (sim.pending.isNotEmpty()) {
                if (++rounds > 10) fail("seed $seed: pushing does not settle")
                val mutations = sim.pending.map { (id, change) ->
                    val base = sim.serverRev[id]?.let(::JsonPrimitive)
                    if (change.delete) {
                        delete(space, id, null).copy(baseRev = base)
                    } else {
                        put(space, id, text(change.text!!)).copy(baseRev = base, blobRefs = change.refs.takeIf { it.isNotEmpty() })
                    }
                }
                var results = engine.push(sim.device.principal, mutations).results
                if (random.nextInt(5) == 0) {
                    // The answer was lost: the device sends the same mutations again.
                    val retry = engine.push(sim.device.principal, mutations).results
                    results.zip(retry).forEach { (first, again) ->
                        if (first.status == MutationResult.APPLIED) assertEquals(first, again, "seed $seed: a retry returns the first result")
                    }
                    results = retry
                }
                for ((mutation, result) in mutations.zip(results)) {
                    when (result.status) {
                        MutationResult.APPLIED -> {
                            sim.serverRev[mutation.id] = result.rev!!
                            sim.pending.remove(mutation.id)
                        }
                        // My change wins: keep it and push it again on the server's revision.
                        MutationResult.CONFLICT -> sim.serverRev[mutation.id] = result.current!!.rev
                        else -> fail("seed $seed: rejected ${result.problem}")
                    }
                }
            }
            val snapshot = HashSet<String>()
            var reset = false
            do {
                val batch = engine.pull(sim.device.principal, sim.token, null, 1 + random.nextInt(4))
                if (batch.reset) {
                    reset = true
                    snapshot.clear()
                }
                for (entity in batch.changes) {
                    snapshot += entity.id
                    sim.serverRev[entity.id] = entity.rev
                    if (entity.deleted) {
                        sim.items.remove(entity.id)
                    } else {
                        sim.items[entity.id] = entity.payload!!.jsonObject["text"]!!.jsonPrimitive.content to entity.blobRefs.orEmpty()
                    }
                }
                sim.token = batch.token
            } while (batch.hasMore)
            if (reset) {
                // After a complete snapshot, what was not in it is gone (nothing is pending here).
                sim.items.keys.retainAll(snapshot)
                sim.serverRev.keys.retainAll(snapshot)
            }
        }

        repeat(60) {
            val sim = devices.random(random)
            when (random.nextInt(10)) {
                in 0..5 -> editOffline(sim)
                in 6..8 -> sync(sim)
                else -> when (random.nextInt(4)) {
                    0 -> {
                        clock.advance(Duration.ofDays(200))
                        engine.purgeTombstones(clock.instant().minus(SyncEngine.TOMBSTONE_RETENTION))
                    }
                    1 -> ServerState.renewEpoch(db)
                    else -> clock.advance(Duration.ofMinutes(5))
                }
            }
        }
        // Everyone syncs, then everyone again to pick up what the others pushed.
        repeat(2) { devices.shuffled(random).forEach { sync(it) } }

        val server = SimulatedDevice(device(name = "Fresh"))
        sync(server)
        for ((index, sim) in devices.withIndex()) {
            assertEquals(server.items, sim.items, "seed $seed: device ${index + 1} differs from the server")
        }
        // The references the engine counts are exactly those of the live entities.
        val expected = server.items.flatMap { (id, item) -> item.second.map { id to it } }.toSet()
        assertEquals(expected, references(space), "seed $seed: entity_blobs differs from blob_refs")
        for (hash in hashes) assertEquals(expected.count { it.second == hash }, blobs.links[hash] ?: 0, "seed $seed: links of $hash")
        assertTrue(counter > 0)
    }
}
