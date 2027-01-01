package dev.kpui.backend.server

import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.blobs.Upload
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.sync.ChangeBatch
import dev.kpui.backend.sync.InvitationList
import dev.kpui.backend.sync.Member
import dev.kpui.backend.sync.MemberList
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import dev.kpui.backend.sync.SpaceCodes
import dev.kpui.backend.sync.SpaceInvitation
import dev.kpui.backend.sync.SpacePage
import dev.kpui.backend.sync.SpaceView
import dev.kpui.backend.sync.Spaces
import dev.kpui.backend.sync.SyncCodes
import io.ktor.client.call.body
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SpacesTest {
    private suspend fun ServerTest.signIn(username: String): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username.replaceFirstChar { it.uppercase() }, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.createSpace(session: SessionView, name: String = "Family"): SpaceView {
        val response = client.post("/api/v1/spaces") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"$name"}""")
        }
        assertEquals(HttpStatusCode.Created, response.status)
        return response.body()
    }

    private suspend fun ServerTest.invite(session: SessionView, space: String, role: String = "editor"): HttpResponse =
        client.post("/api/v1/spaces/$space/invitations") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"role":"$role"}""")
        }

    private suspend fun ServerTest.join(session: SessionView, token: String): HttpResponse = client.post("/api/v1/spaces/join") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"token":"$token"}""")
    }

    /** Invites [session] into [space] with [role] and joins it. */
    private suspend fun ServerTest.add(owner: SessionView, space: String, session: SessionView, role: String = "editor") {
        val token = invite(owner, space, role).body<SpaceInvitation>().token!!
        assertEquals(HttpStatusCode.OK, join(session, token).status)
    }

    private suspend fun ServerTest.setRole(session: SessionView, space: String, account: String, role: String): HttpResponse =
        client.patch("/api/v1/spaces/$space/members/$account") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"role":"$role"}""")
        }

    private suspend fun ServerTest.members(session: SessionView, space: String): Map<String, String> =
        client.get("/api/v1/spaces/$space/members") { bearerAuth(session.accessToken) }.body<MemberList>().items.associate { it.username to it.role }

    private suspend fun ServerTest.spaces(session: SessionView): List<SpaceView> =
        client.get("/api/v1/spaces") { bearerAuth(session.accessToken) }.body<SpacePage>().items

    private suspend fun ServerTest.push(session: SessionView, mutation: String): MutationResult = client.post("/api/v1/sync/push") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"mutations":[$mutation]}""")
    }.body<PushResponse>().results.single()

    private fun note(space: String, id: String, title: String, refs: List<String> = emptyList()) =
        """{"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"notes","id":"$id","op":"put",
           "base_rev":null,"payload":{"title":"$title","body":""},"blob_refs":[${refs.joinToString { "\"$it\"" }}]}"""

    private suspend fun ServerTest.pull(session: SessionView): ChangeBatch =
        client.get("/api/v1/sync/changes") { bearerAuth(session.accessToken) }.body()

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private suspend fun ServerTest.upload(session: SessionView, space: String, bytes: ByteArray): HttpResponse {
        val created = client.post("/api/v1/spaces/$space/uploads") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"sha256":"${sha256(bytes)}","size":${bytes.size}}""")
        }
        if (created.status != HttpStatusCode.Created) return created
        val upload = created.body<Upload>()
        return client.patch("/api/v1/uploads/${upload.id}") {
            bearerAuth(session.accessToken)
            header("Upload-Offset", "0")
            contentType(ContentType("application", "offset+octet-stream"))
            setBody(bytes)
        }
    }

    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    @Test
    fun aFamilySharesAListThroughSync() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val family = createSpace(alice, "Family")
        assertEquals(SpaceView(family.id, "shared", "Family", "owner"), family)

        val invitation = invite(alice, family.id).body<SpaceInvitation>()
        assertEquals("editor", invitation.role)
        val token = assertNotNull(invitation.token)
        // The list of invitations never shows a token again.
        val listed = client.get("/api/v1/spaces/${family.id}/invitations") { bearerAuth(alice.accessToken) }.body<InvitationList>().items.single()
        assertEquals(invitation.id, listed.id)
        assertNull(listed.token)

        assertEquals(SpaceView(family.id, "shared", "Family", "editor"), join(bob, token).body<SpaceView>())
        assertTrue(spaces(bob).any { it.id == family.id && it.role == "editor" })
        assertEquals(mapOf("alice" to "owner", "bob" to "editor"), members(bob, family.id))
        // An invitation is used once.
        val again = join(signIn("carol"), token)
        assertEquals(HttpStatusCode.Forbidden, again.status)
        assertEquals(SpaceCodes.INVITATION_INVALID, again.problem().code)
        assertTrue(client.get("/api/v1/spaces/${family.id}/invitations") { bearerAuth(alice.accessToken) }.body<InvitationList>().items.isEmpty())

        val milk = UUID.randomUUID().toString()
        assertEquals(MutationResult.APPLIED, push(bob, note(family.id, milk, "Milk")).status)
        assertEquals(listOf(milk), pull(alice).changes.filter { it.spaceId == family.id }.map { it.id })
        assertEquals(listOf(milk), pull(bob).changes.filter { it.spaceId == family.id }.map { it.id })
        // Bob's personal space stays his.
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/spaces/${bob.account.personalSpaceId}") { bearerAuth(alice.accessToken) }.status)
    }

    @Test
    fun aViewerReadsButNeverWrites() = serverTest {
        val alice = signIn("alice")
        val grandma = signIn("grandma")
        val album = createSpace(alice, "Album")
        val photo = Random(1).nextBytes(3000)
        assertEquals(HttpStatusCode.OK, upload(alice, album.id, photo).status)
        val entry = UUID.randomUUID().toString()
        assertEquals(MutationResult.APPLIED, push(alice, note(album.id, entry, "Holiday", listOf(sha256(photo)))).status)
        add(alice, album.id, grandma, "viewer")

        assertEquals(listOf(entry), pull(grandma).changes.filter { it.spaceId == album.id }.map { it.id })
        val download = client.get("/api/v1/spaces/${album.id}/blobs/${sha256(photo)}") { bearerAuth(grandma.accessToken) }
        assertContentEquals(photo, download.bodyAsBytes())

        val write = push(grandma, note(album.id, UUID.randomUUID().toString(), "Mine"))
        assertEquals(MutationResult.REJECTED, write.status)
        assertEquals(SyncCodes.NO_ACCESS, write.problem?.code)
        assertEquals(HttpStatusCode.Forbidden, upload(grandma, album.id, Random(2).nextBytes(10)).status)
        // Nor does a viewer manage the space.
        assertEquals(HttpStatusCode.Forbidden, invite(grandma, album.id).status)
        assertEquals(HttpStatusCode.Forbidden, setRole(grandma, album.id, grandma.account.id, "editor").status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.patch("/api/v1/spaces/${album.id}") {
                bearerAuth(grandma.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Mine"}""")
            }.status,
        )
    }

    @Test
    fun theOwnerDecidesRolesAndCanHandTheSpaceOver() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val space = createSpace(alice).id
        add(alice, space, bob, "viewer")

        assertEquals("editor", setRole(alice, space, bob.account.id, "editor").body<Member>().role)
        // The owner cannot just step down: someone must own the space.
        val stepDown = setRole(alice, space, alice.account.id, "editor")
        assertEquals(HttpStatusCode.Conflict, stepDown.status)
        assertEquals(SpaceCodes.OWNER_REQUIRED, stepDown.problem().code)
        val leave = client.delete("/api/v1/spaces/$space/members/${alice.account.id}") { bearerAuth(alice.accessToken) }
        assertEquals(SpaceCodes.OWNER_REQUIRED, leave.problem().code)

        assertEquals(HttpStatusCode.OK, setRole(alice, space, bob.account.id, "owner").status)
        assertEquals(mapOf("alice" to "editor", "bob" to "owner"), members(alice, space))
        assertEquals(HttpStatusCode.Forbidden, invite(alice, space).status)

        val renamed = client.patch("/api/v1/spaces/$space") {
            bearerAuth(bob.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"  Groceries  "}""")
        }.body<SpaceView>()
        assertEquals("Groceries", renamed.name)
        assertEquals("Groceries", client.get("/api/v1/spaces/$space") { bearerAuth(alice.accessToken) }.body<SpaceView>().name)

        assertEquals(HttpStatusCode.NotFound, setRole(bob, space, UUID.randomUUID().toString(), "viewer").status)
        assertEquals(HttpStatusCode.BadRequest, setRole(bob, space, alice.account.id, "admin").status)
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/v1/spaces") {
                bearerAuth(bob.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"   "}""")
            }.status,
        )
    }

    @Test
    fun thePersonalSpaceIsNeverShared() = serverTest {
        val alice = signIn("alice")
        val personal = alice.account.personalSpaceId
        for (response in listOf(
            invite(alice, personal),
            client.delete("/api/v1/spaces/$personal") { bearerAuth(alice.accessToken) },
            client.delete("/api/v1/spaces/$personal/members/${alice.account.id}") { bearerAuth(alice.accessToken) },
        )) {
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals(SpaceCodes.PERSONAL_SPACE, response.problem().code)
        }
        // A space that is not the account's, or no space at all, is not found.
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/spaces/not-a-uuid") { bearerAuth(alice.accessToken) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/spaces/${UUID.randomUUID()}/members") { bearerAuth(alice.accessToken) }.status)
    }

    @Test
    fun membersLeaveOrAreRemovedAndTheirStreamIsTold() = serverTest(eventsHeartbeat = 200.milliseconds) {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val carol = signIn("carol")
        val space = createSpace(alice).id
        add(alice, space, bob)
        add(alice, space, carol)
        val kept = UUID.randomUUID().toString()
        push(bob, note(space, kept, "Bob's"))

        val events = builder.createClient { install(SSE) }
        withTimeout(10.seconds) {
            events.sse("/api/v1/events", request = { bearerAuth(bob.accessToken) }) {
                // Events before the stream subscribed are lost; Bob's own new spaces show when it has.
                val warmUp = launch {
                    while (true) {
                        createSpace(bob, "Mine")
                        delay(100)
                    }
                }
                var removed = false
                // One collection of the stream: a second one would start after it was closed.
                incoming.first { event ->
                    when {
                        event.event != "spaces" -> false
                        removed -> """"space_id":"$space"""" in assertNotNull(event.data)
                        else -> {
                            warmUp.cancel()
                            removed = true
                            assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/spaces/$space/members/${bob.account.id}") { bearerAuth(alice.accessToken) }.status)
                            false
                        }
                    }
                }
            }
        }
        assertFalse(spaces(bob).any { it.id == space })
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/spaces/$space") { bearerAuth(bob.accessToken) }.status)
        assertTrue(pull(bob).changes.none { it.spaceId == space })
        // What Bob wrote stays with the space.
        assertTrue(pull(carol).changes.any { it.id == kept })

        // Carol leaves by herself; she cannot remove others.
        assertEquals(HttpStatusCode.Forbidden, client.delete("/api/v1/spaces/$space/members/${alice.account.id}") { bearerAuth(carol.accessToken) }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/spaces/$space/members/${carol.account.id}") { bearerAuth(carol.accessToken) }.status)
        assertEquals(mapOf("alice" to "owner"), members(alice, space))

        // Joining twice is refused.
        val token = invite(alice, space).body<SpaceInvitation>().token!!
        assertEquals(SpaceCodes.ALREADY_MEMBER, join(alice, token).problem().code)
    }

    @Test
    fun deletingASpaceTakesEverythingInIt() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val space = createSpace(alice).id
        add(alice, space, bob)
        val bytes = Random(4).nextBytes(1000)
        upload(bob, space, bytes)
        push(bob, note(space, UUID.randomUUID().toString(), "Photo", listOf(sha256(bytes))))

        assertEquals(HttpStatusCode.Forbidden, client.delete("/api/v1/spaces/$space") { bearerAuth(bob.accessToken) }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/spaces/$space") { bearerAuth(alice.accessToken) }.status)

        assertTrue(spaces(bob).none { it.id == space })
        assertFailsWith<NoSuchFileException> { services.blobs.open(space, sha256(bytes), 0, 1).use { it.readBytes() } }
        val left = db.read { c ->
            c.prepareStatement("SELECT COUNT(*) FROM entities WHERE space_id = ?").use { s ->
                s.setString(1, space)
                s.executeQuery().use { it.next(); it.getInt(1) }
            }
        }
        assertEquals(0, left)
    }

    @Test
    fun invitationsExpireCanBeWithdrawnAndAreKeptFromTheFull() = serverTest {
        var alice = signIn("alice")
        val space = createSpace(alice).id
        val withdrawn = invite(alice, space).body<SpaceInvitation>()
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/spaces/$space/invitations/${withdrawn.id}") { bearerAuth(alice.accessToken) }.status)
        assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/spaces/$space/invitations/${withdrawn.id}") { bearerAuth(alice.accessToken) }.status)

        val late = invite(alice, space).body<SpaceInvitation>()
        clock.advance(Duration.ofDays(8))
        alice = signIn("alice")
        val bob = signIn("bob")
        assertEquals(SpaceCodes.INVITATION_INVALID, join(bob, late.token!!).problem().code)
        assertTrue(client.get("/api/v1/spaces/$space/invitations") { bearerAuth(alice.accessToken) }.body<InvitationList>().items.isEmpty())
        // The row goes with the other expired invites, a while after its end.
        assertEquals(0, services.retention.runOnce().expired)
        clock.advance(Duration.ofDays(31))
        assertTrue(services.retention.runOnce().expired >= 1)
        assertTrue(services.spaces.invitationsBy(alice.account.id.let(UUID::fromString)).isEmpty())
    }

    @Test
    fun aSpaceHasAtMostFiftyMembers() = serverTest {
        val alice = signIn("alice")
        val space = createSpace(alice).id
        val tokens = List(Spaces.MAX_MEMBERS) { invite(alice, space).body<SpaceInvitation>().token!! }
        for (i in 1 until Spaces.MAX_MEMBERS) {
            val id = UUID.randomUUID()
            db.write { c ->
                c.prepareStatement("INSERT INTO accounts (id, username, display_name, password_hash, role, created_at) VALUES (?, ?, ?, 'x', 'member', 0)").use { s ->
                    s.setString(1, id.toString())
                    s.setString(2, "member$i")
                    s.setString(3, "Member $i")
                    s.executeUpdate()
                }
                c.prepareStatement("INSERT INTO space_members (space_id, account_id, role, joined_at) VALUES (?, ?, 'viewer', ?)").use { s ->
                    s.setString(1, space)
                    s.setString(2, id.toString())
                    s.setLong(3, i.toLong())
                    s.executeUpdate()
                }
            }
        }
        val full = join(signIn("bob"), tokens.first())
        assertEquals(HttpStatusCode.Conflict, full.status)
        assertEquals(SpaceCodes.FULL, full.problem().code)
    }

    @Test
    fun erasureHandsSharedSpacesOverAndTheExportHasThem() = serverTest {
        val alice = signIn("alice")
        val bob = signIn("bob")
        val carol = signIn("carol")
        val space = createSpace(alice).id
        add(alice, space, carol, "viewer")
        add(alice, space, bob, "editor")
        val alone = createSpace(alice, "Only mine").id
        val shared = UUID.randomUUID().toString()
        push(bob, note(space, shared, "Shared"))
        val open = invite(alice, space, "viewer").body<SpaceInvitation>()

        val export = client.post("/api/v1/account/export") { bearerAuth(alice.accessToken) }.bodyAsBytes()
        val files = buildMap {
            ZipInputStream(ByteArrayInputStream(export)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, String(zip.readBytes()))
                }
            }
        }
        assertTrue(shared in files.getValue("entities/$space.json"))
        val invitations = files.getValue("space-invitations.json")
        assertTrue(open.id in invitations)
        assertFalse(open.token!! in invitations, "the export never holds a token")

        assertEquals(
            HttpStatusCode.NoContent,
            client.delete("/api/v1/account") {
                bearerAuth(alice.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"password":"alice-password"}""")
            }.status,
        )
        // An editor comes before a viewer who joined earlier; the space and its list stay.
        assertEquals(mapOf("carol" to "viewer", "bob" to "owner"), members(bob, space))
        assertTrue(pull(carol).changes.any { it.id == shared })
        // The space only she was in went with her.
        val gone = db.read { c ->
            c.prepareStatement("SELECT COUNT(*) FROM spaces WHERE id = ?").use { s ->
                s.setString(1, alone)
                s.executeQuery().use { it.next(); it.getInt(1) }
            }
        }
        assertEquals(0, gone)
        assertEquals(ProblemCodes.NOT_FOUND, client.get("/api/v1/spaces/$alone") { bearerAuth(bob.accessToken) }.problem().code)
    }

    /** Runs [work] all at once, each on a thread of its own, and returns what became of each. */
    private suspend fun <T> atOnce(work: List<suspend () -> T>): List<Result<T>> = coroutineScope {
        work.map { async(Dispatchers.IO) { runCatching { it() } } }.awaitAll()
    }

    private val SessionView.principal get() = Principal(UUID.fromString(account.id), UUID.fromString(device.id))

    // The three below go to the services rather than through HTTP, so that the calls meet in the
    // database, and several times, since whether they meet is up to the threads. SQLite has one
    // writer, PostgreSQL has not.

    @Test
    fun oneInvitationLetsOneAccountInHoweverManyAskAtOnce() = serverTest {
        val anna = signIn("anna")
        val others = List(4) { signIn("guest$it") }
        repeat(8) {
            val space = createSpace(anna).id
            val token = invite(anna, space).body<SpaceInvitation>().token!!
            val answers = atOnce(others.map { other -> suspend { services.spaces.join(other.principal, token) } })
            assertEquals(1, answers.count { it.isSuccess }, "$answers")
            for (refused in answers.mapNotNull { it.exceptionOrNull() }) assertEquals(SpaceCodes.INVITATION_INVALID, assertIs<ProblemException>(refused).problem.code)
            assertEquals(2, members(anna, space).size)
        }
    }

    @Test
    fun aSpaceHasOneOwnerWhateverHappensDuringItsHandover() = serverTest {
        val anna = signIn("anna")
        val bob = signIn("bob")
        val cleo = signIn("cleo")
        repeat(8) {
            val space = createSpace(anna).id
            add(anna, space, bob)
            add(anna, space, cleo)
            val handovers = atOnce(listOf(bob, cleo).map { to -> suspend { services.spaces.changeRole(anna.principal, space, to.account.id, Spaces.ROLE_OWNER) } })
            assertEquals(1, handovers.count { it.isSuccess }, "$handovers")
            assertEquals(1, members(anna, space).values.count { it == Spaces.ROLE_OWNER })
        }
        repeat(8) {
            val space = createSpace(anna).id
            add(anna, space, bob)
            // Either Bob is gone first and there is nobody to hand it to, or he owns it and cannot leave.
            val answers = atOnce(
                listOf<suspend () -> Unit>(
                    { services.spaces.changeRole(anna.principal, space, bob.account.id, Spaces.ROLE_OWNER) },
                    { services.spaces.removeMember(bob.principal, space, bob.account.id) },
                ),
            )
            assertEquals(1, answers.count { it.isSuccess }, "$answers")
            assertEquals(1, members(anna, space).values.count { it == Spaces.ROLE_OWNER })
        }
    }

    @Test
    fun aSpaceGoesWithItsLastMembersEvenWhenTheyGoTogether() = serverTest {
        repeat(6) { round ->
            val pair = listOf("anna$round", "bob$round").map { signIn(it) }
            val space = createSpace(pair[0]).id
            add(pair[0], space, pair[1])
            val answers = atOnce(pair.map { suspend { services.privacy.erase(it.principal, "${it.account.username}-password") } })
            assertTrue(answers.all { it.isSuccess }, "$answers")
            assertEquals(0, db.read { connection -> connection.queryOne("SELECT COUNT(*) FROM spaces") { it.getInt(1) } })
        }
    }
}
