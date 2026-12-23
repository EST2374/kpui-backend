package dev.kpui.backend.pim

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When the occurrences of a series are, with the examples of RFC 5545 (3.8.5.3) and what clients make of them. */
class OccurrencesTest {
    private val vienna: ZoneId = ZoneId.of("Europe/Vienna")

    private fun rule(rule: String, start: String, take: Int = 12, near: String = start): List<String> {
        val time = LocalDateTime.parse(start)
        return assertNotNull(RecurrenceRule.parse(rule), rule).from(time, LocalDateTime.parse(near), allDay = false).take(take).map { DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").format(it) }.toList()
    }

    private fun days(rule: String, start: String, take: Int = 12) = rule(rule, "${start}T09:00", take).map { it.substringBefore(' ') }

    @Test
    fun theExamplesOfTheStandardHold() {
        assertEquals(listOf("1997-09-02", "1997-09-12", "1997-09-22", "1997-10-02", "1997-10-12"), days("FREQ=DAILY;INTERVAL=10;COUNT=5", "1997-09-02"))
        assertEquals(listOf("1997-09-02", "1997-09-04", "1997-09-16", "1997-09-18"), days("FREQ=WEEKLY;INTERVAL=2;COUNT=4;WKST=SU;BYDAY=TU,TH", "1997-09-02"))
        assertEquals(listOf("1997-09-05", "1997-10-03", "1997-11-07"), days("FREQ=MONTHLY;COUNT=3;BYDAY=1FR", "1997-09-05"))
        assertEquals(listOf("1997-09-22", "1997-10-20", "1997-11-17"), days("FREQ=MONTHLY;COUNT=3;BYDAY=-2MO", "1997-09-22"))
        assertEquals(listOf("1997-09-28", "1997-10-29", "1997-11-28"), days("FREQ=MONTHLY;BYMONTHDAY=-3", "1997-09-28", 3))
        assertEquals(listOf("1997-01-01", "1997-04-10", "1997-07-19", "2000-01-01"), days("FREQ=YEARLY;INTERVAL=3;COUNT=4;BYYEARDAY=1,100,200", "1997-01-01"))
        assertEquals(listOf("1997-05-19", "1998-05-18", "1999-05-17"), days("FREQ=YEARLY;BYDAY=20MO", "1997-05-19", 3))
        assertEquals(listOf("1997-05-12", "1998-05-11", "1999-05-17"), days("FREQ=YEARLY;BYWEEKNO=20;BYDAY=MO", "1997-05-12", 3))
        assertEquals(listOf("1998-02-13", "1998-03-13", "1998-11-13", "1999-08-13"), days("FREQ=MONTHLY;BYDAY=FR;BYMONTHDAY=13", "1998-02-13", 4))
        assertEquals(listOf("1996-11-05", "2000-11-07", "2004-11-02"), days("FREQ=YEARLY;INTERVAL=4;BYMONTH=11;BYDAY=TU;BYMONTHDAY=2,3,4,5,6,7,8", "1996-11-05", 3))
        assertEquals(listOf("1997-09-04", "1997-10-07", "1997-11-06"), days("FREQ=MONTHLY;COUNT=3;BYDAY=TU,WE,TH;BYSETPOS=3", "1997-09-04"))
        assertEquals(listOf("1997-08-05", "1997-08-10", "1997-08-19", "1997-08-24"), days("FREQ=WEEKLY;INTERVAL=2;COUNT=4;BYDAY=TU,SU;WKST=MO", "1997-08-05"))
        assertEquals(listOf("1997-08-05", "1997-08-17", "1997-08-19", "1997-08-31"), days("FREQ=WEEKLY;INTERVAL=2;COUNT=4;BYDAY=TU,SU;WKST=SU", "1997-08-05"))
        assertEquals(listOf("1997-09-02 09:00", "1997-09-02 10:30", "1997-09-02 12:00"), rule("FREQ=MINUTELY;INTERVAL=90;COUNT=3", "1997-09-02T09:00"))
        assertEquals(listOf("2007-01-15", "2007-01-30", "2007-02-15", "2007-03-15"), days("FREQ=MONTHLY;BYMONTHDAY=15,30;COUNT=4", "2007-01-15"))
        // What is not a day in every month or year is left out, not moved.
        assertEquals(listOf("2026-01-31", "2026-03-31", "2026-05-31"), days("FREQ=MONTHLY", "2026-01-31", 3))
        assertEquals(listOf("2024-02-29", "2028-02-29"), days("FREQ=YEARLY", "2024-02-29", 2))
    }

    @Test
    fun aSeriesOfManyYearsIsNotCountedFromItsStart() {
        assertEquals("2026-12-21", rule("FREQ=DAILY;INTERVAL=2", "1970-01-01T09:00", 4, near = "2026-12-22T00:00").first { it >= "2026-12-21" }.substringBefore(' '))
        assertEquals("1970-01-01 09:00", rule("FREQ=DAILY;COUNT=9", "1970-01-01T09:00", 1, near = "2026-12-22T00:00").single(), "a rule that counts has to be counted")
    }

    @Test
    fun rulesThatNeverEndAreGivenUp() {
        val start = LocalDateTime.parse("2026-02-01T00:00")
        for (rule in listOf("FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=30", "FREQ=SECONDLY;BYMONTH=1", "FREQ=YEARLY;BYDAY=MO,TU,WE,TH,FR,SA,SU;BYHOUR=${(0..23).joinToString(",")};BYMINUTE=${(0..59).joinToString(",")};BYSECOND=${(0..59).joinToString(",")};BYSETPOS=-1", "FREQ=SECONDLY;COUNT=2000000000")) {
            val all = RecurrenceRule.parse(rule)!!.from(start, start, allDay = false).toList()
            assertTrue(all.size <= 50_001, rule)
            assertTrue(all.last() == null || rule.contains("30"), rule)
        }
    }

    @Test
    fun whatIsNoRuleIsNone() {
        for (bad in listOf("", "FREQ=NEVER", "INTERVAL=2", "FREQ=DAILY;INTERVAL=0", "FREQ=DAILY;COUNT=x", "FREQ=MONTHLY;BYMONTHDAY=0", "FREQ=MONTHLY;BYDAY=0MO", "FREQ=WEEKLY;BYDAY=XX", "FREQ=DAILY;BYHOUR=24", "FREQ=DAILY;WKST=M")) {
            assertNull(RecurrenceRule.parse(bad), bad)
        }
    }

    // ---- events ----

    private fun calendar(vararg components: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//t//t\r\n${components.joinToString("")}END:VCALENDAR\r\n"

    private fun event(vararg lines: String, kind: String = "VEVENT") = "BEGIN:$kind\r\nUID:a\r\nDTSTAMP:20260101T000000Z\r\n${lines.joinToString("") { "$it\r\n" }}END:$kind\r\n"

    private fun occurrences(text: String, zone: ZoneId = vienna) = Occurrences(assertNotNull(ICalendar.parse(text), text), zone)

    private fun range(from: String, to: String) = TimeRange(Instant.parse(from), Instant.parse(to))

    private fun starts(text: String, from: String, to: String, zone: ZoneId = vienna): List<String> =
        occurrences(text, zone).within(range(from, to), 100).also { assertTrue(it.complete) }.occurrences.map { it.start!!.instant.toString() }

    @Test
    fun aWeeklyMeetingStaysAtItsHourWhenTheClocksChange() {
        val meeting = calendar(event("DTSTART;TZID=Europe/Vienna:20260316T090000", "DTEND;TZID=Europe/Vienna:20260316T100000", "RRULE:FREQ=WEEKLY"))
        assertEquals(listOf("2026-03-23T08:00:00Z", "2026-03-30T07:00:00Z"), starts(meeting, "2026-03-20T00:00:00Z", "2026-04-01T00:00:00Z"))
        // The one that is running when the range begins is in it, the one that has just ended is not.
        assertEquals(1, starts(meeting, "2026-03-23T08:59:00Z", "2026-03-24T00:00:00Z").size)
        assertEquals(0, starts(meeting, "2026-03-23T09:00:00Z", "2026-03-24T00:00:00Z").size)
        assertEquals(0, starts(meeting, "2026-03-22T00:00:00Z", "2026-03-23T08:00:00Z").size)
    }

    @Test
    fun aZoneThatOnlyTheObjectKnowsIsReadFromIt() {
        val zone = """
            BEGIN:VTIMEZONE
            TZID:W. Europe Standard Time
            BEGIN:STANDARD
            DTSTART:16010101T030000
            TZOFFSETFROM:+0200
            TZOFFSETTO:+0100
            RRULE:FREQ=YEARLY;BYDAY=-1SU;BYMONTH=10
            END:STANDARD
            BEGIN:DAYLIGHT
            DTSTART:16010101T020000
            TZOFFSETFROM:+0100
            TZOFFSETTO:+0200
            RRULE:FREQ=YEARLY;BYDAY=-1SU;BYMONTH=3
            END:DAYLIGHT
            END:VTIMEZONE
        """.trimIndent().replace("\n", "\r\n") + "\r\n"
        val text = calendar(zone, event("DTSTART;TZID=W. Europe Standard Time:20260316T090000", "DURATION:PT1H", "RRULE:FREQ=WEEKLY;COUNT=3"))
        assertEquals(listOf("2026-03-16T08:00:00Z", "2026-03-23T08:00:00Z", "2026-03-30T07:00:00Z"), starts(text, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z", ZoneOffset.UTC))
        // Java's rules and the described ones agree over a year, hour by hour.
        val described = Zones.of(ICalendar.parse(text)!!.root, ZoneOffset.UTC).zone("W. Europe Standard Time")
        val java = Zone.of(vienna)
        for (hour in 0L until 366 * 24) {
            val local = LocalDateTime.parse("2027-12-01T00:30").plusHours(hour)
            // The hours that are skipped or come twice are read differently, and nobody can say which is right.
            if (vienna.rules.getValidOffsets(local).size == 1) assertEquals(java.instant(local), described.instant(local), "$local")
        }
    }

    @Test
    fun namesOfZonesAreFoundBehindTheirPrefix() {
        assertEquals(vienna, Zones.iana("/freeassociation.sourceforge.net/Tzfile/Europe/Vienna"))
        assertEquals(ZoneId.of("America/Argentina/Buenos_Aires"), Zones.iana("/mozilla.org/20050126_1/America/Argentina/Buenos_Aires"))
        assertNull(Zones.iana("Customized Time Zone"))
    }

    @Test
    fun wholeDaysAreDaysOfTheCalendarsZone() {
        val birthday = calendar(event("DTSTART;VALUE=DATE:20000329", "RRULE:FREQ=YEARLY"))
        assertEquals(listOf("2026-03-28T23:00:00Z"), starts(birthday, "2026-03-29T10:00:00Z", "2026-03-29T11:00:00Z"))
        // The day the clocks go forward has 23 hours.
        assertEquals(0, starts(birthday, "2026-03-29T22:00:00Z", "2026-03-30T11:00:00Z").size)
        val trip = calendar(event("DTSTART;VALUE=DATE:20260701", "DTEND;VALUE=DATE:20260704", "RRULE:FREQ=MONTHLY;UNTIL=20260801"))
        assertEquals(listOf("2026-06-30T22:00:00Z", "2026-07-31T22:00:00Z"), starts(trip, "2026-07-03T12:00:00Z", "2026-12-01T00:00:00Z"))
    }

    @Test
    fun occurrencesAreMovedLeftOutAndAdded() {
        val text = calendar(
            event("DTSTART;TZID=Europe/Vienna:20260601T180000", "DTEND;TZID=Europe/Vienna:20260601T190000", "RRULE:FREQ=DAILY;COUNT=5", "EXDATE;TZID=Europe/Vienna:20260602T180000", "RDATE;TZID=Europe/Vienna:20260620T120000"),
            event("RECURRENCE-ID;TZID=Europe/Vienna:20260603T180000", "DTSTART;TZID=Europe/Vienna:20260610T200000", "DTEND;TZID=Europe/Vienna:20260610T203000"),
        )
        assertEquals(
            listOf("2026-06-01T16:00:00Z", "2026-06-04T16:00:00Z", "2026-06-05T16:00:00Z", "2026-06-10T18:00:00Z", "2026-06-20T10:00:00Z"),
            starts(text, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z"),
        )
        assertFalse(occurrences(text).any(range("2026-06-02T00:00:00Z", "2026-06-04T00:00:00Z")), "the second is left out, the third is moved")
        // An invitation to one occurrence of a series comes without the series.
        val alone = calendar(event("RECURRENCE-ID:20260603T160000Z", "DTSTART:20260603T160000Z"))
        assertEquals(1, starts(alone, "2026-06-03T16:00:00Z", "2026-06-03T17:00:00Z").size)
    }

    @Test
    fun anExpandedSeriesHasEveryOccurrenceAlone() {
        val text = calendar(
            event("DTSTART;TZID=Europe/Vienna:20260601T180000", "DTEND;TZID=Europe/Vienna:20260601T190000", "SUMMARY:Chor", "RRULE:FREQ=DAILY;COUNT=3", "BEGIN:VALARM", "TRIGGER:-PT5M", "END:VALARM"),
            event("RECURRENCE-ID;TZID=Europe/Vienna:20260603T180000", "DTSTART;TZID=Europe/Vienna:20260603T200000", "DURATION:PT1H", "SUMMARY:Konzert"),
        )
        val expanded = ICalendar.parse(occurrences(text).expanded(range("2026-06-02T00:00:00Z", "2026-07-01T00:00:00Z"))!!)!!
        assertEquals(listOf("20260602T160000Z", "20260603T180000Z"), expanded.items.map { it.text("DTSTART") })
        assertEquals(listOf("20260602T160000Z", "20260603T160000Z"), expanded.items.map { it.text("RECURRENCE-ID") })
        assertEquals(listOf("Chor", "Konzert"), expanded.items.map { it.text("SUMMARY") })
        assertEquals("20260602T170000Z", expanded.items.first().text("DTEND"))
        assertEquals(1, expanded.items.first().children.size)
        assertTrue(expanded.items.all { it.first("RRULE") == null })

        val days = calendar(event("DTSTART;VALUE=DATE:20260328", "DTEND;VALUE=DATE:20260330", "RRULE:FREQ=WEEKLY;COUNT=2"))
        val both = ICalendar.parse(occurrences(days).expanded(range("2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z"))!!)!!
        assertEquals(listOf("20260328" to "20260330", "20260404" to "20260406"), both.items.map { it.text("DTSTART") to it.text("DTEND") })
        val seconds = calendar(event("DTSTART:20260601T180000Z", "RRULE:FREQ=SECONDLY"))
        assertNull(occurrences(seconds).expanded(range("2026-06-02T00:00:00Z", "2026-07-01T00:00:00Z")))
    }

    @Test
    fun tasksAreWhereTheirDatesAre() {
        fun task(vararg lines: String) = calendar(event(*lines, kind = "VTODO"))
        val june = range("2026-06-01T00:00:00Z", "2026-07-01T00:00:00Z")
        assertTrue(occurrences(task("DUE:20260610T100000Z")).any(june))
        assertFalse(occurrences(task("DUE:20260710T100000Z")).any(june))
        assertTrue(occurrences(task("DTSTART:20260501T100000Z", "DUE:20260710T100000Z")).any(june))
        assertTrue(occurrences(task("SUMMARY:Irgendwann")).any(june), "one without any date is always there")
        assertFalse(occurrences(task("COMPLETED:20260501T100000Z")).any(june))
        assertTrue(occurrences(task("DTSTART:20260101T100000Z", "DUE:20260101T110000Z", "RRULE:FREQ=MONTHLY")).any(june))
    }
}
