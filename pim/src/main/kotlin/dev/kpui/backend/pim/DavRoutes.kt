package dev.kpui.backend.pim

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Scopes
import dev.kpui.backend.auth.TokenAccess
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.decodeURLPart
import io.ktor.http.encodeURLPathPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.options
import io.ktor.server.routing.route
import org.w3c.dom.Element
import java.io.Writer
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Where CardDAV is served; the address a person gives a client is the server's own (RFC 6764). */
public const val DAV_PATH: String = "/dav"

/** The largest body of a CardDAV request: a contact with its picture, or a report on many contacts. */
public const val DAV_BODY_LIMIT: Long = 4L * 1024 * 1024

/**
 * CardDAV (RFC 6352 over WebDAV, RFC 4918) for these address books, with sync tokens (RFC 6578)
 * and making address books (RFC 5689):
 *
 * ```
 * /.well-known/carddav                                    redirects to /dav/
 * /dav/                                                   says who signed in
 * /dav/principals/{account}/                              the account: where its address books are
 * /dav/addressbooks/{account}/                            the address books of all its spaces
 * /dav/addressbooks/{account}/{address book}/             one of them
 * /dav/addressbooks/{account}/{address book}/{contact}    a vCard
 * ```
 *
 * These are not routes of the API contract: their paths, methods and bodies are the standards'.
 */
public fun AddressBooks.install(routing: Route, auth: Auth) {
    routing.route("/.well-known/carddav") {
        handle { call.respondRedirect("$DAV_PATH/", permanent = true) }
    }
    routing.route("$DAV_PATH/{path...}") {
        // Without signing in, as some clients ask first what the server can do; it says nothing
        // about anybody.
        options {
            call.header(HttpHeaders.Allow, METHODS)
            call.header("DAV", CAPABILITIES)
            call.respond(HttpStatusCode.NoContent)
        }
    }
    routing.authenticated(auth, tokens = TokenAccess.scoped(Scopes.CONTACTS_READ, Scopes.CONTACTS_WRITE), basic = true) {
        route("$DAV_PATH/{path...}") {
            handle { DavRequest(this@install, call, call.principal).answer() }
        }
    }
}

private const val METHODS = "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, PROPPATCH, REPORT, MKCOL"

/** The `DAV` header: WebDAV without locks, CardDAV, and making address books with a name. */
private const val CAPABILITIES = "1, 3, addressbook, extended-mkcol"

private fun ApplicationCall.header(name: String, value: String) = response.header(name, value)

/** What an address below [DAV_PATH] names. */
private sealed interface Resource {
    val href: String

    data object Root : Resource {
        override val href = "$DAV_PATH/"
    }

    class Account(account: String) : Resource {
        override val href = "$DAV_PATH/principals/$account/"
    }

    class Home(account: String) : Resource {
        override val href = "$DAV_PATH/addressbooks/$account/"
    }

    class AddressBook(override val href: String, val book: Book, val token: String) : Resource

    class Card(book: String, val contact: Contact) : Resource {
        override val href = "$book${contact.name.encodeURLPathPart()}"
    }
}

/** The properties a request asks for: named ones, all, or only which there are. */
private class Wanted(val names: List<Name>?, val namesOnly: Boolean = false, val addressData: Set<String>? = null) {
    /** Whether answering needs the vCards, which are read only then. */
    val vcards: Boolean get() = names.orEmpty().any { it == ADDRESS_DATA || it == CONTENT_LENGTH }

    companion object {
        val ADDRESS_DATA = Name(CARD, "address-data")
        val CONTENT_LENGTH = Name(DAV, "getcontentlength")

        /** Reads `prop`, `allprop` or `propname` in [element]; without any of them it is all. */
        fun of(element: Element?): Wanted {
            if (element?.child(DAV, "propname") != null) return Wanted(null, namesOnly = true)
            val prop = element?.child(DAV, "prop") ?: return Wanted(null)
            val data = prop.child(CARD, "address-data")?.elements?.filter { it.name == Name(CARD, "prop") }?.map { it.getAttribute("name").substringAfterLast('.').uppercase() }
            return Wanted(prop.elements.map { it.name }.distinct(), addressData = data?.takeIf { it.isNotEmpty() }?.toSet())
        }
    }
}

/** One request below [DAV_PATH] by a signed-in [principal]. */
private class DavRequest(private val books: AddressBooks, private val call: ApplicationCall, private val principal: Principal) {
    private val account = principal.accountId.toString()
    private val home = "$DAV_PATH/addressbooks/$account/"

    /** The parts of the request's path after [DAV_PATH]. */
    private val path: List<String> = parts(call.request.path()) ?: throw notFound()

    /** Whether the client asked not to be told what a resource does not have (RFC 8144). */
    private val minimal = call.request.headers.getAll("Prefer").orEmpty().any { "return=minimal" in it }

    suspend fun answer() {
        // The address books of others are not there, as everywhere in the API.
        if (path.isNotEmpty() && (path[0] !in AREAS || path.getOrNull(1) != account || path.size > if (path[0] == AREAS[0]) 2 else 4)) throw notFound()
        when (call.request.httpMethod.value) {
            "PROPFIND" -> propfind()
            "REPORT" -> report()
            "GET", "HEAD" -> get()
            "PUT" -> put()
            "DELETE" -> delete()
            "MKCOL" -> mkcol()
            "PROPPATCH" -> proppatch()
            else -> notAllowed()
        }
    }

    // ---- reading ----

    private suspend fun propfind() {
        val body = xml()
        if (body != null && body.name != Name(DAV, "propfind")) throw malformed("The body of PROPFIND must be a propfind element.")
        val wanted = Wanted.of(body)
        val children = when (call.request.headers["Depth"]?.trim()) {
            "0" -> false
            "1" -> true
            // Everything below at once: allowed to refuse (RFC 4918, 9.1), and nobody needs it.
            else -> return error(HttpStatusCode.Forbidden, Name(DAV, "propfind-finite-depth"))
        }
        when (path.size) {
            0 -> multistatus { response(Resource.Root, wanted) }
            2 -> if (path[0] == AREAS[0]) {
                multistatus { response(Resource.Account(account), wanted) }
            } else {
                val all = if (children) books.books(principal).map { described(it) } else emptyList()
                multistatus {
                    response(Resource.Home(account), wanted)
                    all.forEach { response(it, wanted) }
                }
            }
            3 -> {
                val book = book()
                val described = described(book)
                multistatus {
                    response(described, wanted)
                    if (children) contacts(book, null, wanted)
                }
            }
            else -> {
                val book = book()
                val contact = books.contact(book, path[3]) ?: throw notFound()
                multistatus { response(Resource.Card(href(book), contact), wanted) }
            }
        }
    }

    private suspend fun report() {
        val body = xml() ?: throw malformed("A REPORT needs a body.")
        if (path.size < 3) return error(HttpStatusCode.Forbidden, Name(DAV, "supported-report"))
        val book = book()
        val wanted = Wanted.of(body)
        when (body.name) {
            MULTIGET -> multiget(book, body, wanted)
            QUERY -> query(book, body, wanted)
            SYNC -> sync(book, body, wanted)
            else -> error(HttpStatusCode.Forbidden, Name(DAV, "supported-report"))
        }
    }

    /** The contacts at the addresses the client lists (RFC 6352, 8.7). */
    private suspend fun multiget(book: Book, body: Element, wanted: Wanted) {
        val hrefs = body.elements.filter { it.name == Name(DAV, "href") }.map { it.textContent.trim() }
        // By the name in this address book, so that a client gets the very address it sent back.
        val byName = hrefs.associateBy { href -> parts(runCatching { URI(href).rawPath }.getOrNull().orEmpty())?.takeIf { it.size == 4 && it.take(3) == path.take(3) }?.get(3) }
        val foreign = hrefs - byName.filterKeys { it != null }.values.toSet()
        multistatus {
            val missing = contacts(book, byName.keys.filterNotNull(), wanted)
            missing.forEach { gone(byName.getValue(it)) }
            foreign.forEach { gone(it) }
        }
    }

    /** The contacts that match a filter (RFC 6352, 8.6). */
    private suspend fun query(book: Book, body: Element, wanted: Wanted) {
        val filter = try {
            ContactFilter.of(body.child(CARD, "filter"))
        } catch (_: ContactFilter.UnknownCollation) {
            return error(HttpStatusCode.Forbidden, Name(CARD, "supported-collation"))
        }
        val limit = body.child(CARD, "limit")?.child(CARD, "nresults")?.let(::count) ?: Int.MAX_VALUE
        val base = href(book)
        multistatus {
            var found = 0
            books.forEachContact(book, null) { contact ->
                if (found <= limit && contact.vcard?.let(VCard::parse)?.let(filter::matches) == true && found++ < limit) {
                    response(Resource.Card(base, contact), wanted)
                }
            }
            if (found > limit) truncated(base)
        }
    }

    /** What changed since a token (RFC 6578). */
    private suspend fun sync(book: Book, body: Element, wanted: Wanted) {
        val token = body.child(DAV, "sync-token")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
        val limit = body.child(DAV, "limit")?.child(DAV, "nresults")?.let(::count)
        val changes = books.changes(book, token, limit) ?: return error(HttpStatusCode.Forbidden, Name(DAV, "valid-sync-token"))
        val base = href(book)
        multistatus(token = changes.token) {
            if (wanted.vcards) {
                // One that went in the meantime is reported as gone by the next sync.
                books.forEachContact(book, changes.changed.map { it.name }) { response(Resource.Card(base, it), wanted) }
            } else {
                changes.changed.forEach { response(Resource.Card(base, it), wanted) }
            }
            changes.removed.forEach { gone("$base${it.encodeURLPathPart()}") }
            if (changes.more) truncated(base)
        }
    }

    private suspend fun get() {
        if (path.size < 4) return notAllowed()
        val contact = books.contact(book(), path[3]) ?: throw notFound()
        call.header(HttpHeaders.ETag, contact.etag)
        call.header(HttpHeaders.LastModified, httpDate(contact))
        if (etags(HttpHeaders.IfNoneMatch)?.let { "*" in it || contact.etag in it } == true) return call.respond(HttpStatusCode.NotModified)
        val bytes = contact.vcard.orEmpty().toByteArray()
        if (call.request.httpMethod.value == "GET") return call.respondBytes(bytes, VCARD)
        call.respond(object : OutgoingContent.NoContent() {
            override val contentType = VCARD
            override val contentLength = bytes.size.toLong()
        })
    }

    // ---- writing ----

    private suspend fun put() {
        if (path.size < 4) return notAllowed()
        // The address book must be there first (RFC 4918, 9.7.1).
        val book = books.book(principal, path[2]) ?: throw ProblemException(Problem(title = "Conflict", status = 409, code = ProblemCodes.NOT_FOUND, detail = "There is no such address book."))
        if (!ContactsCollections.RESOURCE_NAME.matches(path[3]) || path[3].length > 255) throw malformed("A contact cannot have this name.")
        val type = call.request.headers[HttpHeaders.ContentType]?.let { runCatching { ContentType.parse(it).withoutParameters() }.getOrNull() }
        if (type != null && type !in VCARD_TYPES) return error(HttpStatusCode.UnsupportedMediaType, Name(CARD, "supported-address-data"))
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(call.receive<ByteArray>())).toString()
        } catch (_: CharacterCodingException) {
            return error(HttpStatusCode.Forbidden, Name(CARD, "valid-address-data"), "The vCard is not UTF-8.")
        }
        // The one common mistake with an error of its own: a vCard of another version is valid, but not here.
        if (VCard.parse(text)?.first("VERSION")?.let { it != VCard.VERSION } == true) {
            return error(HttpStatusCode.Forbidden, Name(CARD, "supported-address-data"), "The server takes vCard ${VCard.VERSION}.")
        }
        written(books.put(principal, book, path[3], text, expected()), book)
    }

    private suspend fun delete() {
        when (path.size) {
            3 -> written(books.deleteBook(principal, book()), book = null)
            4 -> book().let { written(books.delete(principal, it, path[3], expected()), it, etag = false) }
            else -> notAllowed()
        }
    }

    /** Makes an address book, with its name and description if the client gives them (RFC 5689). */
    private suspend fun mkcol() {
        if (path.size != 3) return if (path.size == 4) error(HttpStatusCode.Forbidden, Name(CARD, "addressbook-collection-location-ok")) else notAllowed()
        val props = xml()?.takeIf { it.name == Name(DAV, "mkcol") }?.elements.orEmpty().filter { it.name == Name(DAV, "set") }.flatMap { it.child(DAV, "prop")?.elements.orEmpty() }
        if (props.none { it.name == Name(DAV, "resourcetype") && it.child(CARD, "addressbook") != null }) {
            return error(HttpStatusCode.Forbidden, Name(DAV, "valid-resourcetype"), "Only address books can be made here.")
        }
        if (!ContactsCollections.RESOURCE_NAME.matches(path[2]) || path[2].length > 255 || '~' in path[2]) throw malformed("An address book cannot have this name.")
        val name = props.firstOrNull { it.name == DISPLAY_NAME }?.textContent?.trim()?.takeIf { it.isNotEmpty() } ?: path[2]
        val result = books.createBook(principal, path[2], name, props.firstOrNull { it.name == DESCRIPTION }?.textContent) ?: return notAllowed()
        written(result, book = null, etag = false)
    }

    /** Renames an address book or changes its description; everything else is the server's to say. */
    private suspend fun proppatch() {
        if (path.size != 3) return notAllowed()
        val book = book()
        val body = xml()?.takeIf { it.name == Name(DAV, "propertyupdate") } ?: throw malformed("The body of PROPPATCH must be a propertyupdate element.")
        val changes = LinkedHashMap<Name, String?>()
        for (part in body.elements) {
            for (prop in part.child(DAV, "prop")?.elements.orEmpty()) changes[prop.name] = if (part.name == Name(DAV, "set")) prop.textContent.trim() else null
        }
        val refused = changes.filter { (name, value) -> FIELDS[name] == null || (name == DISPLAY_NAME && value.isNullOrEmpty()) }.keys
        if (refused.isEmpty() && changes.isNotEmpty()) {
            val result = books.updateBook(principal, book, changes.entries.associate { (name, value) -> FIELDS.getValue(name) to value })
            if (result !is Written.Done) return written(result, book)
        }
        // All or nothing (RFC 4918, 9.2): one that cannot be set keeps the others from it.
        multistatus {
            element(Name(DAV, "response")) {
                dav("href", href(book))
                propstat(refused, if (refused.isEmpty()) emptySet() else changes.keys - refused, if (refused.isEmpty()) changes.keys else emptySet())
            }
        }
    }

    private fun XmlWriter.propstat(refused: Set<Name>, dependent: Set<Name>, done: Set<Name>) {
        for ((names, status) in listOf(done to OK, refused to "HTTP/1.1 403 Forbidden", dependent to "HTTP/1.1 424 Failed Dependency")) {
            if (names.isEmpty()) continue
            element(Name(DAV, "propstat")) {
                element(Name(DAV, "prop")) { names.forEach { element(it) } }
                dav("status", status)
            }
        }
    }

    private suspend fun written(result: Written, book: Book?, etag: Boolean = true) {
        when (result) {
            is Written.Done -> {
                // The text is stored as it came, which is what an ETag in this answer says.
                if (etag && book != null) call.header(HttpHeaders.ETag, result.etag)
                call.respond(if (result.created) HttpStatusCode.Created else HttpStatusCode.NoContent)
            }
            Written.PreconditionFailed -> throw ProblemException(Problem(title = "Precondition failed", status = 412, code = "dav.precondition_failed", detail = "The contact is not the version the request expects."))
            Written.NotFound -> throw notFound()
            Written.ReadOnly -> error(HttpStatusCode.Forbidden, Name(DAV, "need-privileges"))
            Written.TooLarge -> error(HttpStatusCode.Forbidden, Name(CARD, "max-resource-size"))
            is Written.Invalid -> error(HttpStatusCode.Forbidden, Name(CARD, "valid-address-data"), "The contact ${result.why}.")
            is Written.UidConflict -> error(HttpStatusCode.Forbidden, Name(CARD, "no-uid-conflict")) {
                dav("href", "${href(book!!)}${result.name.encodeURLPathPart()}")
            }
        }
    }

    // ---- the request ----

    private suspend fun xml(): Element? = parseXml(call.receive<ByteArray>())

    private suspend fun book(): Book = books.book(principal, path[2]) ?: throw notFound()

    private suspend fun described(book: Book) = Resource.AddressBook(href(book), book, books.token(book))

    private fun href(book: Book) = "$home${book.segment.encodeURLPathPart()}/"

    private fun expected() = Expected(etags(HttpHeaders.IfMatch), absent = etags(HttpHeaders.IfNoneMatch)?.contains("*") == true)

    /** The tags of an `If-Match` or `If-None-Match`; a weak one compares like any other, since the server makes none. */
    private fun etags(header: String): Set<String>? =
        call.request.headers.getAll(header)?.flatMap { it.split(',') }?.map { it.trim().removePrefix("W/") }?.toSet()

    private fun count(element: Element): Int =
        element.textContent.trim().toIntOrNull()?.takeIf { it in 1 until Int.MAX_VALUE } ?: throw malformed("nresults must be a positive number.")

    /** The parts of [path] after [DAV_PATH], decoded; null if it is no path below it. */
    private fun parts(path: String): List<String>? {
        if (path != DAV_PATH && !path.startsWith("$DAV_PATH/")) return null
        return try {
            path.removePrefix(DAV_PATH).split('/').filter { it.isNotEmpty() }.map { it.decodeURLPart() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    // ---- the answer ----

    private fun notFound() = ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND))

    private suspend fun notAllowed() {
        call.header(HttpHeaders.Allow, METHODS)
        call.respond(HttpStatusCode.MethodNotAllowed)
    }

    /** An error with the condition that does not hold (RFC 4918, 16), and [detail] for people. */
    private suspend fun error(status: HttpStatusCode, condition: Name, detail: String? = null, content: (XmlWriter.() -> Unit)? = null) {
        val text = buildString {
            XmlWriter(this).root(Name(DAV, "error")) {
                element(condition, content = content)
                if (detail != null) dav("responsedescription", detail)
            }
        }
        call.respondText(text, XML, status)
    }

    /** Answers 207 with what [content] writes, sent while it is read: an address book may be large. */
    private suspend fun multistatus(token: String? = null, content: suspend XmlWriter.() -> Unit) {
        call.header("DAV", CAPABILITIES)
        call.respondOutputStream(XML, HttpStatusCode.MultiStatus) {
            val out: Writer = bufferedWriter()
            val root = Name(DAV, "multistatus")
            val xml = XmlWriter(out)
            xml.begin(root)
            xml.content()
            if (token != null) xml.dav("sync-token", token)
            xml.end(root)
            out.flush()
        }
    }

    /** Every contact of [book] among [names] (null: all); returns the names that are not there. */
    private suspend fun XmlWriter.contacts(book: Book, names: List<String>?, wanted: Wanted): List<String> {
        val base = href(book)
        if (names != null || wanted.vcards) return books.forEachContact(book, names) { response(Resource.Card(base, it), wanted) }
        books.contacts(book).forEach { response(Resource.Card(base, it), wanted) }
        return emptyList()
    }

    private fun XmlWriter.gone(href: String) = element(Name(DAV, "response")) {
        dav("href", href)
        dav("status", "HTTP/1.1 404 Not Found")
    }

    /** Says that there is more than the client's limit allowed (RFC 6578, 3.6). */
    private fun XmlWriter.truncated(href: String) = element(Name(DAV, "response")) {
        dav("href", href)
        dav("status", "HTTP/1.1 507 Insufficient Storage")
        element(Name(DAV, "error")) { element(Name(DAV, "number-of-matches-within-limits")) }
    }

    private fun XmlWriter.response(resource: Resource, wanted: Wanted) = element(Name(DAV, "response")) {
        dav("href", resource.href)
        val names = wanted.names ?: usual(resource)
        val values = names.map { it to value(resource, it, wanted) }
        val found = values.filter { it.second != null }
        // Only what a client asked for by name can be missing.
        val missing = if (wanted.names == null) emptyList() else values.filter { it.second == null }.map { it.first }
        if (found.isNotEmpty() || missing.isEmpty() || minimal) {
            element(Name(DAV, "propstat")) {
                element(Name(DAV, "prop")) {
                    for ((name, value) in found) if (wanted.namesOnly) element(name) else element(name, content = value)
                }
                dav("status", OK)
            }
        }
        if (missing.isNotEmpty() && !minimal) {
            element(Name(DAV, "propstat")) {
                element(Name(DAV, "prop")) { missing.forEach { element(it) } }
                dav("status", "HTTP/1.1 404 Not Found")
            }
        }
    }

    /** The properties of [resource] for a client that asks for all of them. */
    private fun usual(resource: Resource): List<Name> = when (resource) {
        is Resource.AddressBook -> listOf("resourcetype", "displayname", "sync-token").map { Name(DAV, it) } + DESCRIPTION
        is Resource.Card -> listOf("resourcetype", "getetag", "getcontenttype", "getlastmodified").map { Name(DAV, it) }
        else -> listOf("resourcetype", "current-user-principal").map { Name(DAV, it) }
    }

    /** What writes the value of the property [name] of [resource], or null if it has none. */
    private fun value(resource: Resource, name: Name, wanted: Wanted): (XmlWriter.() -> Unit)? {
        if (name == Name(DAV, "current-user-principal") || name == Name(DAV, "owner") && resource is Resource.AddressBook) {
            return { dav("href", "$DAV_PATH/principals/$account/") }
        }
        return when (resource) {
            Resource.Root -> if (name == Name(DAV, "resourcetype")) collection() else null
            is Resource.Account -> when (name) {
                Name(DAV, "resourcetype") -> { { element(Name(DAV, "principal")) } }
                Name(DAV, "principal-URL") -> { { dav("href", resource.href) } }
                Name(CARD, "addressbook-home-set") -> { { dav("href", home) } }
                else -> null
            }
            is Resource.Home -> when (name) {
                Name(DAV, "resourcetype") -> collection()
                PRIVILEGES -> privileges(write = principal.scopes?.contains(Scopes.CONTACTS_WRITE) ?: true)
                else -> null
            }
            is Resource.AddressBook -> value(resource, name)
            is Resource.Card -> value(resource.contact, name, wanted)
        }
    }

    private fun value(resource: Resource.AddressBook, name: Name): (XmlWriter.() -> Unit)? = when (name) {
        Name(DAV, "resourcetype") -> collection(Name(CARD, "addressbook"))
        DISPLAY_NAME -> { { text(resource.book.name) } }
        DESCRIPTION -> resource.book.description?.let { { text(it) } }
        Name(DAV, "sync-token"), Name(CALENDAR_SERVER, "getctag") -> { { text(resource.token) } }
        PRIVILEGES -> privileges(resource.book.writable)
        Name(CARD, "max-resource-size") -> { { text(ContactsCollections.MAX_VCARD_BYTES.toString()) } }
        Name(CARD, "supported-address-data") -> { { element(Name(CARD, "address-data-type"), "content-type" to "text/vcard", "version" to VCard.VERSION) } }
        Name(CARD, "supported-collation-set") -> { { ContactFilter.COLLATIONS.forEach { element(Name(CARD, "supported-collation")) { text(it) } } } }
        Name(DAV, "supported-report-set") -> {
            {
                for (report in listOf(MULTIGET, QUERY, SYNC)) {
                    element(Name(DAV, "supported-report")) { element(Name(DAV, "report")) { element(report) } }
                }
            }
        }
        else -> null
    }

    private fun value(contact: Contact, name: Name, wanted: Wanted): (XmlWriter.() -> Unit)? = when (name) {
        Name(DAV, "resourcetype") -> { {} }
        Name(DAV, "getetag") -> { { text(contact.etag) } }
        Name(DAV, "getcontenttype") -> { { text(VCARD.toString()) } }
        Name(DAV, "getlastmodified") -> { { text(httpDate(contact)) } }
        Wanted.CONTENT_LENGTH -> contact.vcard?.let { { text(it.toByteArray().size.toString()) } }
        Wanted.ADDRESS_DATA -> contact.vcard?.let { vcard -> { text(wanted.addressData?.let { VCard.parse(vcard)?.only(it) } ?: vcard) } }
        else -> null
    }

    private fun collection(vararg more: Name): XmlWriter.() -> Unit = {
        element(Name(DAV, "collection"))
        more.forEach { element(it) }
    }

    private fun privileges(write: Boolean): XmlWriter.() -> Unit = {
        val names = if (write) listOf("read", "write", "write-properties", "write-content", "bind", "unbind") else listOf("read")
        names.forEach { element(Name(DAV, "privilege")) { element(Name(DAV, it)) } }
    }

    private fun httpDate(contact: Contact): String = DateTimeFormatter.RFC_1123_DATE_TIME.format(contact.updatedAt.atOffset(ZoneOffset.UTC))

    private companion object {
        val AREAS = listOf("principals", "addressbooks")
        const val OK = "HTTP/1.1 200 OK"
        val XML = ContentType("application", "xml").withParameter("charset", "utf-8")
        val VCARD = ContentType("text", "vcard").withParameter("charset", "utf-8")

        /** `text/vcard` and what it was called before RFC 6350. */
        val VCARD_TYPES = setOf(ContentType("text", "vcard"), ContentType("text", "x-vcard"), ContentType("text", "directory"))

        val DISPLAY_NAME = Name(DAV, "displayname")
        val DESCRIPTION = Name(CARD, "addressbook-description")
        val PRIVILEGES = Name(DAV, "current-user-privilege-set")
        val FIELDS = mapOf(DISPLAY_NAME to "name", DESCRIPTION to "description")

        val MULTIGET = Name(CARD, "addressbook-multiget")
        val QUERY = Name(CARD, "addressbook-query")
        val SYNC = Name(DAV, "sync-collection")
    }
}
