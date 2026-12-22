package dev.kpui.backend.server

import dev.kpui.backend.sync.MutationResult
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Calendars over CalDAV (B14): what differs from address books, which [CardDavTest] covers with
 * the parts that both share (ETags, sync tokens, shared spaces, export and erasure).
 */
class CalDavTest : DavFixture("calendars", CAL, "text/calendar", "Calendar", "calendar_items", "calendar") {
    private fun calendar(vararg components: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//t//t\r\n${components.joinToString("")}END:VCALENDAR\r\n"

    private fun part(uid: String, vararg lines: String, kind: String = "VEVENT") = "BEGIN:$kind\r\nUID:$uid\r\nDTSTAMP:20260101T000000Z\r\n${lines.joinToString("") { "$it\r\n" }}END:$kind\r\n"

    private fun event(uid: String, vararg lines: String) = calendar(part(uid, *lines))

    private fun task(uid: String, vararg lines: String) = calendar(part(uid, *lines, kind = "VTODO"))

    private suspend fun Client.query(book: String, filter: String, props: String = "<getetag/>", more: String = "") = send(
        "REPORT", book,
        """<C:calendar-query xmlns="DAV:" xmlns:C="$CAL"><prop>$props</prop><C:filter><C:comp-filter name="VCALENDAR">$filter</C:comp-filter></C:filter>$more</C:calendar-query>""",
        "Depth" to "1",
    )

    private suspend fun Client.found(book: String, filter: String, more: String = "") = answers(query(book, filter, more = more)).map { it.href.removePrefix(book) }

    private fun during(start: String, end: String, kind: String = "VEVENT") = """<C:comp-filter name="$kind"><C:time-range start="$start" end="$end"/></C:comp-filter>"""

    @Test
    fun aClientFindsTheCalendarFromTheServersNameAlone() = serverTest {
        val dav = dav()
        val start = plainClient.config { followRedirects = false }.request("/.well-known/caldav") { method = HttpMethod("PROPFIND") }
        assertEquals(HttpStatusCode.MovedPermanently, start.status)
        val principal = dav.propfind(start.headers[HttpHeaders.Location]!!, "0", "<current-user-principal/>").single().prop("current-user-principal").textContent
        val account = dav.propfind(principal, "0", """<C:calendar-home-set/><x:addressbook-home-set xmlns:x="urn:ietf:params:xml:ns:carddav"/>""").single()
        assertEquals(dav.home, account.prop("calendar-home-set").textContent)
        assertEquals(listOf("addressbook-home-set"), account.missing, "its token opens no contacts")
        val listed = dav.propfind(dav.home, "1", "<resourcetype/><displayname/><C:supported-calendar-component-set/><C:supported-calendar-data/><supported-report-set/><current-user-privilege-set/>")
        assertEquals(2, listed.size)
        val calendar = listed.last()
        assertEquals(listOf("collection", "calendar"), calendar.prop("resourcetype").children().map { it.localName })
        assertEquals("Calendar", calendar.text("displayname"))
        assertEquals(listOf("VEVENT", "VTODO"), calendar.prop("supported-calendar-component-set").children().map { it.getAttribute("name") })
        assertEquals("2.0", calendar.prop("supported-calendar-data").children().single().getAttribute("version"))
        assertEquals(4, calendar.prop("supported-report-set").children().size)
        assertTrue("calendar-access" in plainClient.request(dav.home) { method = HttpMethod.Options }.headers["DAV"]!!)
    }

    @Test
    fun aTokenOpensOnlyWhatItIsFor() = serverTest {
        val contacts = dav(scopes = """["contacts:read","contacts:write"]""")
        assertEquals(HttpStatusCode.MultiStatus, contacts.send("PROPFIND", "/dav/", null, "Depth" to "0").status)
        assertEquals(HttpStatusCode.Forbidden, contacts.send("PROPFIND", contacts.home, null, "Depth" to "0").status)
        val calendar = dav()
        assertEquals(HttpStatusCode.Forbidden, calendar.send("PROPFIND", contacts.home.replace("calendars", "addressbooks"), null, "Depth" to "0").status)
        val both = dav(scopes = """["contacts:read","calendar:read"]""")
        assertEquals(
            listOf(both.home, both.home.replace("calendars", "addressbooks")),
            both.propfind("/dav/principals/${both.session.account.id}/", "0", """<C:calendar-home-set/><x:addressbook-home-set xmlns:x="urn:ietf:params:xml:ns:carddav"/>""").single().found.map { it.textContent },
        )
        val book = calendar.book()
        assertEquals(HttpStatusCode.Forbidden, both.put("${book}a.ics", event("a", "DTSTART:20260601T100000Z")).status)
        assertEquals(HttpStatusCode.NotFound, calendar.send("PROPFIND", "/dav/files/", null, "Depth" to "0").status)
    }

    @Test
    fun eventsAreFoundByTime() = serverTest {
        val dav = dav()
        val book = dav.book()
        dav.put("${book}weekly.ics", event("weekly", "DTSTART;TZID=Europe/Vienna:20200106T180000", "DURATION:PT1H", "RRULE:FREQ=WEEKLY", "SUMMARY:Chor", "CATEGORIES;LANGUAGE=de:Musik\\, laut"))
        dav.put("${book}once.ics", event("once", "DTSTART:20260601T100000Z", "DTEND:20260601T110000Z", "SUMMARY:Arzt"))
        dav.put("${book}day.ics", event("day", "DTSTART;VALUE=DATE:20260603", "SUMMARY:Feiertag"))
        dav.put("${book}task.ics", task("task", "DUE:20260602T100000Z", "SUMMARY:Steuer"))
        assertEquals(listOf("day.ics", "once.ics", "weekly.ics"), dav.found(book, during("20260601T000000Z", "20260608T000000Z")))
        assertEquals(listOf("weekly.ics"), dav.found(book, during("20260601T160000Z", "20260601T170000Z")), "18:00 in Vienna in summer")
        assertEquals(emptyList(), dav.found(book, during("20260601T170000Z", "20260602T100000Z")))
        assertEquals(listOf("task.ics"), dav.found(book, during("20260601T000000Z", "20260608T000000Z", "VTODO")))
        assertEquals(listOf("task.ics"), dav.found(book, """<C:comp-filter name="VTODO"><C:prop-filter name="COMPLETED"><C:is-not-defined/></C:prop-filter></C:comp-filter>"""))
        assertEquals(4, dav.found(book, "").size)
        assertEquals(listOf("weekly.ics"), dav.found(book, """<C:comp-filter name="VEVENT"><C:prop-filter name="SUMMARY"><C:text-match>CHO</C:text-match></C:prop-filter></C:comp-filter>"""))
        assertEquals(listOf("weekly.ics"), dav.found(book, """<C:comp-filter name="VEVENT"><C:prop-filter name="CATEGORIES"><C:text-match collation="i;octet">Musik, laut</C:text-match><C:param-filter name="LANGUAGE"/></C:prop-filter></C:comp-filter>"""))

        // The zone of a whole day: the query's, then the calendar's, then UTC.
        val evening = during("20260602T223000Z", "20260602T230000Z")
        assertEquals(emptyList(), dav.found(book, evening))
        assertEquals(listOf("day.ics"), dav.found(book, evening, "<C:timezone-id>Europe/Vienna</C:timezone-id>"))
        val patched = answers(dav.send("PROPPATCH", book, """<propertyupdate xmlns="DAV:" xmlns:C="$CAL"><set><prop><C:calendar-timezone-id>Europe/Vienna</C:calendar-timezone-id></prop></set></propertyupdate>"""))
        assertEquals("", patched.single().text("calendar-timezone-id"))
        assertEquals(listOf("day.ics"), dav.found(book, evening))

        for ((filter, condition) in listOf(
            """<C:comp-filter name="VEVENT"><C:time-range start="morgen"/></C:comp-filter>""" to "valid-filter",
            """<C:comp-filter name="VEVENT"><C:time-range start="20260602T000000Z" end="20260601T000000Z"/></C:comp-filter>""" to "valid-filter",
            """<C:comp-filter name="VEVENT"><C:comp-filter name="VALARM"><C:time-range start="20260602T000000Z"/></C:comp-filter></C:comp-filter>""" to "supported-filter",
            """<C:comp-filter name="VEVENT"><C:prop-filter name="SUMMARY"><C:text-match collation="i;x">a</C:text-match></C:prop-filter></C:comp-filter>""" to "supported-collation",
        )) {
            assertEquals(condition, condition(dav.query(book, filter)), filter)
        }
    }

    @Test
    fun aSeriesComesWholeOrOccurrenceByOccurrence() = serverTest {
        val dav = dav()
        val book = dav.book()
        val series = calendar(
            part("a", "DTSTART;TZID=Europe/Vienna:20260601T180000", "DTEND;TZID=Europe/Vienna:20260601T190000", "RRULE:FREQ=DAILY;COUNT=10", "SUMMARY:Probe"),
            part("a", "RECURRENCE-ID;TZID=Europe/Vienna:20260602T180000", "DTSTART;TZID=Europe/Vienna:20260602T200000", "DTEND;TZID=Europe/Vienna:20260602T210000", "SUMMARY:Konzert"),
        )
        assertEquals(HttpStatusCode.Created, dav.put("${book}a.ics", series).status)
        val read = dav.send("GET", "${book}a.ics")
        assertEquals(series, read.bodyAsText())
        assertEquals("text/calendar", read.contentType()?.withoutParameters().toString())
        val whole = answers(dav.query(book, during("20260602T000000Z", "20260604T000000Z"), "<C:calendar-data/>")).single()
        assertEquals(series, whole.text("calendar-data"))
        val expanded = answers(
            dav.query(book, during("20260602T000000Z", "20260604T000000Z"), """<C:calendar-data><C:expand start="20260602T000000Z" end="20260604T000000Z"/></C:calendar-data>"""),
        ).single().text("calendar-data")!!
        assertEquals(listOf("DTSTART:20260602T180000Z", "DTSTART:20260603T160000Z"), expanded.lines().filter { it.startsWith("DTSTART") })
        assertTrue("RRULE" !in expanded)
        val fetched = answers(dav.send("REPORT", book, """<C:calendar-multiget xmlns="DAV:" xmlns:C="$CAL"><prop><getetag/><C:calendar-data/></prop><href>${book}a.ics</href><href>${book}b.ics</href></C:calendar-multiget>"""))
        assertEquals(listOf(null, "HTTP/1.1 404 Not Found"), fetched.map { it.status })
        assertEquals(series, fetched.first().text("calendar-data"))
        assertEquals(listOf("${book}a.ics"), answers(dav.sync(book, "")).map { it.href })
    }

    @Test
    fun calendarsAreMadeWithTheirColourAndChanged() = serverTest {
        val dav = dav()
        val zone = "BEGIN:VCALENDAR&#13;\nVERSION:2.0&#13;\nBEGIN:VTIMEZONE&#13;\nTZID:/x.org/Europe/Vienna&#13;\nEND:VTIMEZONE&#13;\nEND:VCALENDAR&#13;\n"
        suspend fun make(name: String, props: String) = dav.send(
            "MKCALENDAR", "${dav.home}$name/",
            """<C:mkcalendar xmlns="DAV:" xmlns:C="$CAL" xmlns:A="http://apple.com/ns/ical/"><set><prop>$props</prop></set></C:mkcalendar>""",
        )
        val lists = "${dav.home}tasks/"
        assertEquals(
            HttpStatusCode.Created,
            make(
                "tasks",
                """<displayname>Aufgaben</displayname><A:calendar-color symbolic-color="custom">#FF8800FF</A:calendar-color><A:calendar-order>3</A:calendar-order>
                   <C:calendar-timezone>$zone</C:calendar-timezone><C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                   <C:schedule-calendar-transp><C:opaque/></C:schedule-calendar-transp>""",
            ).status,
        )
        val ask = """<displayname/><x:calendar-color xmlns:x="http://apple.com/ns/ical/"/><x:calendar-order xmlns:x="http://apple.com/ns/ical/"/><C:calendar-timezone-id/><C:supported-calendar-component-set/>"""
        val made = dav.propfind(lists, "0", ask).single()
        assertEquals(listOf("Aufgaben", "#FF8800", "3", "Europe/Vienna"), listOf("displayname", "calendar-color", "calendar-order", "calendar-timezone-id").map { made.text(it) })
        assertEquals(listOf("VTODO"), made.prop("supported-calendar-component-set").children().map { it.getAttribute("name") })
        assertEquals(HttpStatusCode.MethodNotAllowed, make("tasks", "").status)
        assertEquals("supported-calendar-component", condition(make("journal", """<C:supported-calendar-component-set><C:comp name="VJOURNAL"/></C:supported-calendar-component-set>""")))
        assertEquals("calendar-collection-location-ok", condition(dav.send("MKCALENDAR", "${lists}deeper/")))
        // Without a word about it, and as RFC 5689 has it.
        assertEquals(HttpStatusCode.Created, dav.send("MKCALENDAR", "${dav.home}plain/").status)
        assertEquals(HttpStatusCode.Created, dav.send("MKCOL", "${dav.home}more/", """<mkcol xmlns="DAV:" xmlns:C="$CAL"><set><prop><resourcetype><collection/><C:calendar/></resourcetype></prop></set></mkcol>""").status)

        assertEquals("supported-calendar-component", condition(dav.put("${lists}a.ics", event("a", "DTSTART:20260601T100000Z"))))
        assertEquals(HttpStatusCode.Created, dav.put("${lists}a.ics", task("a", "SUMMARY:Steuer")).status)

        suspend fun patch(props: String, part: String = "set") = answers(
            dav.send("PROPPATCH", lists, """<propertyupdate xmlns="DAV:" xmlns:C="$CAL" xmlns:A="http://apple.com/ns/ical/"><$part><prop>$props</prop></$part></propertyupdate>"""),
        ).single()
        assertEquals("", patch("<A:calendar-color>#00aa00</A:calendar-color><displayname>Zu tun</displayname>").text("calendar-color"))
        assertEquals(emptyList(), patch("<A:calendar-color>blau</A:calendar-color><displayname>Nein</displayname>").found)
        patch("<A:calendar-order/>", "remove")
        val changed = dav.propfind(lists, "0", ask).single()
        assertEquals(listOf("Zu tun", "#00aa00", null), listOf("displayname", "calendar-color", "calendar-order").map { changed.text(it) })
        assertEquals(HttpStatusCode.NoContent, dav.send("DELETE", lists).status)
        assertEquals(emptyList(), dav.entities("calendar_items"))
    }

    @Test
    fun whatIsNoEventIsRefusedWithItsReason() = serverTest {
        val dav = dav()
        val book = dav.book()
        val good = event("a", "DTSTART:20260601T100000Z")
        dav.put("${book}a.ics", good)
        assertEquals("no-uid-conflict", condition(dav.put("${book}b.ics", good)))
        assertEquals("valid-calendar-data", condition(dav.put("${book}c.ics", "hello")))
        assertEquals("valid-calendar-data", condition(dav.put("${book}c.ics", event("c"))), "an event without a time")
        assertEquals("valid-calendar-data", condition(dav.put("${book}c.ics", good.replace("END:VEVENT\r\n", ""))))
        assertEquals("valid-calendar-object-resource", condition(dav.put("${book}c.ics", calendar(part("c", "DTSTART:20260601T100000Z"), part("d", "DTSTART:20260601T100000Z")))))
        assertEquals("valid-calendar-object-resource", condition(dav.put("${book}c.ics", good.replace("VERSION:2.0\r\n", "VERSION:2.0\r\nMETHOD:REQUEST\r\n"))))
        assertEquals("supported-calendar-component", condition(dav.put("${book}c.ics", calendar(part("c", kind = "VJOURNAL")))))
        assertEquals("max-resource-size", condition(dav.put("${book}c.ics", event("c", "DTSTART:20260601T100000Z", "DESCRIPTION:${"x".repeat(900_000)}"))))
        assertEquals("supported-calendar-data", condition(dav.send("PUT", "${book}c.ics", good, HttpHeaders.ContentType to "text/vcard")))
        assertEquals(1, dav.entities("calendar_items").size)
    }

    @Test
    fun freeAndBusyTimesSayNothingElse() = serverTest {
        val dav = dav()
        val book = dav.book()
        dav.put("${book}a.ics", event("a", "DTSTART:20260601T100000Z", "DTEND:20260601T110000Z", "SUMMARY:Arzt", "RRULE:FREQ=DAILY"))
        dav.put("${book}b.ics", event("b", "DTSTART:20260601T103000Z", "DTEND:20260601T120000Z"))
        dav.put("${book}c.ics", event("c", "DTSTART:20260601T140000Z", "DTEND:20260601T150000Z", "TRANSP:TRANSPARENT"))
        dav.put("${book}d.ics", event("d", "DTSTART:20260601T160000Z", "DTEND:20260601T170000Z", "STATUS:TENTATIVE"))
        dav.put("${book}e.ics", event("e", "DTSTART:20260601T180000Z", "DTEND:20260601T190000Z", "STATUS:CANCELLED"))
        suspend fun ask(range: String) = dav.send("REPORT", book, """<C:free-busy-query xmlns:C="$CAL">$range</C:free-busy-query>""", "Depth" to "1")
        val answer = ask("""<C:time-range start="20260601T000000Z" end="20260602T103000Z"/>""")
        assertEquals("text/calendar", answer.contentType()?.withoutParameters().toString())
        val text = answer.bodyAsText()
        assertEquals(
            listOf("FREEBUSY;FBTYPE=BUSY:20260601T100000Z/20260601T120000Z", "FREEBUSY;FBTYPE=BUSY:20260602T100000Z/20260602T103000Z", "FREEBUSY;FBTYPE=BUSY-TENTATIVE:20260601T160000Z/20260601T170000Z"),
            text.lines().filter { it.startsWith("FREEBUSY") },
        )
        assertTrue("Arzt" !in text)
        assertEquals(HttpStatusCode.BadRequest, ask("").status)
    }

    @Test
    fun appsAndClientsSeeTheSameEvents() = serverTest {
        val dav = dav()
        val book = dav.book()
        val calendarId = dav.entities("calendars").single().id
        val made = event("a", "DTSTART:20260601T100000Z")
        dav.put("${book}a.ics", made)
        val entity = dav.entities("calendar_items").single()
        val payload = assertNotNull(entity.payload).jsonObject
        assertEquals(made, payload["icalendar"]!!.jsonPrimitive.content)
        assertEquals(calendarId, payload["calendar_id"]!!.jsonPrimitive.content)

        val id = UUID.randomUUID().toString()
        val text = task("b", "SUMMARY:Milch")
        assertEquals(MutationResult.APPLIED, dav.push(id, "null", """{"calendar_id":"$calendarId","icalendar":${JsonPrimitive(text)}}""").status)
        assertEquals(text, dav.send("GET", "$book$id.ics").bodyAsText())
        assertEquals(MutationResult.REJECTED, dav.push(UUID.randomUUID().toString(), "null", """{"calendar_id":"$calendarId","icalendar":"BEGIN:VCARD"}""").status)
    }

    private companion object {
        const val CAL = "urn:ietf:params:xml:ns:caldav"
    }
}
