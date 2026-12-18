package dev.kpui.backend.sync

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.db.Database
import dev.kpui.backend.testing.TestClock
import dev.kpui.backend.testing.TestDatabases
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** A collection for the engine's tests: `{"text": string}`, at most 200 bytes. */
val TestItems = CollectionDefinition("test_items", maxPayloadBytes = 200) { payload ->
    val text = payload["text"]
    if (text is JsonPrimitive && text.isString) emptyList() else listOf(FieldError("text", "must be a string"))
}

/** A second one, for filters. */
val OtherItems = CollectionDefinition("other_items", maxPayloadBytes = 200) { emptyList() }

/** A database, the engine over the test collections, accounts and their devices. */
class SyncFixture(val db: Database) {
    val clock = TestClock()
    val auth = Auth(db, clock, Passwords.forTests())
    val engine = SyncEngine(db, Collections(listOf(TestItems, OtherItems)), clock)

    /** Signs a new device of [username] in, creating the account on first use. */
    suspend fun device(username: String = "alice", name: String = "Device"): Device {
        if (auth.findAccount(username) == null) auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        val session = auth.login(username, "$username-password", DeviceInfo(name, "linux"))
        return Device(Principal(UUID.fromString(session.account.id), UUID.fromString(session.device.id)), session.account.personalSpaceId)
    }

    /** A device as the engine sees it: its principal and its account's personal space. */
    class Device(val principal: Principal, val space: String)

    companion object {
        fun run(block: suspend SyncFixture.() -> Unit) {
            TestDatabases.open().use { db -> runBlocking { SyncFixture(db).block() } }
        }
    }
}

fun text(value: String): JsonObject = buildJsonObject { put("text", value) }

fun put(
    space: String,
    id: String,
    payload: JsonElement = text("x"),
    base: Long? = null,
    collection: String = "test_items",
    mutationId: String = UUID.randomUUID().toString(),
) = Mutation(mutationId, space, collection, id, "put", base?.let(::JsonPrimitive) ?: JsonNull, payload = payload)

fun delete(space: String, id: String, base: Long?, mutationId: String = UUID.randomUUID().toString()) =
    Mutation(mutationId, space, "test_items", id, "delete", base?.let(::JsonPrimitive) ?: JsonNull)

fun newId(): String = UUID.randomUUID().toString()
