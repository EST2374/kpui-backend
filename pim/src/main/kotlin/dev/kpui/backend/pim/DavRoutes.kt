package dev.kpui.backend.pim

import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.TokenAccess
import dev.kpui.backend.auth.authenticated
import dev.kpui.backend.auth.principal
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.Validation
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.w3c.dom.Element
import java.io.Writer
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Where CardDAV and CalDAV are served; the address a person gives a client is the server's own (RFC 6764). */
public const val DAV_PATH: String = "/dav"

/** The largest body of a DAV request: a contact with its picture, or a report on many contacts. */
public const val DAV_BODY_LIMIT: Long = 4L * 1024 * 1024

/**
 * CardDAV (RFC 6352) and CalDAV (RFC 4791) over WebDAV (RFC 4918) for what is in this store,
 * with sync tokens (RFC 6578) and making address books and calendars (RFC 5689):
 *
 * ```
 * /.well-known/carddav, /.well-known/caldav               redirect to /dav/
 * /dav/                                                   says who signed in
 * /dav/principals/{account}/                              the account: where its address books and calendars are
 * /dav/addressbooks/{account}/                            the address books of all its spaces
 * /dav/addressbooks/{account}/{address book}/             one of them
 * /dav/addressbooks/{account}/{address book}/{contact}    a vCard
 * /dav/calendars/{account}/{calendar}/{item}              the same for calendars: an event or a task
 * ```
 *
 * These are not routes of the API contract: their paths, methods and bodies are the standards'.
 */
public fun DavStore.install(routing: Route, auth: Auth) {
    for (service in listOf("carddav", "caldav")) {
        routing.route("/.well-known/$service") {
            handle { call.respondRedirect("$DAV_PATH/", permanent = true) }
        }
    }
    routing.dav(this, auth, "$DAV_PATH/{path...}", null, TokenAccess.readingWithAnyOf(*DavKind.entries.map { it.read }.toTypedArray()))
    for (kind in DavKind.entries) routing.dav(this, auth, "$DAV_PATH/${kind.area}/{path...}", kind, TokenAccess.scoped(kind.read, kind.write))
}

private fun Route.dav(store: DavStore, auth: Auth, path: String, kind: DavKind?, tokens: TokenAccess) {
    route(path) {
        // Without signing in, as some clients ask first what the server can do; it says nothing
        // about anybody.
        options {
            call.header(HttpHeaders.Allow, METHODS)
            call.header("DAV", CAPABILITIES)
            call.respond(HttpStatusCode.NoContent)
        }
    }
    authenticated(auth, tokens = tokens, basic = true) {
        route(path) {
            handle { DavRequest(store, kind, call, call.principal).answer() }
        }
    }
}

private const val METHODS = "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, PROPPATCH, REPORT, MKCOL, MKCALENDAR"

/** The `DAV` header: WebDAV without locks, CardDAV, CalDAV, and making address books with a name. */
private const val CAPABILITIES = "1, 3, addressbook, calendar-access, extended-mkcol"

private fun ApplicationCall.header(name: String, value: String) = response.header(name, value)

/** The part of the address below which the accounts are. */
private const val PRINCIPALS = "principals"

/** What an address below [DAV_PATH] names. */
private sealed interface Resource {
    val href: String

    data object Root : Resource {
        override val href = "$DAV_PATH/"
    }

    class Account(account: String) : Resource {
        override val href = "$DAV_PATH/$PRINCIPALS/$account/"
    }

    class Home(override val href: String) : Resource

    class Collection(override val href: String, val container: Container, val token: String) : Resource

    /** An [item] of [container], whose address is [base]. */
    class Entry(base: String, val container: Container, val item: Item) : Resource {
        override val href = "$base${item.name.encodeURLPathPart()}"
    }
}

/** The properties a request asks for: named ones, all, or only which there are. */
private class Wanted(val names: List<Name>?, val namesOnly: Boolean = false, val properties: Set<String>? = null, val expand: TimeRange? = null) {
    /** Whether answering needs the texts of the items, which are read only then. */
    val texts: Boolean get() = names.orEmpty().any { it == CONTENT_LENGTH || it in DATA }

    companion object {
        val CONTENT_LENGTH = Name(DAV, "getcontentlength")
        private val DATA = DavKind.entries.map { it.name(it.data) }

        /**
         * Reads `prop`, `allprop` or `propname` in [element]; without any of them it is all.
         * Of a vCard a client may ask for some properties, of a series for its occurrences in a
         * range. An iCalendar object comes whole even if only parts of it are asked for, as in
         * other servers: the rest does no harm.
         */
        fun of(element: Element?): Wanted {
            if (element?.child(DAV, "propname") != null) return Wanted(null, namesOnly = true)
            val prop = element?.child(DAV, "prop") ?: return Wanted(null)
            val properties = prop.child(CARD, "address-data")?.elements?.filter { it.name == Name(CARD, "prop") }?.map { it.getAttribute("name").substringAfterLast('.').uppercase() }
            val expand = prop.child(CAL, "calendar-data")?.child(CAL, "expand")?.let { TimeRange.of(it) ?: throw malformed("expand needs a start and an end in UTC.") }
            return Wanted(prop.elements.map { it.name }.distinct(), properties = properties?.takeIf { it.isNotEmpty() }?.toSet(), expand = expand)
        }
    }
}

/** One request below [DAV_PATH] by a signed-in [principal]: for [area], or for the account itself (null). */
private class DavRequest(private val store: DavStore, private val area: DavKind?, private val call: ApplicationCall, private val principal: Principal) {
    private val account = principal.accountId.toString()

    /** What the request is about; only asked where the address is in an area. */
    private val kind: DavKind get() = area ?: throw notFound()

    /** The parts of the request's path after [DAV_PATH]. */
    private val path: List<String> = call.request.path().let { parts(it) ?: throw if ("%00" in it) malformed("Nothing can have this name.") else notFound() }

    /** Whether the client asked not to be told what a resource does not have (RFC 8144). */
    private val minimal = call.request.headers.getAll("Prefer").orEmpty().any { "return=minimal" in it }

    suspend fun answer() {
        // What others have is not there, as everywhere in the API.
        if (path.isNotEmpty() && (path[0] != (area?.area ?: PRINCIPALS) || path.getOrNull(1) != account || path.size > if (area == null) 2 else 4)) throw notFound()
        when (call.request.httpMethod.value) {
            "PROPFIND" -> propfind()
            "REPORT" -> report()
            "GET", "HEAD" -> get()
            "PUT" -> put()
            "DELETE" -> delete()
            "MKCOL", "MKCALENDAR" -> make()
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
            2 -> if (area == null) {
                multistatus { response(Resource.Account(account), wanted) }
            } else {
                val all = if (children) store.containers(principal, area).map { described(it) } else emptyList()
                multistatus {
                    response(Resource.Home(home(area)), wanted)
                    all.forEach { response(it, wanted) }
                }
            }
            3 -> {
                val container = container()
                val described = described(container)
                multistatus {
                    response(described, wanted)
                    if (children) items(container, null, wanted)
                }
            }
            else -> {
                val container = container()
                val item = store.item(container, path[3]) ?: throw notFound()
                multistatus { response(Resource.Entry(href(container), container, item), wanted) }
            }
        }
    }

    private suspend fun report() {
        val body = xml() ?: throw malformed("A REPORT needs a body.")
        if (path.size < 3) return error(HttpStatusCode.Forbidden, Name(DAV, "supported-report"))
        val container = container()
        val wanted = Wanted.of(body)
        when (body.name) {
            kind.name("${kind.type}-multiget") -> multiget(container, body, wanted)
            kind.name("${kind.type}-query") -> query(container, body, wanted)
            SYNC -> sync(container, body, wanted)
            FREE_BUSY -> if (kind == DavKind.CALENDARS) freeBusy(container, body) else error(HttpStatusCode.Forbidden, Name(DAV, "supported-report"))
            else -> error(HttpStatusCode.Forbidden, Name(DAV, "supported-report"))
        }
    }

    /** The items at the addresses the client lists (RFC 6352, 8.7; RFC 4791, 7.9). */
    private suspend fun multiget(container: Container, body: Element, wanted: Wanted) {
        val hrefs = body.elements.filter { it.name == Name(DAV, "href") }.map { it.textContent.trim() }
        // By the name in this container, so that a client gets the very address it sent back.
        val byName = hrefs.associateBy { href -> parts(runCatching { URI(href).rawPath }.getOrNull().orEmpty())?.takeIf { it.size == 4 && it.take(3) == path.take(3) }?.get(3) }
        val foreign = hrefs - byName.filterKeys { it != null }.values.toSet()
        multistatus {
            val missing = items(container, byName.keys.filterNotNull(), wanted)
            missing.forEach { gone(byName.getValue(it)) }
            foreign.forEach { gone(it) }
        }
    }

    /** The items that match a filter (RFC 6352, 8.6; RFC 4791, 7.8). */
    private suspend fun query(container: Container, body: Element, wanted: Wanted) {
        val matches: (String) -> Boolean = try {
            when (kind) {
                DavKind.CONTACTS -> ContactFilter.of(body.child(CARD, "filter")).let { filter -> { VCard.parse(it)?.let(filter::matches) == true } }
                DavKind.CALENDARS -> {
                    val filter = CalendarFilter.of(body.child(CAL, "filter"))
                    val zone = zone(body) ?: zone(container);
                    { text -> ICalendar.parse(text)?.let { filter.matches(it, zone) } == true }
                }
            }
        } catch (_: UnknownCollation) {
            return error(HttpStatusCode.Forbidden, kind.name("supported-collation"))
        } catch (unsupported: CalendarFilter.Unsupported) {
            return error(HttpStatusCode.Forbidden, unsupported.condition)
        }
        val limit = body.child(CARD, "limit")?.child(CARD, "nresults")?.let(::count) ?: Int.MAX_VALUE
        val base = href(container)
        multistatus {
            var found = 0
            store.forEachItem(container, null) { item ->
                if (found <= limit && item.text?.let(matches) == true && found++ < limit) response(Resource.Entry(base, container, item), wanted)
            }
            if (found > limit) truncated(base)
        }
    }

    /** The time zone that a query names for times without one, or null if it names none that the server knows. */
    private fun zone(body: Element): ZoneId? =
        body.child(CAL, "timezone-id")?.textContent?.let(Zones::iana) ?: body.child(CAL, "timezone")?.textContent?.let(::zoneIn)

    /** The time zone of the calendar [container]. */
    private fun zone(container: Container): ZoneId = container.payload.text("time_zone")?.let(Zones::iana) ?: ZoneOffset.UTC

    /** The IANA name of the one time zone described in [text], as `calendar-timezone` has it. */
    private fun zoneIn(text: String): ZoneId? = ICalendar.parse(text.trim())?.root?.children?.singleOrNull { it.name == "VTIMEZONE" }
        ?.let { zone -> zone.text("TZID")?.let(Zones::iana) ?: zone.text("X-LIC-LOCATION")?.let(Zones::iana) }

    /** When the calendar [container] keeps its owner busy (RFC 4791, 7.10). */
    private suspend fun freeBusy(container: Container, body: Element) {
        val range = body.child(CAL, "time-range")?.takeIf { it.hasAttribute("start") && it.hasAttribute("end") }?.let(TimeRange::of)
            ?: throw malformed("free-busy-query needs a time-range with a start and an end in UTC.")
        val busy = FreeBusy(range, zone(container))
        store.forEachItem(container, null) { item -> item.text?.let(ICalendar::parse)?.let(busy::add) }
        if (!busy.complete) return error(HttpStatusCode.Forbidden, Name(DAV, "number-of-matches-within-limits"))
        call.respondText(busy.text(Instant.now()), DavKind.CALENDARS.mediaTypes.first().withParameter("charset", "utf-8"))
    }

    /** What changed since a token (RFC 6578). */
    private suspend fun sync(container: Container, body: Element, wanted: Wanted) {
        val token = body.child(DAV, "sync-token")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
        val limit = body.child(DAV, "limit")?.child(DAV, "nresults")?.let(::count)
        val changes = store.changes(container, token, limit) ?: return error(HttpStatusCode.Forbidden, Name(DAV, "valid-sync-token"))
        val base = href(container)
        multistatus(token = changes.token) {
            if (wanted.texts) {
                // One that went in the meantime is reported as gone by the next sync.
                store.forEachItem(container, changes.changed.map { it.name }) { response(Resource.Entry(base, container, it), wanted) }
            } else {
                changes.changed.forEach { response(Resource.Entry(base, container, it), wanted) }
            }
            changes.removed.forEach { gone("$base${it.encodeURLPathPart()}") }
            if (changes.more) truncated(base)
        }
    }

    private suspend fun get() {
        if (path.size < 4) return notAllowed()
        val item = store.item(container(), path[3]) ?: throw notFound()
        call.header(HttpHeaders.ETag, item.etag)
        call.header(HttpHeaders.LastModified, httpDate(item))
        if (etags(HttpHeaders.IfNoneMatch)?.let { "*" in it || item.etag in it } == true) return call.respond(HttpStatusCode.NotModified)
        val bytes = item.text.orEmpty().toByteArray()
        if (call.request.httpMethod.value == "GET") return call.respondBytes(bytes, item.contentType)
        call.respond(object : OutgoingContent.NoContent() {
            override val contentType = item.contentType
            override val contentLength = bytes.size.toLong()
        })
    }

    // ---- writing ----

    private suspend fun put() {
        if (path.size < 4) return notAllowed()
        // The container must be there first (RFC 4918, 9.7.1).
        val container = store.container(principal, kind, path[2])
            ?: throw ProblemException(Problem(title = "Conflict", status = 409, code = ProblemCodes.NOT_FOUND, detail = "There is no such address book or calendar."))
        if (!RESOURCE_NAME.matches(path[3]) || path[3].length > 255) throw malformed("Nothing can have this name.")
        val type = call.request.headers[HttpHeaders.ContentType]?.let { runCatching { ContentType.parse(it).withoutParameters() }.getOrNull() }
        if (type != null && type !in kind.mediaTypes) return error(HttpStatusCode.UnsupportedMediaType, kind.name("supported-${kind.data}"))
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(call.receive<ByteArray>())).toString()
        } catch (_: CharacterCodingException) {
            return error(HttpStatusCode.Forbidden, kind.invalid, "The text is not UTF-8.")
        }
        written(store.put(principal, container, path[3], text, expected()), container)
    }

    private suspend fun delete() {
        when (path.size) {
            3 -> written(store.delete(principal, container()), container = null)
            4 -> container().let { written(store.delete(principal, it, path[3], expected()), it, etag = false) }
            else -> notAllowed()
        }
    }

    /**
     * Makes an address book or a calendar, with its name and what else the client gives it
     * (RFC 5689, and RFC 4791, 5.3.1). A property that the server does not have is no reason to
     * refuse the whole calendar, which is all the protocol would allow; it is left out.
     */
    private suspend fun make() {
        val calendar = call.request.httpMethod.value == "MKCALENDAR"
        if (path.size == 4) return error(HttpStatusCode.Forbidden, kind.name("${kind.type}-collection-location-ok"))
        if (path.size != 3 || (calendar && kind != DavKind.CALENDARS)) return notAllowed()
        val root = if (calendar) Name(CAL, "mkcalendar") else Name(DAV, "mkcol")
        val props = xml()?.takeIf { it.name == root }?.elements.orEmpty().filter { it.name == Name(DAV, "set") }.flatMap { it.child(DAV, "prop")?.elements.orEmpty() }
        if (!calendar && props.none { it.name == Name(DAV, "resourcetype") && it.child(kind.namespace, kind.type) != null }) {
            return error(HttpStatusCode.Forbidden, Name(DAV, "valid-resourcetype"), "Only address books and calendars can be made here, each in its place.")
        }
        if (!RESOURCE_NAME.matches(path[2]) || path[2].length > 255 || '~' in path[2]) throw malformed("An address book or a calendar cannot have this name.")
        val fields = mutableMapOf<String, JsonElement>("name" to JsonPrimitive(path[2]))
        for (prop in props) field(prop)?.let { fields += it }
        val components = props.firstOrNull { it.name == COMPONENTS }?.elements?.map { it.getAttribute("name").uppercase() }
        if (components != null && kind == DavKind.CALENDARS) {
            val known = ICalendar.KINDS.filter { it in components }
            if (known.isEmpty()) return error(HttpStatusCode.Forbidden, Name(CAL, "supported-calendar-component"), "A calendar takes events and tasks.")
            fields["components"] = JsonArray(known.map(::JsonPrimitive))
        }
        val result = store.create(principal, kind, path[2], fields) ?: return notAllowed()
        written(result, container = null, etag = false)
    }

    /** The field of a container that [prop] sets with its value, or null if it is none a client can set, or not to this value. */
    private fun field(prop: Element): Pair<String, JsonElement>? {
        val text = prop.textContent.trim()
        val calendar = kind == DavKind.CALENDARS
        return when (prop.name) {
            DISPLAY_NAME -> text.takeIf { it.isNotEmpty() }?.let { "name" to JsonPrimitive(it) }
            kind.name("${kind.type}-description") -> "description" to JsonPrimitive(text)
            // Apple writes the opacity behind the colour, which is always full.
            COLOR -> text.takeIf { calendar && (it.length == 7 || it.length == 9) }?.take(7)?.takeIf(CalendarsCollections.COLOR::matches)?.let { "color" to JsonPrimitive(it) }
            ORDER -> text.toLongOrNull()?.takeIf { calendar && it in 0..CalendarsCollections.MAX_ORDER }?.let { "order" to JsonPrimitive(it) }
            TIME_ZONE -> zoneIn(prop.textContent)?.takeIf { calendar }?.let { "time_zone" to JsonPrimitive(it.id) }
            TIME_ZONE_ID -> Zones.iana(text)?.takeIf { calendar }?.let { "time_zone" to JsonPrimitive(it.id) }
            else -> null
        }
    }

    /** The field that the property [name] is about, if it can be removed. */
    private fun removable(name: Name): String? = when (name) {
        kind.name("${kind.type}-description") -> "description"
        COLOR -> "color"
        ORDER -> "order"
        TIME_ZONE, TIME_ZONE_ID -> "time_zone"
        else -> null
    }

    /** Renames a container or changes how it looks; everything else is the server's to say. */
    private suspend fun proppatch() {
        if (path.size != 3) return notAllowed()
        val container = container()
        val body = xml()?.takeIf { it.name == Name(DAV, "propertyupdate") } ?: throw malformed("The body of PROPPATCH must be a propertyupdate element.")
        val changes = LinkedHashMap<Name, Pair<String, JsonElement>?>()
        for (part in body.elements) {
            for (prop in part.child(DAV, "prop")?.elements.orEmpty()) {
                changes[prop.name] = if (part.name == Name(DAV, "set")) field(prop) else removable(prop.name)?.let { it to JsonNull }
            }
        }
        val refused = changes.filterValues { it == null }.keys
        if (refused.isEmpty() && changes.isNotEmpty()) {
            val result = store.update(principal, container, changes.values.filterNotNull().toMap())
            if (result !is Written.Done) return written(result, container)
        }
        // All or nothing (RFC 4918, 9.2): one that cannot be set keeps the others from it.
        multistatus {
            element(Name(DAV, "response")) {
                dav("href", href(container))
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

    private suspend fun written(result: Written, container: Container?, etag: Boolean = true) {
        when (result) {
            is Written.Done -> {
                // The text is stored as it came, which is what an ETag in this answer says.
                if (etag && container != null) call.header(HttpHeaders.ETag, result.etag)
                call.respond(if (result.created) HttpStatusCode.Created else HttpStatusCode.NoContent)
            }
            Written.PreconditionFailed -> throw ProblemException(Problem(title = "Precondition failed", status = 412, code = "dav.precondition_failed", detail = "The item is not the version the request expects."))
            Written.NotFound -> throw notFound()
            Written.ReadOnly -> error(HttpStatusCode.Forbidden, Name(DAV, "need-privileges"))
            Written.TooLarge -> error(HttpStatusCode.Forbidden, kind.name("max-resource-size"))
            is Written.Invalid -> error(HttpStatusCode.Forbidden, result.refusal.condition, "It ${result.refusal.why}.")
            is Written.UidConflict -> error(HttpStatusCode.Forbidden, kind.name("no-uid-conflict")) {
                dav("href", "${href(container!!)}${result.name.encodeURLPathPart()}")
            }
        }
    }

    // ---- the request ----

    private suspend fun xml(): Element? = parseXml(call.receive<ByteArray>())

    private suspend fun container(): Container = store.container(principal, kind, path[2]) ?: throw notFound()

    private suspend fun described(container: Container) = Resource.Collection(href(container), container, store.token(container))

    private fun home(kind: DavKind) = "$DAV_PATH/${kind.area}/$account/"

    private fun href(container: Container) = "${home(container.kind)}${container.segment.encodeURLPathPart()}/"

    private fun expected() = Expected(etags(HttpHeaders.IfMatch), absent = etags(HttpHeaders.IfNoneMatch)?.contains("*") == true)

    /** The tags of an `If-Match` or `If-None-Match`; a weak one compares like any other, since the server makes none. */
    private fun etags(header: String): Set<String>? =
        call.request.headers.getAll(header)?.flatMap { it.split(',') }?.map { it.trim().removePrefix("W/") }?.toSet()

    private fun count(element: Element): Int =
        element.textContent.trim().toIntOrNull()?.takeIf { it in 1 until Int.MAX_VALUE } ?: throw malformed("nresults must be a positive number.")

    /** The parts of [path] after [DAV_PATH], decoded; null if it is no path below it, or nothing can be there. */
    private fun parts(path: String): List<String>? {
        if (path != DAV_PATH && !path.startsWith("$DAV_PATH/")) return null
        return try {
            path.removePrefix(DAV_PATH).split('/').filter { it.isNotEmpty() }.map { it.decodeURLPart() }
                // No name has one, and PostgreSQL would not even look for it.
                .takeIf { parts -> parts.none { Validation.NUL in it } }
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

    /** Answers 207 with what [content] writes, sent while it is read: a container may be large. */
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

    /** Every item of [container] among [names] (null: all); returns the names that are not there. */
    private suspend fun XmlWriter.items(container: Container, names: List<String>?, wanted: Wanted): List<String> {
        val base = href(container)
        if (names != null || wanted.texts) return store.forEachItem(container, names) { response(Resource.Entry(base, container, it), wanted) }
        store.items(container).forEach { response(Resource.Entry(base, container, it), wanted) }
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
        is Resource.Collection -> listOf("resourcetype", "displayname", "sync-token").map { Name(DAV, it) } +
            resource.container.payload.keys.mapNotNull { SHOWN[it] ?: if (it == "description") kind.name("${kind.type}-description") else null }
        is Resource.Entry -> listOf("resourcetype", "getetag", "getcontenttype", "getlastmodified").map { Name(DAV, it) }
        else -> listOf("resourcetype", "current-user-principal").map { Name(DAV, it) }
    }

    /** What writes the value of the property [name] of [resource], or null if it has none. */
    private fun value(resource: Resource, name: Name, wanted: Wanted): (XmlWriter.() -> Unit)? {
        if (name == Name(DAV, "current-user-principal") || name == Name(DAV, "owner") && resource is Resource.Collection) {
            return { dav("href", "$DAV_PATH/$PRINCIPALS/$account/") }
        }
        return when (resource) {
            Resource.Root -> if (name == Name(DAV, "resourcetype")) collection() else null
            is Resource.Account -> when (name) {
                Name(DAV, "resourcetype") -> { { element(Name(DAV, "principal")) } }
                Name(DAV, "principal-URL") -> { { dav("href", resource.href) } }
                // Only where the token opens it, so that a client for contacts sees no calendars it cannot read.
                else -> DavKind.entries.firstOrNull { name == it.name("${it.type}-home-set") && principal.scopes?.contains(it.read) != false }?.let { kind -> { dav("href", home(kind)) } }
            }
            is Resource.Home -> when (name) {
                Name(DAV, "resourcetype") -> collection()
                PRIVILEGES -> privileges(write = principal.scopes?.contains(kind.write) ?: true)
                else -> null
            }
            is Resource.Collection -> value(resource, name)
            is Resource.Entry -> value(resource.container, resource.item, name, wanted)
        }
    }

    private fun value(resource: Resource.Collection, name: Name): (XmlWriter.() -> Unit)? {
        val payload = resource.container.payload
        return when (name) {
            Name(DAV, "resourcetype") -> collection(kind.name(kind.type))
            DISPLAY_NAME -> text(resource.container.name)
            kind.name("${kind.type}-description") -> resource.container.description?.let(::text)
            Name(DAV, "sync-token"), Name(CALENDAR_SERVER, "getctag") -> text(resource.token)
            PRIVILEGES -> privileges(resource.container.writable)
            kind.name("max-resource-size") -> text(kind.maxBytes.toString())
            kind.name("supported-collation-set") -> { { TextMatch.COLLATIONS.forEach { element(kind.name("supported-collation")) { text(it) } } } }
            Name(DAV, "supported-report-set") -> {
                {
                    for (report in listOfNotNull(kind.name("${kind.type}-multiget"), kind.name("${kind.type}-query"), SYNC, FREE_BUSY.takeIf { kind == DavKind.CALENDARS })) {
                        element(Name(DAV, "supported-report")) { element(Name(DAV, "report")) { element(report) } }
                    }
                }
            }
            else -> when (kind) {
                DavKind.CONTACTS -> if (name != Name(CARD, "supported-address-data")) null else {
                    { element(Name(CARD, "address-data-type"), "content-type" to "text/vcard", "version" to VCard.VERSION) }
                }
                DavKind.CALENDARS -> when (name) {
                    Name(CAL, "supported-calendar-data") -> { { element(Name(CAL, "calendar-data"), "content-type" to "text/calendar", "version" to "2.0") } }
                    COMPONENTS -> { { CalendarsCollections.components(payload).forEach { element(Name(CAL, "comp"), "name" to it) } } }
                    COLOR -> payload.text("color")?.let(::text)
                    ORDER -> (payload["order"] as? JsonPrimitive)?.let { text(it.content) }
                    TIME_ZONE_ID -> payload.text("time_zone")?.let(::text)
                    else -> null
                }
            }
        }
    }

    private fun value(container: Container, item: Item, name: Name, wanted: Wanted): (XmlWriter.() -> Unit)? = when (name) {
        Name(DAV, "resourcetype") -> { {} }
        Name(DAV, "getetag") -> text(item.etag)
        Name(DAV, "getcontenttype") -> text(item.contentType.toString())
        Name(DAV, "getlastmodified") -> text(httpDate(item))
        Wanted.CONTENT_LENGTH -> item.text?.let { text(it.toByteArray().size.toString()) }
        item.kind.name(item.kind.data) -> item.text?.let { data(container, it, wanted) }?.let(::text)
        else -> null
    }

    /** What a client gets of the [text] of an item; null for a series with more occurrences than the server writes out. */
    private fun data(container: Container, text: String, wanted: Wanted): String? = when {
        container.kind == DavKind.CONTACTS && wanted.properties != null -> VCard.parse(text)?.only(wanted.properties)
        container.kind == DavKind.CALENDARS && wanted.expand != null -> ICalendar.parse(text)?.let { calendar ->
            Occurrences(calendar, zone(container)).let { if (it.recurs) it.expanded(wanted.expand) else text }
        }
        else -> text
    }

    private fun text(text: String): XmlWriter.() -> Unit = { text(text) }

    private fun collection(vararg more: Name): XmlWriter.() -> Unit = {
        element(Name(DAV, "collection"))
        more.forEach { element(it) }
    }

    private fun privileges(write: Boolean): XmlWriter.() -> Unit = {
        val names = if (write) listOf("read", "write", "write-properties", "write-content", "bind", "unbind") else listOf("read")
        names.forEach { element(Name(DAV, "privilege")) { element(Name(DAV, it)) } }
    }

    private fun httpDate(item: Item): String = DateTimeFormatter.RFC_1123_DATE_TIME.format(item.updatedAt.atOffset(ZoneOffset.UTC))

    private val Item.contentType: ContentType get() = kind.mediaTypes.first().withParameter("charset", "utf-8")

    private companion object {
        const val OK = "HTTP/1.1 200 OK"
        val XML = ContentType("application", "xml").withParameter("charset", "utf-8")

        val DISPLAY_NAME = Name(DAV, "displayname")
        val PRIVILEGES = Name(DAV, "current-user-privilege-set")
        val COMPONENTS = Name(CAL, "supported-calendar-component-set")
        val COLOR = Name(ICAL, "calendar-color")
        val ORDER = Name(ICAL, "calendar-order")

        /** As a whole `VTIMEZONE` (RFC 4791, 5.2.2), and by its name (RFC 7809), which is how the server gives it out. */
        val TIME_ZONE = Name(CAL, "calendar-timezone")
        val TIME_ZONE_ID = Name(CAL, "calendar-timezone-id")

        /** The properties of a calendar by the field they show. */
        val SHOWN = mapOf("color" to COLOR, "order" to ORDER, "time_zone" to TIME_ZONE_ID)

        val SYNC = Name(DAV, "sync-collection")
        val FREE_BUSY = Name(CAL, "free-busy-query")
    }
}
