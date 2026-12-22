package dev.kpui.backend.server

import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.Problem
import dev.kpui.backend.sync.DeviceKeysView
import dev.kpui.backend.sync.EnvelopeList
import dev.kpui.backend.sync.EnvelopesAdded
import dev.kpui.backend.sync.KeyCodes
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.sync.RecoveryKeyView
import dev.kpui.backend.sync.SpaceInvitation
import dev.kpui.backend.sync.SpaceKeysView
import dev.kpui.backend.sync.SpaceView
import dev.kpui.backend.sync.SyncCodes
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end encryption's keys (B12): the server keeps public keys and wrapped space keys,
 * takes only encrypted payloads once a space has a key, and says when a key must be rotated.
 * The "keys" here are random bytes: the server never opens them, so the tests need no crypto.
 */
class KeysTest {
    private val random = SecureRandom()

    private fun key(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    private fun wrapped(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(80).also(random::nextBytes))

    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.signIn(username: String, device: String = "Phone"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.setKeys(session: SessionView, encryption: String = key(), signing: String = key()): HttpResponse =
        client.put("/api/v1/devices/current/keys") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"encryption_key":"$encryption","signing_key":"$signing"}""")
        }

    private fun envelope(session: SessionView) = """{"recipient":"device","recipient_id":"${session.device.id}","wrapped":"${wrapped()}"}"""

    private suspend fun ServerTest.createKey(session: SessionView, space: String, keyId: String, vararg envelopes: String): HttpResponse =
        client.post("/api/v1/spaces/$space/keys") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"key_id":"$keyId","envelopes":[${envelopes.joinToString()}]}""")
        }

    private suspend fun ServerTest.addEnvelopes(session: SessionView, space: String, keyId: String, vararg envelopes: String): HttpResponse =
        client.post("/api/v1/spaces/$space/keys/$keyId/envelopes") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"envelopes":[${envelopes.joinToString()}]}""")
        }

    private suspend fun ServerTest.state(session: SessionView, space: String): SpaceKeysView =
        client.get("/api/v1/spaces/$space/keys") { bearerAuth(session.accessToken) }.body()

    private suspend fun ServerTest.push(session: SessionView, space: String, mutationId: String, format: String, payload: String, keyId: String? = null, op: String = "put", id: UUID = UUID.nameUUIDFromBytes(mutationId.toByteArray())): MutationResult =
        client.post("/api/v1/sync/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody(
                """{"mutations":[{"mutation_id":"$mutationId","space_id":"$space","collection":"notes","id":"$id",
                   "op":"$op","base_rev":"*","payload_format":"$format"${keyId?.let { ""","key_id":"$it"""" } ?: ""},"payload":$payload}]}""",
            )
        }.body<PushResponse>().results.single()

    private suspend fun ServerTest.sharedSpace(owner: SessionView, member: SessionView, role: String = "editor"): String {
        val space = client.post("/api/v1/spaces") {
            bearerAuth(owner.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Family"}""")
        }.body<SpaceView>().id
        val invitation = client.post("/api/v1/spaces/$space/invitations") {
            bearerAuth(owner.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"role":"$role"}""")
        }.body<SpaceInvitation>()
        val joined = client.post("/api/v1/spaces/join") {
            bearerAuth(member.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"token":"${invitation.token}"}""")
        }
        assertEquals(HttpStatusCode.OK, joined.status)
        return space
    }

    @Test
    fun aDeviceSetsItsKeysOnce() = serverTest {
        val phone = signIn("alice")
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/devices/current/keys") { bearerAuth(phone.accessToken) }.status)
        val encryption = key()
        val signing = key()
        assertEquals(HttpStatusCode.Created, setKeys(phone, encryption, signing).status)
        assertEquals(HttpStatusCode.OK, setKeys(phone, encryption, signing).status, "a retry")
        val other = setKeys(phone)
        assertEquals(HttpStatusCode.Conflict, other.status)
        assertEquals(KeyCodes.DEVICE_KEYS_SET, other.problem().code)
        val keys = client.get("/api/v1/devices/current/keys") { bearerAuth(phone.accessToken) }.body<DeviceKeysView>()
        assertEquals(DeviceKeysView(phone.device.id, phone.account.id, encryption, signing, keys.createdAt), keys)
        val bad = setKeys(signIn("alice", "Laptop"), encryption = "short")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertEquals("encryption_key", bad.problem().errors?.single()?.field)
    }

    @Test
    fun anEncryptedSpaceTakesOnlyPayloadsUnderItsKeys() = serverTest {
        val phone = signIn("alice")
        val space = phone.account.personalSpaceId
        assertEquals(MutationResult.APPLIED, push(phone, space, UUID.randomUUID().toString(), "json", """{"title":"plain","body":""}""").status)

        val noKeys = createKey(phone, space, "k1", envelope(phone))
        assertEquals(HttpStatusCode.Conflict, noKeys.status)
        assertEquals(KeyCodes.DEVICE_KEYS_MISSING, noKeys.problem().code)
        setKeys(phone)
        val withoutSelf = createKey(phone, space, "k1")
        assertEquals(HttpStatusCode.BadRequest, withoutSelf.status)
        assertEquals(HttpStatusCode.Created, createKey(phone, space, "k1", envelope(phone)).status)
        assertEquals(KeyCodes.KEY_EXISTS, createKey(phone, space, "k1", envelope(phone)).problem().code)

        val plain = push(phone, space, UUID.randomUUID().toString(), "json", """{"title":"plain","body":""}""")
        assertEquals(SyncCodes.ENCRYPTION_REQUIRED, plain.problem?.code)
        assertEquals(MutationResult.APPLIED, push(phone, space, UUID.randomUUID().toString(), "e2ee-v1", "\"${wrapped()}\"", "k1").status)

        // A key the space does not have yet: the same mutation applies once it is added.
        val early = UUID.randomUUID().toString()
        val ciphertext = "\"${wrapped()}\""
        assertEquals(SyncCodes.UNKNOWN_KEY, push(phone, space, early, "e2ee-v1", ciphertext, "k2").problem?.code)
        assertEquals(HttpStatusCode.Created, createKey(phone, space, "k2", envelope(phone)).status)
        assertEquals(MutationResult.APPLIED, push(phone, space, early, "e2ee-v1", ciphertext, "k2").status)
        // Deleting needs no key, and old keys stay readable.
        assertEquals(MutationResult.APPLIED, push(phone, space, UUID.randomUUID().toString(), "json", "null", op = "delete", id = UUID.nameUUIDFromBytes(early.toByteArray())).status)
        val keys = state(phone, space)
        assertEquals("k2", keys.keyId)
        assertEquals(listOf("k1", "k2"), keys.keys.map { it.keyId })
        assertEquals(2, client.get("/api/v1/spaces/$space/keys/envelopes") { bearerAuth(phone.accessToken) }.body<EnvelopeList>().items.size)
    }

    @Test
    fun membersShareTheKeyAndALeavingMemberAsksForARotation() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val space = sharedSpace(alice, bob)
        setKeys(alice)
        setKeys(bob)
        assertEquals(HttpStatusCode.Created, createKey(alice, space, "k1", envelope(alice)).status)
        val before = state(bob, space)
        assertEquals(listOf(true, false), before.recipients.sortedBy { it.accountId != alice.account.id }.map { it.hasCurrentKey })
        assertFalse(before.rotationNeeded)

        // Bob's phone does not hold the key, so it cannot wrap it; Alice's wraps it for Bob.
        assertEquals(HttpStatusCode.Forbidden, addEnvelopes(bob, space, "k1", envelope(bob)).status)
        assertEquals(1, addEnvelopes(alice, space, "k1", envelope(bob)).body<EnvelopesAdded>().added)
        assertEquals(0, addEnvelopes(alice, space, "k1", envelope(bob)).body<EnvelopesAdded>().added, "an envelope stays as it is")
        assertEquals(listOf("k1"), client.get("/api/v1/spaces/$space/keys/envelopes") { bearerAuth(bob.accessToken) }.body<EnvelopeList>().items.map { it.keyId })
        val stranger = """{"recipient":"device","recipient_id":"${UUID.randomUUID()}","wrapped":"${wrapped()}"}"""
        assertEquals(KeyCodes.RECIPIENT_UNKNOWN, addEnvelopes(alice, space, "k1", stranger).problem().code)
        assertEquals(HttpStatusCode.Forbidden, createKey(bob, space, "k2", envelope(bob)).status, "only the owner rotates")

        // Bob is removed: he held the current key, so it must change; the new one is not for him.
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/spaces/$space/members/${bob.account.id}") { bearerAuth(alice.accessToken) }.status)
        assertTrue(state(alice, space).rotationNeeded)
        assertEquals(KeyCodes.RECIPIENT_UNKNOWN, createKey(alice, space, "k2", envelope(alice), envelope(bob)).problem().code)
        val rotated = createKey(alice, space, "k2", envelope(alice)).body<SpaceKeysView>()
        assertFalse(rotated.rotationNeeded)
        assertEquals(listOf(alice.device.id), rotated.recipients.map { it.recipientId })
        val bobsEnvelopes = db.read { connection ->
            connection.prepareStatement("SELECT COUNT(*) FROM key_envelopes WHERE recipient_id = ?").use { statement ->
                statement.setString(1, bob.device.id)
                statement.executeQuery().use { it.next(); it.getInt(1) }
            }
        }
        assertEquals(0, bobsEnvelopes, "a member who left keeps no envelope")
    }

    @Test
    fun aSignedOutDeviceAsksForARotation() = serverTest {
        val phone = signIn("alice")
        val laptop = signIn("alice", "Laptop")
        val space = phone.account.personalSpaceId
        setKeys(phone)
        setKeys(laptop)
        assertEquals(HttpStatusCode.Created, createKey(phone, space, "k1", envelope(phone), envelope(laptop)).status)
        assertFalse(state(phone, space).rotationNeeded)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/devices/${laptop.device.id}") { bearerAuth(phone.accessToken) }.status)
        assertTrue(state(phone, space).rotationNeeded)
        assertEquals(HttpStatusCode.Created, createKey(phone, space, "k2", envelope(phone)).status)
        assertFalse(state(phone, space).rotationNeeded)
    }

    @Test
    fun aRecoveryKeyLetsANewDeviceRecoverTheKeys() = serverTest {
        val phone = signIn("alice")
        val space = phone.account.personalSpaceId
        setKeys(phone)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/account/recovery-key") { bearerAuth(phone.accessToken) }.status)
        val recoveryKey = key()
        val set = client.put("/api/v1/account/recovery-key") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"public_key":"$recoveryKey"}""")
        }.body<RecoveryKeyView>()
        assertEquals(recoveryKey, set.publicKey)
        val recovery = """{"recipient":"recovery","recipient_id":"${phone.account.id}","wrapped":"${wrapped()}"}"""
        assertEquals(HttpStatusCode.Created, createKey(phone, space, "k1", envelope(phone), recovery).status)
        assertTrue(state(phone, space).recipients.single { it.recipient == "recovery" }.hasCurrentKey)

        // A new phone has no envelope of its own yet, but sees the recovery key's.
        val newPhone = signIn("alice", "New phone")
        val envelopes = client.get("/api/v1/spaces/$space/keys/envelopes") { bearerAuth(newPhone.accessToken) }.body<EnvelopeList>().items
        assertEquals(listOf("recovery"), envelopes.map { it.recipient })

        // A new recovery key drops the old one's envelopes.
        client.put("/api/v1/account/recovery-key") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"public_key":"${key()}"}""")
        }
        assertFalse(state(phone, space).recipients.single { it.recipient == "recovery" }.hasCurrentKey)
        assertTrue(services.keys.exportFiles(UUID.fromString(phone.account.id)).getValue("encryption-keys.json").contains(phone.device.id))
    }

    @Test
    fun anApiTokenReadsTheKeyStateOnly() = serverTest {
        val phone = signIn("alice")
        val space = phone.account.personalSpaceId
        val token = client.post("/api/v1/tokens") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Backup","scopes":["sync:read","sync:write"],"expires_in_days":30,"password":"alice-password"}""")
        }.body<NewApiToken>().token
        val keys = client.get("/api/v1/spaces/$space/keys") { bearerAuth(token) }.body<SpaceKeysView>()
        assertNull(keys.keyId)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/spaces/$space/keys/envelopes") { bearerAuth(token) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.put("/api/v1/devices/current/keys") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody("""{"encryption_key":"${key()}","signing_key":"${key()}"}""")
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/spaces/${UUID.randomUUID()}/keys") { bearerAuth(phone.accessToken) }.status)
    }

    @Test
    fun aRequestMayCarryAsManyEnvelopesAsTheContractAllows() = serverTest {
        val phone = signIn("alice")
        val space = phone.account.personalSpaceId
        setKeys(phone)
        // 2000 envelopes of the longest wrapped key: far beyond the 64 KiB other routes take.
        val longest = "A".repeat(1024)
        val strangers = (1 until 2000).map { """{"recipient":"device","recipient_id":"${UUID.randomUUID()}","wrapped":"$longest"}""" }
        val full = createKey(phone, space, "k1", envelope(phone), *strangers.toTypedArray())
        assertEquals(HttpStatusCode.UnprocessableEntity, full.status, "read and checked, not refused for its size")
        assertEquals(KeyCodes.RECIPIENT_UNKNOWN, full.problem().code)
        assertEquals(HttpStatusCode.Created, createKey(phone, space, "k1", envelope(phone)).status)
        assertEquals(KeyCodes.RECIPIENT_UNKNOWN, addEnvelopes(phone, space, "k1", *strangers.toTypedArray()).problem().code)
        val tooMany = createKey(phone, space, "k2", envelope(phone), *strangers.toTypedArray(), strangers.first().replace(longest, "B"))
        assertEquals(HttpStatusCode.BadRequest, tooMany.status)
    }

    @Test
    fun devicesThatWrapForTheSameNewDeviceAtOnceBothSucceed() = serverTest {
        // A new device shows up, and every device that holds the key hears of it at the same moment.
        val phone = signIn("alice")
        val laptop = signIn("alice", "Laptop")
        val space = phone.account.personalSpaceId
        setKeys(phone)
        setKeys(laptop)
        assertEquals(HttpStatusCode.Created, createKey(phone, space, "k1", envelope(phone), envelope(laptop)).status)
        repeat(12) { round ->
            val fresh = signIn("alice", "Tablet $round")
            val encryption = key()
            val signing = key()
            val (first, second) = coroutineScope {
                listOf(async { setKeys(fresh, encryption, signing) }, async { setKeys(fresh, encryption, signing) }).awaitAll()
            }
            assertEquals(setOf(HttpStatusCode.Created, HttpStatusCode.OK), setOf(first.status, second.status), "the same keys twice at once")
            val added = coroutineScope {
                listOf(phone, laptop, phone, laptop).map { holder -> async { addEnvelopes(holder, space, "k1", envelope(fresh)) } }.awaitAll()
            }
            assertEquals(listOf(HttpStatusCode.OK), added.map { it.status }.distinct(), added.map { it.bodyAsText() }.toString())
            assertEquals(1, added.sumOf { it.body<EnvelopesAdded>().added }, "one of them wrapped it")
        }
        // Two rotations to the same id at once: one makes the key, the other hears that it exists.
        val rotations = coroutineScope { listOf(async { createKey(phone, space, "k2", envelope(phone)) }, async { createKey(phone, space, "k2", envelope(phone)) }).awaitAll() }
        assertEquals(setOf(HttpStatusCode.Created, HttpStatusCode.Conflict), rotations.map { it.status }.toSet())
        // And two recovery keys set at once leave one of them, not an error.
        val recovery = coroutineScope {
            (1..4).map {
                async {
                    client.put("/api/v1/account/recovery-key") {
                        bearerAuth(phone.accessToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"public_key":"${key()}"}""")
                    }
                }
            }.awaitAll()
        }
        assertEquals(listOf(HttpStatusCode.OK), recovery.map { it.status }.distinct())
    }

    @Test
    fun theExportHoldsTheEnvelopesTheAccountCanOpen() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val space = sharedSpace(alice, bob)
        setKeys(alice)
        setKeys(bob)
        val recoveryKey = key()
        client.put("/api/v1/account/recovery-key") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"public_key":"$recoveryKey"}""")
        }
        val forRecovery = wrapped()
        val forBob = wrapped()
        val created = createKey(
            alice, space, "k1", envelope(alice),
            """{"recipient":"recovery","recipient_id":"${alice.account.id}","wrapped":"$forRecovery"}""",
            """{"recipient":"device","recipient_id":"${bob.device.id}","wrapped":"$forBob"}""",
        )
        assertEquals(HttpStatusCode.Created, created.status)
        // With the written-down secret, the exported ciphertext of the space can be opened: the
        // export carries the key wrapped for it. Bob's envelope is Bob's.
        val export = services.keys.exportFiles(UUID.fromString(alice.account.id)).getValue("encryption-keys.json")
        assertTrue(forRecovery in export, export)
        assertTrue("\"space_id\": \"$space\"" in export, export)
        assertTrue("\"key_id\": \"k1\"" in export)
        assertFalse(forBob in export)
        assertTrue(forBob in services.keys.exportFiles(UUID.fromString(bob.account.id)).getValue("encryption-keys.json"))
    }
}
