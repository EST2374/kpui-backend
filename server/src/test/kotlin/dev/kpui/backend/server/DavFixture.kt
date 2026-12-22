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
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonPrimitive
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the tests of CardDAV and CalDAV share: a plain client that writes its requests out, and reads the answers. */
abstract class DavFixture(
    private val area: String,
    private val namespace: String,
    private val mediaType: String,
    /** The name of the address book or calendar every account starts with. */
    private val first: String,
    private val items: String,
    private val scope: String,
) {
    /** A DAV client of one account: its username and API token, and where its address books or calendars are. */
    protected inner class Client(val test: ServerTest, val username: String, val token: String, val session: SessionView) {
        val home = "/dav/$area/${session.account.id}/"

        suspend fun send(method: String, path: String, body: String? = null, vararg headers: Pair<String, String>): HttpResponse = test.plainClient.request(path) {
            this.method = HttpMethod(method)
            header(HttpHeaders.Authorization, "Basic " + Base64.getEncoder().encodeToString("$username:$token".toByteArray()))
            headers.forEach { (name, value) -> header(name, value) }
            if (body != null) setBody(body.toByteArray())
        }

        suspend fun put(path: String, text: String, vararg headers: Pair<String, String>) = send("PUT", path, text, HttpHeaders.ContentType to "$mediaType; charset=utf-8", *headers)

        suspend fun propfind(path: String, depth: String, props: String, vararg headers: Pair<String, String>): List<Answer> =
            answers(send("PROPFIND", path, """<propfind xmlns="DAV:" xmlns:C="$namespace" xmlns:CS="http://calendarserver.org/ns/"><prop>$props</prop></propfind>""", "Depth" to depth, *headers))

        /** The address of the first address book or calendar, or of the one named [name]. */
        suspend fun book(name: String = first): String = propfind(home, "1", "<displayname/>").single { it.text("displayname") == name }.href

        suspend fun sync(book: String, token: String, more: String = "", props: String = "<getetag/>"): HttpResponse =
            send("REPORT", book, """<sync-collection xmlns="DAV:" xmlns:C="$namespace"><sync-token>$token</sync-token><sync-level>1</sync-level>$more<prop>$props</prop></sync-collection>""")

        /** What a mutation over the sync engine, as kpui's apps make it, answers. */
        suspend fun push(id: String, baseRev: String, payload: String?, collection: String = items, space: String = session.account.personalSpaceId): MutationResult = test.client.post("/api/v1/sync/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            val change = if (payload == null) """"op":"delete"""" else """"op":"put","payload":$payload"""
            setBody("""{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"$collection","id":"$id","base_rev":$baseRev,$change}]}""")
        }.body<PushResponse>().results.single()

        suspend fun entities(collection: String): List<Entity> =
            test.client.get("/api/v1/sync/changes?collections=$collection") { bearerAuth(session.accessToken) }.body<ChangeBatch>().changes
    }

    /** One `response` of a multistatus: its address, its status if it has one, and the properties that were found. */
    protected class Answer(element: Element) {
        val href: String = element.first("href")!!.textContent
        val status: String? = element.children().firstOrNull { it.localName == "status" }?.textContent
        private val stats = element.children().filter { it.localName == "propstat" }
        val found = props("200")
        val missing = props("404").map { it.localName }

        private fun props(status: String) = stats.filter { status in it.first("status")!!.textContent }.flatMap { it.first("prop")!!.children() }

        fun prop(name: String): Element = found.firstOrNull { it.localName == name } ?: error("$href has no $name")

        fun text(name: String): String? = found.firstOrNull { it.localName == name }?.textContent
    }

    protected suspend fun document(response: HttpResponse): Element {
        val text = response.bodyAsText()
        assertTrue(response.status.value in listOf(207, 403, 415), "${response.status}: $text")
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray())).documentElement
    }

    protected suspend fun answers(response: HttpResponse): List<Answer> {
        assertEquals(HttpStatusCode.MultiStatus, response.status, response.bodyAsText())
        return document(response).children().filter { it.localName == "response" }.map(::Answer)
    }

    protected suspend fun syncToken(response: HttpResponse): String = document(response).children().single { it.localName == "sync-token" }.textContent

    /** The name of the condition an error names. */
    protected suspend fun condition(response: HttpResponse): String {
        assertEquals("error", document(response).localName)
        return document(response).children().first().localName
    }

    protected suspend fun ServerTest.signIn(username: String): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"Phone","platform":"android"}}""")
        }.body()
    }

    protected suspend fun ServerTest.token(session: SessionView, username: String, scopes: String): String = client.post("/api/v1/tokens") {
        bearerAuth(session.accessToken)
        contentType(ContentType.Application.Json)
        setBody("""{"name":"DAV","scopes":$scopes,"expires_in_days":365,"password":"$username-password"}""")
    }.body<NewApiToken>().token

    protected suspend fun ServerTest.dav(username: String = "alice", scopes: String = """["$scope:read","$scope:write"]"""): Client {
        val session = signIn(username)
        return Client(this, username, token(session, username, scopes), session)
    }

    protected fun quoted(text: String) = JsonPrimitive(text).toString()

    protected companion object {
        fun Element.children(): List<Element> = generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().toList()

        fun Element.first(name: String): Element? = children().firstOrNull { it.localName == name }
    }
}
