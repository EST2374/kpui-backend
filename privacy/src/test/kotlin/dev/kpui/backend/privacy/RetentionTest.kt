package dev.kpui.backend.privacy

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.Collections
import dev.kpui.backend.sync.Mutation
import dev.kpui.backend.sync.SyncEngine
import dev.kpui.backend.testing.TestClock
import dev.kpui.backend.testing.TestDatabases
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class RetentionTest {
    @Test
    fun eachKindGoesAfterItsOwnTime() {
        TestDatabases.open().use { db ->
            runBlocking {
                val clock = TestClock()
                val auth = Auth(db, clock, Passwords.forTests())
                val items = CollectionDefinition("items", 1000) { emptyList<FieldError>() }
                val sync = SyncEngine(db, Collections(listOf(items)), clock)
                val retention = Retention(auth, sync, clock)

                auth.createAccount("alice", "Alice", "alice-password", Roles.MEMBER)
                val session = auth.login("alice", "alice-password", DeviceInfo("Phone", "android"))
                val gone = auth.login("alice", "alice-password", DeviceInfo("Old phone", "android"))
                val principal = Principal(UUID.fromString(session.account.id), UUID.fromString(session.device.id))
                auth.revokeDevice(principal, UUID.fromString(gone.device.id))
                auth.createInvite()
                val id = UUID.randomUUID().toString()
                val space = session.account.personalSpaceId
                fun mutation(op: String, base: Long?) = Mutation(
                    UUID.randomUUID().toString(), space, "items", id, op, base?.let(::JsonPrimitive) ?: JsonNull,
                    payload = if (op == "put") buildJsonObject { } else null,
                )
                sync.push(principal, listOf(mutation("put", null)))
                sync.push(principal, listOf(mutation("delete", 1)))

                assertEquals(RetentionResult(0, 0, 0), retention.runOnce(), "nothing is old yet")
                clock.advance(Duration.ofDays(38))
                // The invite expired after 7 days, the revoked session ended on day 0: both 30 days past.
                // The two mutation results are 38 days old.
                assertEquals(RetentionResult(tombstones = 0, mutationResults = 2, expired = 2), retention.runOnce())
                clock.advance(Duration.ofDays(150))
                // Day 188: the tombstone is past 180 days, and the phone's session, never
                // refreshed, expired on day 90 and is past its 30 days too.
                assertEquals(RetentionResult(tombstones = 1, mutationResults = 0, expired = 1), retention.runOnce())
            }
        }
    }
}
