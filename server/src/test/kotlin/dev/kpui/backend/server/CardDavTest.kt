package dev.kpui.backend.server

import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.sync.ChangeBatch
import dev.kpui.backend.sync.Entity
import dev.kpui.backend.sync.MutationResult
import dev.kpui.backend.sync.PushResponse
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Contacts over CardDAV (B13): what DAVx⁵, Thunderbird or an iPhone ask, with their requests
 * written out, and that kpui's apps see the same contacts through the sync engine.
 */
class CardDavTest {
    /** A CardDAV client of one account: its username and API token, and where its address books are. */
    private inner class Client(val test: ServerTest, val username: String, val token: String, val session: SessionView) {
        val home = "/dav/addressbooks/${session.account.id}/"

        suspend fun send(method: String, path: String, body: String? = null, vararg headers: Pair<String, String>): HttpResponse = test.plainClient.request(path) {
            this.method = HttpMethod(method)
            header(HttpHeaders.Authorization, "Basic " + Base64.getEncoder().encodeToString("$username:$token".toByteArray()))
            headers.forEach { (name, value) -> header(name, value) }
            if (body != null) setBody(body.toByteArray())
        }

        suspend fun put(path: String, vcard: String, vararg headers: Pair<String, String>) = send("PUT", path, vcard, HttpHeaders.ContentType to "text/vcard; charset=utf-8", *headers)

        suspend fun propfind(path: String, depth: String, props: String, vararg headers: Pair<String, String>): List<Answer> =
            answers(send("PROPFIND", path, """<propfind xmlns="DAV:" xmlns:C="$CARD" xmlns:CS="http://calendarserver.org/ns/"><prop>$props</prop></propfind>""", "Depth" to depth, *headers))

        /** The address of the only address book, or of the one named [name]. */
        suspend fun book(name: String = "Contacts"): String = propfind(home, "1", "<displayname/>").single { it.text("displayname") == name }.href

        suspend fun sync(book: String, token: String, more: String = "", props: String = "<getetag/>"): HttpResponse =
            send("REPORT", book, """<sync-collection xmlns="DAV:" xmlns:C="$CARD"><sync-token>$token</sync-token><sync-level>1</sync-level>$more<prop>$props</prop></sync-collection>""")

        /** What a mutation over the sync engine, as kpui's apps make it, answers. */
        suspend fun push(id: String, baseRev: String, payload: String?, collection: String = "contacts", space: String = session.account.personalSpaceId): MutationResult = test.client.post("/api/v1/sync/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            val change = if (payload == null) """"op":"delete"""" else """"op":"put","payload":$payload"""
            setBody("""{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"$collection","id":"$id","base_rev":$baseRev,$change}]}""")
        }.body<PushResponse>().results.single()

        suspend fun entities(collection: String): List<Entity> =
            test.client.get("/api/v1/sync/changes?collections=$collection") { bearerAuth(session.accessToken) }.body<ChangeBatch>().changes
    }

    /** One `response` of a multistatus: its address, its status if it has one, and the properties that were found. */
    private class Answer(element: Element) {
        val href: String = element.first("href")!!.textContent
        val status: String? = element.children().firstOrNull { it.localName == "status" }?.textContent
        private val stats = element.children().filter { it.localName == "propstat" }
        val found = props("200")
        val missing = props("404").map { it.localName }

        private fun props(status: String) = stats.filter { status in it.first("status")!!.textContent }.flatMap { it.first("prop")!!.children() }

        fun prop(name: String): Element = found.firstOrNull { it.localName == name } ?: error("$href has no $name")

        fun text(name: String): String? = found.firstOrNull { it.localName == name }?.textContent
    }

    private suspend fun document(response: HttpResponse): Element {
        val text = response.bodyAsText()
        assertTrue(response.status.value in listOf(207, 403, 415), "${response.status}: $text")
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray())).documentElement
    }

    private suspend fun answers(response: HttpResponse): List<Answer> {
        assertEquals(HttpStatusCode.MultiStatus, response.status, response.bodyAsText())
        return document(response).children().filter { it.localName == "response" }.map(::Answer)
    }

    private suspend fun syncToken(response: HttpResponse): String = document(response).children().single { it.localName == "sync-token" }.textContent

    /** The name of the condition an error names. */
    private suspend fun condition(response: HttpResponse): String {
        assertEquals("error", document(response).localName)
        return document(response).children().first().localName
    }

    private suspend fun ServerTest.signIn(username: String): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.token(session: SessionView, username: String, scopes: String): String = client.post("/api/v1/tokens") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"name":"Contacts","scopes":$scopes,"expires_in_days":365,"password":"$username-password"}""")
    }.body<NewApiToken>().token

    private suspend fun ServerTest.cardDav(username: String = "alice", scopes: String = """["contacts:read","contacts:write"]"""): Client {
        val session = signIn(username)
        return Client(this, username, token(session, username, scopes), session)
    }

    private fun vcard(uid: String, name: String, more: String = "") = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:$uid\r\nFN:$name\r\nN:$name;;;;\r\n${more}END:VCARD\r\n"

    private fun quoted(text: String) = JsonPrimitive(text).toString()

    @Test
    fun aClientFindsTheAddressBookFromTheServersNameAlone() = serverTest {
        val dav = cardDav()
        val start = plainClient.config { followRedirects = false }.request("/.well-known/carddav") { method = HttpMethod("PROPFIND") }
        assertEquals(HttpStatusCode.MovedPermanently, start.status)
        val root = dav.propfind(start.headers[HttpHeaders.Location]!!, "0", "<current-user-principal/><resourcetype/>").single()
        val principal = root.prop("current-user-principal").textContent
        val home = dav.propfind(principal, "0", "<C:addressbook-home-set/>").single().prop("addressbook-home-set").textContent
        assertEquals(dav.home, home)
        val listed = dav.propfind(home, "1", "<resourcetype/><displayname/><current-user-privilege-set/><supported-report-set/><C:supported-address-data/><CS:getctag/><sync-token/>")
        assertEquals(2, listed.size, "the home and the one address book every account starts with")
        val book = listed.last()
        assertEquals(listOf("collection", "addressbook"), book.prop("resourcetype").children().map { it.localName })
        assertEquals("Contacts", book.text("displayname"))
        assertTrue(book.prop("current-user-privilege-set").children().any { it.children().single().localName == "write" })
        assertEquals("3.0", book.prop("supported-address-data").children().single().getAttribute("version"))
        assertEquals(3, book.prop("supported-report-set").children().size)
        assertEquals(book.text("sync-token"), book.text("getctag"))
        assertEquals(listOf("collection"), listed.first().prop("resourcetype").children().map { it.localName })
        // Asked again, it is still the same one.
        assertEquals(book.href, dav.book())
        val options = plainClient.request("/dav/") { method = HttpMethod.Options }
        assertTrue("addressbook" in options.headers["DAV"]!!)
    }

    @Test
    fun onlyATokenForContactsSignsIn() = serverTest {
        val dav = cardDav()
        val none = plainClient.request("/dav/") { method = HttpMethod("PROPFIND") }
        assertEquals(HttpStatusCode.Unauthorized, none.status)
        assertTrue(none.headers[HttpHeaders.WWWAuthenticate]!!.startsWith("Basic realm="))
        suspend fun with(username: String, password: String) = Client(this, username, password, dav.session).send("PROPFIND", "/dav/", null, "Depth" to "0").status
        assertEquals(HttpStatusCode.MultiStatus, with("alice", dav.token))
        assertEquals(HttpStatusCode.MultiStatus, with("Alice", dav.token))
        assertEquals(HttpStatusCode.Unauthorized, with("alice", "alice-password"), "never the account's own password")
        assertEquals(HttpStatusCode.Unauthorized, with("alice", "kpui_pat_wrong"))
        assertEquals(HttpStatusCode.Unauthorized, with("", ""))
        signIn("bob")
        assertEquals(HttpStatusCode.Unauthorized, with("bob", dav.token), "another account's name")
        assertEquals(HttpStatusCode.Forbidden, with("alice", token(dav.session, "alice", """["sync:read","sync:write"]""")))
        // And a token for contacts opens nothing else.
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/sync/changes") { bearerAuth(dav.token) }.status)
    }

    @Test
    fun aContactIsMadeReadChangedAndDeleted() = serverTest {
        val dav = cardDav()
        val address = dav.book() + "anna%20m.vcf"
        val anna = vcard("anna", "Anna & Müller <privat>", "NOTE:eins\\, zwei\r\n  weiter\r\nX-UNKNOWN;X-Y=1:bleibt\r\n")
        val made = dav.put(address, anna, HttpHeaders.IfNoneMatch to "*")
        assertEquals(HttpStatusCode.Created, made.status, made.bodyAsText())
        val etag = assertNotNull(made.headers[HttpHeaders.ETag])
        val read = dav.send("GET", address)
        assertEquals(anna, read.bodyAsBytes().decodeToString(), "byte for byte")
        assertEquals(etag, read.headers[HttpHeaders.ETag])
        assertEquals("text/vcard", read.contentType()?.withoutParameters().toString())
        val head = dav.send("HEAD", address)
        assertEquals(anna.toByteArray().size.toString(), head.headers[HttpHeaders.ContentLength])
        assertEquals(HttpStatusCode.NotModified, dav.send("GET", address, null, HttpHeaders.IfNoneMatch to etag).status)

        val listed = dav.propfind(dav.book(), "1", "<getetag/><getcontentlength/><resourcetype/>").last()
        assertEquals(address, listed.href)
        assertEquals(etag, listed.text("getetag"))
        assertEquals(anna.toByteArray().size.toString(), listed.text("getcontentlength"))

        assertEquals(HttpStatusCode.PreconditionFailed, dav.put(address, anna, HttpHeaders.IfNoneMatch to "*").status)
        assertEquals(HttpStatusCode.PreconditionFailed, dav.put(address, anna, HttpHeaders.IfMatch to "\"999\"").status)
        val changed = dav.put(address, vcard("anna", "Anna Meier"), HttpHeaders.IfMatch to etag)
        assertEquals(HttpStatusCode.NoContent, changed.status)
        assertNotEquals(etag, changed.headers[HttpHeaders.ETag])
        assertEquals(HttpStatusCode.PreconditionFailed, dav.send("DELETE", address, null, HttpHeaders.IfMatch to etag).status)
        assertEquals(HttpStatusCode.NoContent, dav.send("DELETE", address).status)
        assertEquals(HttpStatusCode.NotFound, dav.send("GET", address).status)
        assertEquals(HttpStatusCode.NotFound, dav.send("DELETE", address).status)
        // The same address again, as a client does that undoes a deletion.
        assertEquals(HttpStatusCode.Created, dav.put(address, anna, HttpHeaders.IfNoneMatch to "*").status)
        assertEquals(anna, dav.send("GET", address).bodyAsText())
    }

    @Test
    fun aClientLearnsWhatChangedAndNothingElse() = serverTest {
        val dav = cardDav()
        val book = dav.book()
        for (name in listOf("a", "b", "c")) dav.put("$book$name.vcf", vcard(name, name))
        val first = dav.sync(book, "")
        assertEquals(listOf("a", "b", "c").map { "$book$it.vcf" }, answers(first).map { it.href })
        val token = syncToken(first)
        assertEquals(token, dav.propfind(book, "0", "<sync-token/>").single().text("sync-token"))

        // A note in the same space is none of an address book's business.
        dav.push(UUID.randomUUID().toString(), "null", """{"title":"x","body":""}""", collection = "notes")
        assertEquals(token, dav.propfind(book, "0", "<sync-token/>").single().text("sync-token"))
        assertEquals(token, syncToken(dav.sync(book, token)))

        dav.put("${book}b.vcf", vcard("b", "Bert"))
        dav.send("DELETE", "${book}a.vcf")
        dav.put("${book}d.vcf", vcard("d", "d"))
        dav.send("DELETE", "${book}d.vcf")
        val next = dav.sync(book, token, props = "<getetag/><C:address-data/>")
        val changes = answers(next)
        assertEquals(setOf("${book}a.vcf", "${book}b.vcf", "${book}d.vcf"), changes.map { it.href }.toSet())
        assertEquals(vcard("b", "Bert"), changes.single { it.href.endsWith("b.vcf") }.text("address-data"), "line ends included")
        assertTrue(changes.filter { "404" in it.status.orEmpty() }.map { it.href.last() }.size == 2)
        assertEquals(emptyList(), answers(dav.sync(book, syncToken(next))))

        // In steps of two, a client with little memory gets every change once.
        val seen = mutableListOf<String>()
        var position = token
        repeat(2) { round ->
            val part = dav.sync(book, position, "<limit><nresults>2</nresults></limit>")
            val all = answers(part)
            assertEquals(round == 0, all.any { "507" in it.status.orEmpty() })
            seen += all.filter { "507" !in it.status.orEmpty() }.map { it.href }
            position = syncToken(part)
        }
        assertEquals(changes.map { it.href }.sorted(), seen.sorted())
        assertEquals(syncToken(next), position)

        for (bad in listOf("garbage", token.replaceAfterLast(':', "99999"), "urn:kpui:sync:${UUID.randomUUID()}:1")) {
            assertEquals("valid-sync-token", condition(dav.sync(book, bad)))
        }
    }

    @Test
    fun anOldTokenStartsAnewOnceTheDeletionsAreForgotten() = serverTest {
        val dav = cardDav()
        val book = dav.book()
        dav.put("${book}a.vcf", vcard("a", "a"))
        val old = syncToken(dav.sync(book, ""))
        dav.send("DELETE", "${book}a.vcf")
        val fresh = syncToken(dav.sync(book, old))
        clock.advance(Duration.ofDays(181))
        services.retention.runOnce()
        assertEquals("valid-sync-token", condition(dav.sync(book, old)))
        assertEquals(emptyList(), answers(dav.sync(book, fresh)))
        assertEquals(emptyList(), answers(dav.sync(book, "")))
        assertFalse("contacts-removed.json" in services.addressBooks.exportFiles(UUID.fromString(dav.session.account.id)))
    }

    @Test
    fun reportsFindContactsByAddressAndByName() = serverTest {
        val dav = cardDav()
        val book = dav.book()
        dav.put("${book}a%2Bb.vcf", vcard("a", "Anna Müller"))
        dav.put("${book}b.vcf", vcard("b", "Bert"))
        val asked = answers(
            dav.send(
                "REPORT", book,
                """<C:addressbook-multiget xmlns="DAV:" xmlns:C="$CARD"><prop><getetag/><C:address-data><C:prop name="FN"/></C:address-data></prop>
                   <href>https://example.org${book}a%2Bb.vcf</href><href>${book}none.vcf</href><href>/elsewhere</href></C:addressbook-multiget>""",
            ),
        )
        assertEquals("BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Anna Müller\r\nEND:VCARD\r\n", asked.first().text("address-data"))
        assertEquals(setOf("${book}none.vcf", "/elsewhere"), asked.filter { "404" in it.status.orEmpty() }.map { it.href }.toSet())

        suspend fun query(filter: String, limit: String = "") = dav.send(
            "REPORT", book,
            """<C:addressbook-query xmlns="DAV:" xmlns:C="$CARD"><prop><getetag/></prop><C:filter>$filter</C:filter>$limit</C:addressbook-query>""",
        )
        assertEquals(listOf("${book}b.vcf"), answers(query("""<C:prop-filter name="FN"><C:text-match>bER</C:text-match></C:prop-filter>""")).map { it.href })
        assertEquals(2, answers(query("")).size)
        val limited = answers(query("", "<C:limit><C:nresults>1</C:nresults></C:limit>"))
        assertEquals(listOf(null, "HTTP/1.1 507 Insufficient Storage"), limited.map { it.status })
        assertEquals("supported-collation", condition(query("""<C:prop-filter name="FN"><C:text-match collation="i;x">a</C:text-match></C:prop-filter>""")))
        assertEquals("supported-report", condition(dav.send("REPORT", book, """<expand-property xmlns="DAV:"/>""")))
    }

    @Test
    fun whatCannotBeStoredIsRefusedWithItsReason() = serverTest {
        val dav = cardDav()
        val book = dav.book()
        dav.put("${book}a.vcf", vcard("a", "a"))
        assertEquals("no-uid-conflict", condition(dav.put("${book}b.vcf", vcard("a", "b"))))
        assertEquals("no-uid-conflict", condition(dav.put("${book}a.vcf", vcard("other", "a"))))
        assertEquals("supported-address-data", condition(dav.put("${book}c.vcf", vcard("c", "c").replace("3.0", "4.0"))))
        assertEquals("valid-address-data", condition(dav.put("${book}c.vcf", vcard("c", "c") + vcard("d", "d"))))
        assertEquals("valid-address-data", condition(dav.put("${book}c.vcf", "hello")))
        assertEquals("max-resource-size", condition(dav.put("${book}c.vcf", vcard("c", "c", "NOTE:${"x".repeat(1_900_000)}\r\n"))))
        assertEquals("supported-address-data", condition(dav.send("PUT", "${book}c.vcf", "{}", HttpHeaders.ContentType to "application/json")))
        assertEquals(HttpStatusCode.Conflict, dav.put("${dav.home}none/c.vcf", vcard("c", "c")).status)
        assertEquals(HttpStatusCode.PayloadTooLarge, dav.put("${book}c.vcf", "x".repeat(5_000_000)).status)
        assertEquals(1, dav.entities("contacts").size)
        // A picture of a megabyte is fine.
        val large = vcard("p", "p", "PHOTO;ENCODING=b;TYPE=JPEG:${"A".repeat(1_400_000)}\r\n")
        assertEquals(HttpStatusCode.Created, dav.put("${book}p.vcf", large).status)
        assertEquals(large, dav.send("GET", "${book}p.vcf").bodyAsText())

        assertEquals(HttpStatusCode.BadRequest, dav.send("PROPFIND", book, "<propfind", "Depth" to "0").status)
        assertEquals(HttpStatusCode.BadRequest, dav.send("PROPFIND", book, "<!DOCTYPE a><propfind xmlns=\"DAV:\"/>", "Depth" to "0").status)
        assertEquals("propfind-finite-depth", condition(dav.send("PROPFIND", dav.home, null, "Depth" to "infinity")))
        assertEquals(HttpStatusCode.MethodNotAllowed, dav.send("LOCK", book).status)
        assertEquals(HttpStatusCode.MethodNotAllowed, dav.send("GET", book).status)
    }

    @Test
    fun unknownPropertiesAreNamedUnlessTheClientDoesNotCare() = serverTest {
        val dav = cardDav()
        val ask = """<displayname/><x:color xmlns:x="urn:x&amp;y"/><getetag/>"""
        assertEquals(listOf("color", "getetag"), dav.propfind(dav.book(), "0", ask).single().missing)
        val minimal = dav.propfind(dav.book(), "0", ask, "Prefer" to "return=minimal").single()
        assertEquals(emptyList(), minimal.missing)
        assertEquals("Contacts", minimal.text("displayname"))
        // Without a body, a client gets the usual ones.
        val all = answers(dav.send("PROPFIND", dav.book(), null, "Depth" to "0")).single()
        assertTrue(all.found.map { it.localName }.containsAll(listOf("resourcetype", "displayname")))
        assertEquals(emptyList(), all.missing)
        val names = answers(dav.send("PROPFIND", dav.book(), """<propfind xmlns="DAV:"><propname/></propfind>""", "Depth" to "0")).single()
        assertEquals("", names.text("displayname"))
    }

    @Test
    fun addressBooksAreMadeRenamedAndDeleted() = serverTest {
        val dav = cardDav()
        dav.book()
        val club = "${dav.home}club/"
        fun body(type: String) = """<mkcol xmlns="DAV:" xmlns:C="$CARD"><set><prop><resourcetype><collection/>$type</resourcetype><displayname>Verein</displayname>
            <C:addressbook-description>Alle</C:addressbook-description></prop></set></mkcol>"""
        assertEquals("valid-resourcetype", condition(dav.send("MKCOL", club, body(""))))
        assertEquals("valid-resourcetype", condition(dav.send("MKCOL", club)))
        assertEquals(HttpStatusCode.Created, dav.send("MKCOL", club, body("<C:addressbook/>")).status)
        assertEquals(HttpStatusCode.MethodNotAllowed, dav.send("MKCOL", club, body("<C:addressbook/>")).status)
        assertEquals(club, dav.book("Verein"))

        suspend fun patch(props: String) = answers(dav.send("PROPPATCH", club, """<propertyupdate xmlns="DAV:" xmlns:C="$CARD"><set><prop>$props</prop></set></propertyupdate>""")).single()
        assertEquals("", patch("<displayname>Chor</displayname>").text("displayname"))
        assertEquals("Alle", dav.propfind(club, "0", "<displayname/><C:addressbook-description/>").single().text("addressbook-description"))
        // One property that cannot be set keeps the other from being set.
        assertEquals(emptyList(), patch("""<displayname>Nein</displayname><x:color xmlns:x="urn:x">red</x:color>""").found)
        assertEquals(club, dav.book("Chor"))

        dav.put("${club}a.vcf", vcard("a", "a"))
        assertEquals(HttpStatusCode.NoContent, dav.send("DELETE", club).status)
        assertEquals(HttpStatusCode.NotFound, dav.send("PROPFIND", club, null, "Depth" to "0").status)
        assertEquals(emptyList(), dav.entities("contacts"), "its contacts went with it")
        // The last one, too, and it does not come back by itself.
        assertEquals(HttpStatusCode.NoContent, dav.send("DELETE", dav.book()).status)
        assertEquals(1, dav.propfind(dav.home, "1", "<displayname/>").size)
    }

    @Test
    fun appsAndClientsSeeTheSameContacts() = serverTest {
        val dav = cardDav()
        val book = dav.book()
        val bookId = dav.entities("address_books").single().id
        dav.put("${book}anna.vcf", vcard("anna", "Anna"))
        val anna = dav.entities("contacts").single()
        val payload = anna.payload!!.jsonObject
        assertEquals(vcard("anna", "Anna"), payload["vcard"]!!.jsonPrimitive.content)
        assertEquals(bookId, payload["address_book_id"]!!.jsonPrimitive.content)
        assertTrue(payload["field_clock"]!!.jsonObject["vcard"]!!.jsonPrimitive.content.matches(Regex("[0-9]{13}-[0-9]{4}-.*")))
        val token = syncToken(dav.sync(book, ""))

        // The app edits that one and makes another offline, which gets its id as its address.
        val edited = """{"address_book_id":"$bookId","resource_name":"anna.vcf","vcard":${quoted(vcard("anna", "Anna Meier"))},"field_clock":{"vcard":"9999999999999-0007-x"}}"""
        assertEquals(MutationResult.APPLIED, dav.push(anna.id, "${anna.rev}", edited).status)
        val bert = UUID.randomUUID().toString()
        dav.push(bert, "null", """{"address_book_id":"$bookId","vcard":${quoted(vcard("bert", "Bert"))}}""")
        assertEquals(listOf("${book}anna.vcf", "$book$bert.vcf"), answers(dav.sync(book, token)).map { it.href })
        assertEquals(vcard("bert", "Bert"), dav.send("GET", "$book$bert.vcf").bodyAsText())

        // A client's change keeps what else the app stored, and its clock is the later one.
        dav.put("${book}anna.vcf", vcard("anna", "Anna Huber"))
        val clock = dav.entities("contacts").single { it.id == anna.id }.payload!!.jsonObject["field_clock"]!!.jsonObject["vcard"]!!.jsonPrimitive.content
        assertTrue(clock > "9999999999999-0007-x" && clock.startsWith("9999999999999-0008-"), clock)

        // Moved to another address book, it is gone from the first, also where the name is taken.
        val club = UUID.randomUUID().toString()
        dav.push(club, "null", """{"name":"Verein"}""", collection = "address_books")
        val clubHref = dav.book("Verein")
        assertEquals("${dav.home}$club/", clubHref)
        dav.put("${clubHref}anna.vcf", vcard("other", "Andere Anna"))
        val before = syncToken(dav.sync(book, ""))
        dav.push(anna.id, "\"*\"", edited.replace(bookId, club))
        val gone = answers(dav.sync(book, before)).single()
        assertEquals("${book}anna.vcf", gone.href)
        assertTrue("404" in gone.status.orEmpty())
        assertEquals(vcard("anna", "Anna Meier"), dav.send("GET", "$clubHref${anna.id}.vcf").bodyAsText())
        // The free address takes a new contact, although the one that left had it before.
        assertEquals(HttpStatusCode.Created, dav.put("${book}anna.vcf", vcard("anna", "Neue Anna")).status)
        assertEquals(4, dav.entities("contacts").size)
    }

    @Test
    fun twoClientsMakingTheSameContactAtOnceMakeOne() = serverTest {
        val dav = cardDav()
        val address = dav.book() + "a.vcf"
        repeat(20) {
            val statuses = coroutineScope {
                (1..6).map { n -> async { dav.put(address, vcard("a", "Anna $n"), HttpHeaders.IfNoneMatch to "*").status } }.awaitAll()
            }
            assertEquals(1, statuses.count { it == HttpStatusCode.Created }, "$statuses")
            assertEquals(5, statuses.count { it == HttpStatusCode.PreconditionFailed }, "$statuses")
            assertEquals(1, dav.entities("contacts").size)
            dav.send("DELETE", address)
        }
    }

    @Test
    fun sharedAddressBooksAreThereForTheirMembersOnly() = serverTest {
        val alice = cardDav()
        val bob = cardDav("bob")
        val eve = cardDav("eve")
        val space = client.post("/api/v1/spaces") {
            bearerAuth(alice.session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Familie"}""")
        }.body<dev.kpui.backend.sync.SpaceView>().id
        val invitation = client.post("/api/v1/spaces/$space/invitations") {
            bearerAuth(alice.session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"role":"viewer"}""")
        }.body<dev.kpui.backend.sync.SpaceInvitation>().token
        client.post("/api/v1/spaces/join") {
            bearerAuth(bob.session.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"token":"$invitation"}""")
        }
        // The name of a shared address book never decides its address.
        val id = UUID.randomUUID().toString()
        alice.push(id, "null", """{"name":"Familie","resource_name":"trap"}""", "address_books", space)
        val family = alice.book("Familie")
        assertEquals("${alice.home}$space~$id/", family)
        assertEquals(HttpStatusCode.Created, alice.put("${family}oma.vcf", vcard("oma", "Oma")).status)

        val seen = bob.book("Familie")
        assertEquals(vcard("oma", "Oma"), bob.send("GET", "${seen}oma.vcf").bodyAsText())
        val privileges = bob.propfind(seen, "0", "<current-user-privilege-set/>").single().prop("current-user-privilege-set").children()
        assertEquals(listOf("read"), privileges.map { it.children().single().localName })
        assertEquals("need-privileges", condition(bob.put("${seen}opa.vcf", vcard("opa", "Opa"))))
        assertEquals("need-privileges", condition(bob.send("DELETE", "${seen}oma.vcf")))
        assertEquals("need-privileges", condition(bob.send("DELETE", seen)))

        assertEquals(2, eve.propfind(eve.home, "1", "<displayname/>").size)
        for (path in listOf(family, "${family}oma.vcf", alice.home, family.replace(alice.session.account.id, eve.session.account.id))) {
            assertEquals(HttpStatusCode.NotFound, eve.send("PROPFIND", path, null, "Depth" to "0").status, path)
        }
        val gets = eve.send("GET", "${family}oma.vcf")
        assertEquals(HttpStatusCode.NotFound, gets.status)
    }

    @Test
    fun aReadingTokenChangesNothing() = serverTest {
        val session = signIn("alice")
        val reader = Client(this, "alice", token(session, "alice", """["contacts:read"]"""), session)
        // It does not even make the first address book.
        assertEquals(1, reader.propfind(reader.home, "1", "<displayname/>").size)
        val writer = cardDav()
        val book = writer.book()
        writer.put("${book}a.vcf", vcard("a", "a"))
        assertEquals(HttpStatusCode.OK, reader.send("GET", "${book}a.vcf").status)
        val privileges = reader.propfind(book, "0", "<current-user-privilege-set/>").single().prop("current-user-privilege-set").children()
        assertEquals(1, privileges.size)
        for (method in listOf("PUT", "DELETE", "MKCOL", "PROPPATCH")) {
            assertEquals(HttpStatusCode.Forbidden, reader.send(method, "${book}a.vcf", vcard("a", "b")).status, method)
        }
    }

    @Test
    fun theExportHasContactsAndErasingTheAccountTakesThemAlong() = serverTest {
        val dav = cardDav()
        val book = dav.book()
        dav.put("${book}anna.vcf", vcard("anna", "Anna"))
        dav.put("${book}bert.vcf", vcard("bert", "Bert"))
        dav.send("DELETE", "${book}bert.vcf")
        val zip = client.post("/api/v1/account/export") { bearerAuth(dav.session.accessToken) }.bodyAsBytes()
        val files = ZipInputStream(ByteArrayInputStream(zip)).use { input ->
            generateSequence { input.nextEntry }.associate { it.name to input.readBytes().decodeToString() }
        }
        assertTrue("FN:Anna" in files.getValue("entities/${dav.session.account.personalSpaceId}.json"))
        assertTrue("bert.vcf" in files.getValue("contacts-removed.json"))

        services.privacy.erase(services.auth.authenticate(dav.session.accessToken), "alice-password")
        db.read { connection ->
            for (table in listOf("dav_resources", "dav_removed", "entities")) {
                connection.createStatement().use { statement -> statement.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); assertEquals(0, it.getInt(1), table) } }
            }
        }
        assertEquals(HttpStatusCode.Unauthorized, dav.send("PROPFIND", "/dav/", null, "Depth" to "0").status)
    }

    private companion object {
        const val CARD = "urn:ietf:params:xml:ns:carddav"

        fun Element.children(): List<Element> = generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().toList()

        fun Element.first(name: String): Element? = children().firstOrNull { it.localName == name }
    }
}
