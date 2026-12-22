package dev.kpui.backend.pim

import java.time.Instant
import java.time.ZoneId

/** Collects when the events of a calendar keep somebody busy (`free-busy-query`, RFC 4791, 7.10). */
internal class FreeBusy(private val range: TimeRange, private val zone: ZoneId) {
    private class Period(val type: String, val start: Instant, val end: Instant)

    private val periods = ArrayList<Period>()

    /** False once there were more occurrences than the server looks at. */
    var complete: Boolean = true
        private set

    /** Adds the events of [calendar]; tasks take no time, nor do cancelled events or those marked as free. */
    fun add(calendar: ICalendar) {
        if (!complete || calendar.kind != "VEVENT") return
        val found = Occurrences(calendar, zone).within(range, Occurrences.MAX_EXPANDED)
        if (!found.complete || periods.size > MAX_PERIODS) complete = false
        for (occurrence in found.occurrences) {
            val status = occurrence.component.text("STATUS")?.uppercase()
            if (status == "CANCELLED" || occurrence.component.text("TRANSP").equals("TRANSPARENT", ignoreCase = true)) continue
            val start = maxOf(occurrence.start?.instant ?: continue, range.start)
            val end = minOf(occurrence.until ?: continue, range.end)
            if (end > start) periods += Period(if (status == "TENTATIVE") "BUSY-TENTATIVE" else "BUSY", start, end)
        }
    }

    /** The answer as an iCalendar object, made at [now]: periods that touch are one, and nothing says what they are. */
    fun text(now: Instant): String = buildString {
        append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//kpui//kpui-backend//EN\r\nBEGIN:VFREEBUSY\r\n")
        append("DTSTAMP:${CalendarTime.utc(now)}\r\nDTSTART:${CalendarTime.utc(range.start)}\r\nDTEND:${CalendarTime.utc(range.end)}\r\n")
        for ((type, all) in periods.groupBy { it.type }.toSortedMap()) {
            var open: Period? = null
            for (period in all.sortedBy { it.start }) {
                val before = open
                open = if (before != null && period.start <= before.end) Period(type, before.start, maxOf(before.end, period.end)) else period.also { before?.let { line(it) } }
            }
            open?.let { line(it) }
        }
        append("END:VFREEBUSY\r\nEND:VCALENDAR\r\n")
    }

    private fun StringBuilder.line(period: Period) {
        append("FREEBUSY;FBTYPE=${period.type}:${CalendarTime.utc(period.start)}/${CalendarTime.utc(period.end)}\r\n")
    }

    private companion object {
        const val MAX_PERIODS = 50_000
    }
}
