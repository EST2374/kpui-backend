package dev.kpui.backend.server

import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.sync.KeyCodes
import dev.kpui.backend.sync.KeyRecipient
import dev.kpui.backend.sync.KeySignatureView
import dev.kpui.backend.sync.Keys
import dev.kpui.backend.sync.RecoveryKeyView
import dev.kpui.backend.sync.SpaceInvitation
import dev.kpui.backend.sync.SpaceKeysView
import dev.kpui.backend.sync.SpaceView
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
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.time.Duration
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Device verification (B12): devices sign each other's public keys, the server checks that a
 * signature is the signer's and lists it with the recipients of a space. Here the devices have
 * real Ed25519 keys, since the server verifies.
 */
class KeyVerificationTest {
    private val random = SecureRandom()

    private fun base64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun randomKey(): String = base64(ByteArray(32).also(random::nextBytes))

    /** A signing key pair and its public key as the API takes it. */
    private class Signer(val pair: KeyPair) {
        val public: String = Base64.getUrlEncoder().withoutPadding().encodeToString(pair.public.encoded.copyOfRange(12, 44))

        fun sign(message: ByteArray): String = Signature.getInstance("Ed25519").run {
            initSign(pair.private)
            update(message)
            Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
        }
    }

    private fun signer() = Signer(KeyPairGenerator.getInstance("Ed25519").generateKeyPair())

    /** A signed-in device with keys: its session, its encryption key and its signing key pair. */
    private class Device(val session: SessionView, val encryptionKey: String, val signer: Signer) {
        val id: String get() = session.device.id
        val accountId: String get() = session.account.id
        val token: String get() = session.accessToken

        /** The bytes that vouch for this device's keys. */
        val message: ByteArray get() = Keys.signedMessage("device", id, accountId, encryptionKey, signer.public)
    }

    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.signIn(username: String, device: String = "Phone"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.device(username: String, name: String = "Phone"): Device {
        val device = Device(signIn(username, name), randomKey(), signer())
        val set = client.put("/api/v1/devices/current/keys") {
            bearerAuth(device.token)
            contentType(ContentType.Application.Json)
            setBody("""{"encryption_key":"${device.encryptionKey}","signing_key":"${device.signer.public}"}""")
        }
        assertEquals(HttpStatusCode.Created, set.status)
        return device
    }

    private suspend fun ServerTest.sign(token: String, subject: String, subjectId: String, signature: String, signer: String = "device"): HttpResponse =
        client.post("/api/v1/keys/signatures") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody("""{"subject":"$subject","subject_id":"$subjectId","signer":"$signer","signature":"$signature"}""")
        }

    /** [by] vouches for [subject]'s keys. */
    private suspend fun ServerTest.vouch(by: Device, subject: Device): HttpResponse = sign(by.token, "device", subject.id, by.signer.sign(subject.message))

    private suspend fun ServerTest.recipients(of: Device, space: String = of.session.account.personalSpaceId): List<KeyRecipient> =
        client.get("/api/v1/spaces/$space/keys") { bearerAuth(of.token) }.body<SpaceKeysView>().recipients

    private suspend fun ServerTest.sharedSpace(owner: Device, vararg members: Device): String {
        val space = client.post("/api/v1/spaces") {
            bearerAuth(owner.token)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Family"}""")
        }.body<SpaceView>().id
        for (member in members) {
            val invitation = client.post("/api/v1/spaces/$space/invitations") {
                bearerAuth(owner.token)
                contentType(ContentType.Application.Json)
                setBody("""{"role":"editor"}""")
            }.body<SpaceInvitation>()
            val joined = client.post("/api/v1/spaces/join") {
                bearerAuth(member.token)
                contentType(ContentType.Application.Json)
                setBody("""{"token":"${invitation.token}"}""")
            }
            assertEquals(HttpStatusCode.OK, joined.status)
        }
        return space
    }

    private suspend fun ServerTest.setRecoveryKey(device: Device, publicKey: String, signingKey: String? = null): RecoveryKeyView =
        client.put("/api/v1/account/recovery-key") {
            bearerAuth(device.token)
            contentType(ContentType.Application.Json)
            setBody("""{"public_key":"$publicKey"${signingKey?.let { ""","signing_key":"$it"""" } ?: ""}}""")
        }.body()

    private suspend fun ServerTest.signatureRows(): Int = db.read { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM key_signatures").use { statement -> statement.executeQuery().use { it.next(); it.getInt(1) } }
    }

    @Test
    fun aDeviceVouchesForANewDeviceOfItsAccount() = serverTest {
        val phone = device("alice")
        val laptop = device("alice", "Laptop")
        assertEquals(emptyList(), recipients(phone).flatMap { it.signatures })

        val vouched = vouch(phone, laptop)
        assertEquals(HttpStatusCode.Created, vouched.status, vouched.bodyAsText())
        val signature = vouched.body<KeySignatureView>()
        assertEquals("device" to phone.id, signature.signer to signature.signerId)
        // Every device of the account sees who vouches for the laptop, and nobody yet for the phone.
        val seen = recipients(laptop).associateBy { it.recipientId }
        assertEquals(listOf(signature), seen.getValue(laptop.id).signatures)
        assertEquals(emptyList(), seen.getValue(phone.id).signatures)
        assertEquals(HttpStatusCode.OK, vouch(phone, laptop).status, "again replaces it")
        assertEquals(1, signatureRows())
        assertEquals(HttpStatusCode.Created, vouch(laptop, phone).status)
        assertEquals(listOf(laptop.id), recipients(phone).single { it.recipientId == phone.id }.signatures.map { it.signerId })
    }

    @Test
    fun onlyTheSignersSignatureOverTheKeysAsTheyAreIsTaken() = serverTest {
        val phone = device("alice")
        val laptop = device("alice", "Laptop")
        val mallory = device("mallory")

        // Over other bytes: another account's id, the keys swapped, another signer's key.
        val otherAccount = phone.signer.sign(Keys.signedMessage("device", laptop.id, mallory.accountId, laptop.encryptionKey, laptop.signer.public))
        val swapped = phone.signer.sign(Keys.signedMessage("device", laptop.id, laptop.accountId, laptop.signer.public, laptop.encryptionKey))
        val notMine = laptop.signer.sign(laptop.message)
        for (bad in listOf(otherAccount, swapped, notMine)) {
            val refused = sign(phone.token, "device", laptop.id, bad)
            assertEquals(HttpStatusCode.UnprocessableEntity, refused.status)
            assertEquals(KeyCodes.SIGNATURE_INVALID, refused.problem().code)
        }
        assertEquals(HttpStatusCode.BadRequest, sign(phone.token, "device", laptop.id, "tooshort").status)
        assertEquals(HttpStatusCode.BadRequest, sign(phone.token, "space", laptop.id, phone.signer.sign(laptop.message)).status)
        val self = sign(phone.token, "device", phone.id, phone.signer.sign(phone.message))
        assertEquals(HttpStatusCode.BadRequest, self.status, "a device does not vouch for itself")
        assertEquals("subject_id", self.problem().errors?.single()?.field)

        // A device of an account the caller shares no space with does not exist for it.
        val stranger = sign(phone.token, "device", mallory.id, phone.signer.sign(mallory.message))
        assertEquals(HttpStatusCode.NotFound, stranger.status)
        assertEquals(ProblemCodes.NOT_FOUND, stranger.problem().code)
        assertEquals(HttpStatusCode.NotFound, sign(phone.token, "device", UUID.randomUUID().toString(), phone.signer.sign(laptop.message)).status)
        assertEquals(HttpStatusCode.NotFound, sign(phone.token, "recovery", mallory.accountId, phone.signer.sign(laptop.message)).status)

        // Without keys of its own a device vouches for nobody; an API token never does.
        val keyless = signIn("alice", "Tablet")
        val missing = sign(keyless.accessToken, "device", laptop.id, phone.signer.sign(laptop.message))
        assertEquals(HttpStatusCode.Conflict, missing.status)
        assertEquals(KeyCodes.DEVICE_KEYS_MISSING, missing.problem().code)
        val token = client.post("/api/v1/tokens") {
            bearerAuth(phone.token)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Backup","scopes":["sync:read","sync:write"],"expires_in_days":30,"password":"alice-password"}""")
        }.body<NewApiToken>().token
        assertEquals(HttpStatusCode.Forbidden, sign(token, "device", laptop.id, phone.signer.sign(laptop.message)).status)
        assertEquals(0, signatureRows())
    }

    @Test
    fun membersVouchForEachOtherAndSeeOnlyTheirSpacesSigners() = serverTest {
        val alice = device("alice")
        val bob = device("bob")
        val carol = device("carol")
        val family = sharedSpace(alice, bob)
        val club = sharedSpace(bob, carol)

        // Alice compared codes with Bob; Carol, in another space with Bob, did too.
        assertEquals(HttpStatusCode.Created, vouch(alice, bob).status)
        assertEquals(HttpStatusCode.Created, vouch(carol, bob).status)
        assertEquals(HttpStatusCode.NotFound, vouch(alice, carol).status, "no space in common")

        fun signers(recipients: List<KeyRecipient>) = recipients.single { it.recipientId == bob.id }.signatures.map { it.signerId }
        assertEquals(listOf(alice.id), signers(recipients(alice, family)), "the family does not learn of Carol's device")
        assertEquals(listOf(carol.id), signers(recipients(carol, club)))
        assertEquals(emptyList(), signers(recipients(bob)), "nor does Bob's personal space list other accounts' devices")

        // Bob is removed from the family: Alice cannot vouch for him any more, and what she
        // signed about him goes at the retention job's next run. What Carol signed stays.
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/spaces/$family/members/${bob.accountId}") { bearerAuth(alice.token) }.status)
        assertEquals(HttpStatusCode.NotFound, vouch(alice, bob).status)
        assertEquals(2, signatureRows())
        services.retention.runOnce()
        assertEquals(1, signatureRows())
        assertEquals(listOf(carol.id), signers(recipients(carol, club)))
    }

    @Test
    fun aSignedOutSignerVouchesNoMoreAndTheRetentionJobRemovesWhatIsLeft() = serverTest {
        val phone = device("alice")
        val laptop = device("alice", "Laptop")
        val tablet = device("alice", "Tablet")
        vouch(laptop, tablet)
        vouch(phone, tablet)
        vouch(tablet, phone)
        assertEquals(setOf(laptop.id, phone.id), recipients(phone).single { it.recipientId == tablet.id }.signatures.map { it.signerId }.toSet())

        // The laptop signs out: what it signed is not shown any more, and it cannot be vouched for.
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/devices/${laptop.id}") { bearerAuth(phone.token) }.status)
        assertEquals(listOf(phone.id), recipients(phone).single { it.recipientId == tablet.id }.signatures.map { it.signerId })
        assertEquals(HttpStatusCode.NotFound, vouch(phone, laptop).status)
        assertEquals(3, signatureRows())

        // Once its session is purged, its keys go, and at the job's next run the signatures made
        // with them and about them, as its envelopes do.
        clock.advance(Duration.ofDays(31))
        services.retention.runOnce()
        services.retention.runOnce()
        val left = db.read { connection ->
            connection.prepareStatement("SELECT signer_id, subject_id FROM key_signatures ORDER BY created_at").use { statement ->
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) } }
            }
        }
        assertEquals(setOf(phone.id to tablet.id, tablet.id to phone.id), left.toSet())
    }

    @Test
    fun theRecoveryKeyVouchesForANewDeviceAndIsVouchedFor() = serverTest {
        val phone = device("alice")
        val recovery = signer()
        val recoveryPublic = randomKey()

        // A recovery key without a signing key cannot sign.
        assertNull(setRecoveryKey(phone, recoveryPublic).signingKey)
        val newPhone = device("alice", "New phone")
        val early = sign(newPhone.token, "device", newPhone.id, recovery.sign(newPhone.message), signer = "recovery")
        assertEquals(HttpStatusCode.Conflict, early.status)
        assertEquals(KeyCodes.RECOVERY_KEY_MISSING, early.problem().code)

        // The signing key is added to the same recovery key: the key itself stays.
        val created = setRecoveryKey(phone, recoveryPublic, recovery.public)
        assertEquals(recovery.public, created.signingKey)
        assertEquals(recovery.public, setRecoveryKey(phone, recoveryPublic).signingKey, "a client that sends none keeps it")

        // The phone vouches for the recovery key; the user enters the secret on the new phone, which signs itself with it.
        val recoveryMessage = Keys.signedMessage("recovery", phone.accountId, phone.accountId, recoveryPublic, recovery.public)
        assertEquals(HttpStatusCode.Created, sign(phone.token, "recovery", phone.accountId, phone.signer.sign(recoveryMessage)).status)
        val bySecret = sign(newPhone.token, "device", newPhone.id, recovery.sign(newPhone.message), signer = "recovery")
        assertEquals(HttpStatusCode.Created, bySecret.status, bySecret.bodyAsText())
        assertEquals(HttpStatusCode.UnprocessableEntity, sign(newPhone.token, "device", phone.id, newPhone.signer.sign(newPhone.message), signer = "recovery").status)
        assertEquals(HttpStatusCode.BadRequest, sign(phone.token, "recovery", phone.accountId, recovery.sign(recoveryMessage), signer = "recovery").status, "not for itself")

        val seen = recipients(phone)
        val recoveryRecipient = seen.single { it.recipient == "recovery" }
        assertEquals(recovery.public, recoveryRecipient.signingKey)
        assertEquals(listOf("device" to phone.id), recoveryRecipient.signatures.map { it.signer to it.signerId })
        assertEquals(listOf("recovery" to phone.accountId), seen.single { it.recipientId == newPhone.id }.signatures.map { it.signer to it.signerId })

        val export = services.keys.exportFiles(UUID.fromString(phone.accountId)).getValue("encryption-keys.json")
        assertTrue("\"signatures\"" in export && newPhone.id in export, export)

        // A new recovery key: what was signed about the old one and with it is gone.
        setRecoveryKey(phone, randomKey(), signer().public)
        assertEquals(emptyList(), recipients(phone).flatMap { it.signatures })
        assertEquals(0, signatureRows())
    }

    @Test
    fun erasingAnAccountRemovesWhatItSignedAndWhatWasSignedAboutIt() = serverTest {
        val alice = device("alice")
        val bob = device("bob")
        val family = sharedSpace(alice, bob)
        vouch(alice, bob)
        vouch(bob, alice)
        assertEquals(2, signatureRows())
        val erased = client.delete("/api/v1/account") {
            bearerAuth(bob.token)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"bob-password"}""")
        }
        assertEquals(HttpStatusCode.NoContent, erased.status, erased.bodyAsText())
        assertEquals(0, signatureRows())
        assertFalse(recipients(alice, family).any { it.accountId == bob.accountId })
    }

    @Test
    fun devicesThatVouchAtOnceAllSucceed() = serverTest {
        val phone = device("alice")
        val laptop = device("alice", "Laptop")
        val tablet = device("alice", "Tablet")
        val answers = coroutineScope {
            listOf(phone, laptop, phone, laptop, phone).map { by -> async { vouch(by, tablet) } }.awaitAll()
        }
        assertTrue(answers.all { it.status == HttpStatusCode.Created || it.status == HttpStatusCode.OK }, answers.map { it.status }.toString())
        assertEquals(2, answers.count { it.status == HttpStatusCode.Created })
        assertEquals(2, signatureRows())
    }
}
