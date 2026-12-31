package dev.kpui.backend.server

import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.auth.Totp
import dev.kpui.backend.auth.TotpSetup
import dev.kpui.backend.blobs.FileBlobStore
import dev.kpui.backend.blobs.Upload
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.testing.SoftAuthenticator
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivacyTest {
    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Phone"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.note(session: SessionView, title: String): MutationResult = client.post("/api/v1/sync/push") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody(
            """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"${session.account.personalSpaceId}",
               "collection":"notes","id":"${UUID.randomUUID()}","op":"put","payload":{"title":"$title","body":"secret body"}}]}""",
        )
    }.body<PushResponse>().results.single()

    private suspend fun ServerTest.erase(session: SessionView, password: String): HttpResponse = client.delete("/api/v1/account") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"password":"$password"}""")
    }

    private fun unzip(bytes: ByteArray): Map<String, String> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes().decodeToString())
            }
        }
    }

    @Test
    fun theExportHasEverythingOfTheAccount() = serverTest(passkeys = TEST_PASSKEYS) {
        val session = signIn()
        signIn(device = "Laptop")
        note(session, "Groceries")
        val authenticator = testAuthenticator()
        addPasskey(session, authenticator, "Security key")
        val response = client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers[HttpHeaders.ContentDisposition]!!.contains("kpui-export-2026-01-15.zip"))
        val files = unzip(response.bodyAsBytes())
        assertEquals(
            setOf("README.txt", "account.json", "spaces.json", "entities/${session.account.personalSpaceId}.json", "mutation-results.json"),
            files.keys,
        )
        val account = files.getValue("account.json")
        assertTrue("\"username\": \"alice\"" in account, account)
        assertTrue("Laptop" in account && "Phone" in account)
        assertTrue("Security key" in account, "the passkeys")
        assertFalse(SoftAuthenticator.encode(authenticator.coseKey()) in account, "without their keys")
        assertFalse("password" in account.lowercase().replace("password_hash", "?"), "no password hash")
        assertFalse(session.accessToken in files.values.joinToString(), "no tokens")
        assertTrue("Groceries" in files.getValue("entities/${session.account.personalSpaceId}.json"))
    }

    private suspend fun ServerTest.export(session: SessionView): Map<String, String> {
        val response = client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.OK, response.status)
        return unzip(response.bodyAsBytes())
    }

    @Test
    fun theExportHasTheTimesOfTheAccountsDevicesAndSpaces() = serverTest {
        val first = signIn()
        clock.advance(Duration.ofHours(1))
        val phone = client.post("/api/v1/auth/refresh") {
            contentType(ContentType.Application.Json)
            setBody("""{"refresh_token":"${first.refreshToken}"}""")
        }.body<SessionView>()
        client.post("/api/v1/devices/link") { bearerAuth(phone.accessToken) }
        val totp = client.post("/api/v1/account/totp") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"alice-password"}""")
        }.body<TotpSetup>()
        assertEquals("false", json(export(phone), "account.json").jsonObject.getValue("totp").jsonObject.getValue("enabled").jsonPrimitive.content, "set up but not on yet")
        client.post("/api/v1/account/totp/confirm") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${Totp.code(totp.secret, Totp.step(clock.instant().epochSecond))}"}""")
        }

        val files = export(phone)
        val account = json(files, "account.json").jsonObject
        val device = account.getValue("devices").jsonArray.single().jsonObject
        assertEquals(phone.refreshExpiresAt, device.getValue("expires_at").jsonPrimitive.content)
        assertEquals("""{"2026-01-15":1}""", device.getValue("refreshed_on").toString())
        val link = account.getValue("device_links").jsonArray.single().jsonObject
        assertEquals(phone.device.id, link.getValue("shown_by").jsonPrimitive.content)
        val factor = account.getValue("totp").jsonObject
        assertEquals(clock.instant().toString(), factor.getValue("set_up_at").jsonPrimitive.content)
        assertEquals(clock.instant().toString(), factor.getValue("last_code_used_at").jsonPrimitive.content, "the clock stands at a full half minute")
        assertFalse(totp.secret in files.values.joinToString(), "never the secret")
        val space = json(files, "spaces.json").jsonArray.single().jsonObject
        assertEquals("2026-01-15T10:00:00Z", space.getValue("joined_at").jsonPrimitive.content)
        assertEquals("2026-01-15T10:00:00Z", space.getValue("created_at").jsonPrimitive.content)
    }

    @Test
    fun theExportListsUnfinishedUploadsAndOutlivesALostFile() {
        val store = Files.createTempDirectory("kpui-export")
        serverTest(blobStore = FileBlobStore(store)) {
            val alice = signIn()
            val space = alice.account.personalSpaceId
            suspend fun announce(bytes: ByteArray): Upload = client.post("/api/v1/spaces/$space/uploads") {
                bearerAuth(alice.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"sha256":"${sha256(bytes)}","size":${bytes.size}}""")
            }.body()
            suspend fun send(upload: Upload, bytes: ByteArray) = client.patch("/api/v1/uploads/${upload.id}") {
                bearerAuth(alice.accessToken)
                header("Upload-Offset", "0")
                contentType(ContentType("application", "offset+octet-stream"))
                setBody(bytes)
            }
            val kept = "a photo".toByteArray()
            val lost = "a photo the disk lost".toByteArray()
            for (bytes in listOf(kept, lost)) send(announce(bytes), bytes)
            val open = announce(ByteArray(9))
            send(open, ByteArray(4))
            Files.delete(store.resolve(space).resolve(sha256(lost).take(2)).resolve(sha256(lost)))

            val files = export(alice)
            val upload = json(files, "uploads.json").jsonArray.single().jsonObject
            assertEquals(open.id, upload.getValue("id").jsonPrimitive.content)
            assertEquals("4", upload.getValue("received_bytes").jsonPrimitive.content)
            assertEquals("a photo", files["blobs/$space/${sha256(kept)}"])
            assertFalse("blobs/$space/${sha256(lost)}" in files)
            val missing = json(files, "blobs/$space.json").jsonArray.associate { it.jsonObject.getValue("sha256").jsonPrimitive.content to it.jsonObject["missing"]?.jsonPrimitive?.content }
            assertEquals(mapOf(sha256(kept) to null, sha256(lost) to "true"), missing)
            assertTrue("mutation-results.json" in files, "and everything after it")
        }
    }

    /**
     * Every table that is about an account, by its foreign keys, with where its rows are in the
     * export. A new one fails this test until it is added here, and so to the export.
     */
    @Test
    fun everyTableAboutAnAccountHasItsPlaceInTheExport() = serverTest {
        val account = listOf("accounts", "sessions", "used_refresh_tokens", "invites", "device_links", "totp", "recovery_codes", "passkeys")
        val places = account.associateWith { "account.json" } + mapOf(
            "spaces" to "spaces.json",
            "space_members" to "spaces.json, the account's own membership",
            "space_invitations" to "space-invitations.json",
            "entities" to "entities/",
            "entity_blobs" to "entities/, as blob_refs",
            "mutation_results" to "mutation-results.json",
            "blobs" to "blobs/",
            "uploads" to "uploads.json",
            "push_subscriptions" to "push-subscriptions.json",
            "device_keys" to "encryption-keys.json",
            "recovery_keys" to "encryption-keys.json",
            "key_envelopes" to "encryption-keys.json, those for the account",
            "key_signatures" to "encryption-keys.json",
            "space_keys" to "encryption-keys.json, by the envelopes for the account",
            "chat_names" to "chat.json",
            "dav_resources" to "dav-addresses.json",
            "dav_removed" to "dav-removed.json",
        )
        val parents = db.read { connection ->
            val tables = connection.metaData.getTables(null, null, "%", arrayOf("TABLE")).use { rows -> buildList { while (rows.next()) add(rows.getString("TABLE_NAME")) } }
            tables.associateWith { table ->
                connection.metaData.getImportedKeys(null, null, table).use { rows -> buildSet { while (rows.next()) add(rows.getString("PKTABLE_NAME")) } }
            }
        }
        val about = mutableSetOf("accounts", "spaces")
        do {
            val more = about.addAll(parents.filterValues { it.any(about::contains) }.keys)
        } while (more)
        assertEquals(places.keys.sorted(), about.sorted())
    }

    private fun json(files: Map<String, String>, name: String) = KpuiJson.parseToJsonElement(files.getValue(name))

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun exportsAreLimitedPerDevice() = serverTest {
        val session = signIn()
        repeat(3) { assertEquals(HttpStatusCode.OK, client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }.status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }.status)
        clock.advance(Duration.ofMinutes(1))
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/account/export") { bearerAuth(session.accessToken) }.status)
    }

    @Test
    fun erasureRemovesTheAccountAndItsDataAtOnce() = serverTest(passkeys = TEST_PASSKEYS) {
        val alice = signIn("alice")
        val alicePhone = signIn("alice", "Laptop")
        val bob = signIn("bob")
        note(alice, "Alice's")
        note(bob, "Bob's")
        // A script's token and an open device link of Alice's go with her too.
        client.post("/api/v1/tokens") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Backup","scopes":["sync:read"],"expires_in_days":30,"password":"alice-password"}""")
        }
        client.post("/api/v1/devices/link") { bearerAuth(alice.accessToken) }
        addPasskey(alice, testAuthenticator())
        val totp = client.post("/api/v1/account/totp") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"alice-password"}""")
        }.body<TotpSetup>()
        client.post("/api/v1/account/totp/confirm") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${Totp.code(totp.secret, Totp.step(clock.instant().epochSecond))}"}""")
        }

        val wrong = erase(alice, "not-the-password")
        assertEquals(HttpStatusCode.Forbidden, wrong.status)
        assertEquals(AuthCodes.PASSWORD_MISMATCH, KpuiJson.decodeFromString(Problem.serializer(), wrong.bodyAsText()).code)

        assertEquals(HttpStatusCode.NoContent, erase(alice, "alice-password").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/account") { bearerAuth(alicePhone.accessToken) }.status, "every device is out")
        val left = db.read { connection ->
            listOf("accounts", "sessions", "spaces", "space_members", "entities", "mutation_results", "device_links", "totp", "recovery_codes", "passkeys").associateWith { table ->
                connection.queryOne("SELECT COUNT(*) FROM $table") { it.getInt(1) }
            }
        }
        // Only Bob is left: his account, session, space, membership, note and its result.
        assertEquals(mapOf("accounts" to 1, "sessions" to 1, "spaces" to 1, "space_members" to 1, "entities" to 1, "mutation_results" to 1, "device_links" to 0, "totp" to 0, "recovery_codes" to 0, "passkeys" to 0), left)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/account") { bearerAuth(bob.accessToken) }.status)
    }

    @Test
    fun guessingThePasswordOnErasureIsLimited() = serverTest {
        val session = signIn()
        repeat(6) { assertEquals(HttpStatusCode.Forbidden, erase(session, "guess-$it").status) }
        val blocked = erase(session, "alice-password")
        assertEquals(HttpStatusCode.TooManyRequests, blocked.status)
        assertEquals(ProblemCodes.RATE_LIMITED, KpuiJson.decodeFromString(Problem.serializer(), blocked.bodyAsText()).code)
    }
}
