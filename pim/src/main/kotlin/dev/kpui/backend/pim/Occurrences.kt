package dev.kpui.backend.pim

import org.w3c.dom.Element
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** A stretch of time from [start] up to, but not including, [end]. */
internal class TimeRange(val start: Instant, val end: Instant) {
    companion object {
        /** The range that the `start` and `end` of [element] name, of which one may be missing; null if they are no range. */
        fun of(element: Element): TimeRange? {
            val start = element.getAttribute("start")
            val end = element.getAttribute("end")
            fun moment(text: String, missing: Instant): Instant? = if (text.isEmpty()) missing else CalendarTime.of(text, null, Zones.None)?.takeIf { text.endsWith('Z') }?.instant
            val range = TimeRange(moment(start, EARLIEST) ?: return null, moment(end, LATEST) ?: return null)
            return range.takeIf { (start.isNotEmpty() || end.isNotEmpty()) && it.start < it.end }
        }

        private val EARLIEST = Instant.parse("0001-01-01T00:00:00Z")
        private val LATEST = Instant.parse("9999-12-31T00:00:00Z")
    }
}

/**
 * When the events or tasks of an iCalendar object are: every occurrence of a series, with the
 * ones that were changed or cancelled on their own. Times without a zone are read in the
 * [zone] of the calendar.
 */
internal class Occurrences(private val calendar: ICalendar, zone: ZoneId) {
    /**
     * One occurrence: which [component] describes it, when it is, and as which occurrence of the
     * series (null if it is no series).
     */
    class Occurrence(val component: ICalendar.Component, val start: CalendarTime?, val end: Instant?, val id: CalendarTime?) {
        /** When an event ends: one that does not say lasts its day, or is a moment (RFC 5545, 3.6.1). */
        val until: Instant? get() = end ?: start?.let { if (it.date) it.at(it.local.plusDays(1)).instant else it.instant }
    }

    /** What [within] found; [complete] is false if it stopped before the end of the range. */
    class Found(val occurrences: List<Occurrence>, val complete: Boolean)

    private val zones = Zones.of(calendar.root, zone)
    private val changed = calendar.items.filter { it.first("RECURRENCE-ID") != null }
    private val master = calendar.items.firstOrNull { it.first("RECURRENCE-ID") == null }

    /** Whether the object is a series, or parts of one. */
    val recurs: Boolean = changed.isNotEmpty() || master?.properties.orEmpty().any { it.name == "RRULE" || it.name == "RDATE" }

    /** Whether any occurrence is in [range]; a rule too odd to follow to its end counts as one that is. */
    fun any(range: TimeRange): Boolean = within(range, 1).let { it.occurrences.isNotEmpty() || !it.complete }

    /** The occurrences in [range], at most [limit]. */
    fun within(range: TimeRange, limit: Int): Found {
        val found = ArrayList<Occurrence>()
        for (component in changed) {
            val id = CalendarTime.of(component.first("RECURRENCE-ID"), zones)
            occurrence(component, CalendarTime.of(component.first("DTSTART"), zones), id).takeIf { it.isIn(range) }?.let(found::add)
        }
        var complete = true
        if (master != null) {
            val replaced = changed.mapNotNull { CalendarTime.of(it.first("RECURRENCE-ID"), zones)?.instant }.toSet()
            for (start in starts(master, range)) {
                if (found.size >= limit) return Found(found, complete = false)
                if (start == null) {
                    complete = false
                } else if (start.instant !in replaced) {
                    occurrence(master, start, start.takeIf { recurs }).takeIf { it.isIn(range) }?.let(found::add)
                }
            }
            if (master.first("DTSTART") == null) occurrence(master, null, null).takeIf { it.isIn(range) }?.let(found::add)
        }
        return Found(found.sortedBy { it.start?.instant ?: it.end ?: Instant.MIN }, complete)
    }

    /** When the occurrences of [component] begin that can matter for [range]; null where the search was given up. */
    private fun starts(component: ICalendar.Component, range: TimeRange): Sequence<CalendarTime?> = sequence {
        val first = CalendarTime.of(component.first("DTSTART"), zones) ?: return@sequence
        val rules = component.properties.filter { it.name == "RRULE" }.mapNotNull { RecurrenceRule.parse(it.value) }
        val dates = component.properties.filter { it.name == "RDATE" }.flatMap { CalendarTime.all(it, zones) }
        val excluded = component.properties.filter { it.name == "EXDATE" }.flatMap { CalendarTime.all(it, zones) }
        val excludedMoments = excluded.map { it.instant }.toSet()
        val excludedDays = if (first.date) emptySet() else excluded.filter { it.date }.map { it.local.toLocalDate() }.toSet()
        fun out(time: CalendarTime) = time.instant in excludedMoments || time.local.toLocalDate() in excludedDays
        // What began before the range may still last into it; two days more for the zones.
        val length = end(component, first)?.let { Duration.between(first.instant, it) }?.takeIf { !it.isNegative } ?: Duration.ZERO
        val near = LocalDateTime.ofInstant(range.start, ZoneOffset.UTC).minusDays(2).minusSeconds(minOf(length.seconds, MAX_LENGTH))
        val seen = HashSet<Instant>()
        for (time in listOf(first) + dates) if (seen.add(time.instant) && !out(time)) yield(time)
        for (rule in rules) {
            val until = rule.until?.let { CalendarTime.of(it, null, zones) }
            for (local in rule.from(first.local, near, first.date)) {
                if (local == null) {
                    yield(null)
                    break
                }
                val time = first.at(local)
                val moment = time.instant
                if (moment >= range.end || (until != null && (if (until.date || first.date) local.toLocalDate() > until.local.toLocalDate() else moment > untilOf(until, first)))) break
                if ((moment in seen) || out(time)) continue
                yield(time)
            }
        }
    }

    /** An `UNTIL` without a zone is in the one of the series. */
    private fun untilOf(until: CalendarTime, first: CalendarTime): Instant = if (until.zone === Zone.UTC) until.instant else first.zone.instant(until.local)

    private fun occurrence(component: ICalendar.Component, start: CalendarTime?, id: CalendarTime?): Occurrence {
        val first = CalendarTime.of(component.first("DTSTART"), zones)
        val end = if (start == null || first == null) CalendarTime.of(component.first("DUE"), zones)?.instant else {
            // Every occurrence lasts as long as the first one (RFC 5545, 3.8.5.3).
            component.first("DURATION")?.let { CalendarDuration.parse(it.value) }?.after(start)
                ?: end(component, first)?.let { end ->
                    if (first.date) start.at(start.local.plus(Duration.between(first.local, endLocal(component) ?: first.local))).instant else start.instant.plus(Duration.between(first.instant, end))
                }
        }
        return Occurrence(component, start, end, id)
    }

    private fun endLocal(component: ICalendar.Component): LocalDateTime? = CalendarTime.of(component.first(endName(component)), zones)?.local

    private fun endName(component: ICalendar.Component) = if (component.name == "VTODO") "DUE" else "DTEND"

    /** When [component], which begins at [first], ends; null if it does not say. */
    private fun end(component: ICalendar.Component, first: CalendarTime): Instant? =
        CalendarTime.of(component.first(endName(component)), zones)?.instant ?: component.first("DURATION")?.let { CalendarDuration.parse(it.value) }?.after(first)

    /** Whether the occurrence is in [range], as RFC 4791 (9.9) defines it for events and for tasks. */
    private fun Occurrence.isIn(range: TimeRange): Boolean {
        val begin = start?.instant
        if (component.name == "VTODO") return taskIsIn(range, begin)
        begin ?: return false
        val until = until ?: begin
        return if (until > begin) range.start < until && range.end > begin else range.start <= begin && range.end > begin
    }

    private fun Occurrence.taskIsIn(range: TimeRange, begin: Instant?): Boolean {
        val due = end
        val completed = CalendarTime.of(component.first("COMPLETED"), zones)?.instant
        val created = CalendarTime.of(component.first("CREATED"), zones)?.instant
        return when {
            begin != null && due != null -> (range.start < due || range.start <= begin) && (range.end > begin || range.end >= due)
            begin != null -> range.start <= begin && range.end > begin
            due != null -> range.start < due && range.end >= due
            completed != null && created != null -> (range.start <= created || range.start <= completed) && (range.end >= created || range.end >= completed)
            completed != null -> range.start <= completed && range.end >= completed
            created != null -> range.end > created
            else -> true
        }
    }

    // ---- what a client gets instead of the series ----

    /**
     * The object with every occurrence in [range] as an event of its own, times in UTC and no
     * rules (`expand`, RFC 4791, 9.6.5), or null if there are too many of them.
     */
    fun expanded(range: TimeRange): String? {
        val found = within(range, MAX_EXPANDED)
        if (!found.complete) return null
        val out = StringBuilder("BEGIN:VCALENDAR\r\n")
        for (property in calendar.root.properties) out.append(property.lines)
        for (occurrence in found.occurrences) {
            if (out.length > MAX_EXPANDED_LENGTH) return null
            val identified = occurrence.id == null || occurrence.component.first("RECURRENCE-ID") != null
            occurrence.component.write(out) { line ->
                when (line.name) {
                    "RRULE", "RDATE", "EXDATE", "EXRULE" -> null
                    "DTSTART" -> (occurrence.start?.let { line("DTSTART", it) } ?: line.lines) + if (identified) "" else line("RECURRENCE-ID", occurrence.id)
                    "DTEND", "DUE" -> occurrence.end?.let { line(line.name, if (occurrence.start?.date == true) occurrence.start.at(dayOf(occurrence, it)) else CalendarTime(LocalDateTime.ofInstant(it, ZoneOffset.UTC), false, Zone.UTC)) } ?: line.lines
                    "RECURRENCE-ID" -> occurrence.id?.let { line("RECURRENCE-ID", it) } ?: line.lines
                    else -> line.lines
                }
            }
        }
        return out.append("END:VCALENDAR\r\n").toString()
    }

    /** The local day on which an all-day [occurrence] that ends at [end] does so. */
    private fun dayOf(occurrence: Occurrence, end: Instant): LocalDateTime {
        val start = occurrence.start!!
        return start.local.toLocalDate().plusDays(Math.round(Duration.between(start.instant, end).toHours() / 24.0)).atStartOfDay()
    }

    private fun line(name: String, time: CalendarTime): String =
        if (time.date) "$name;VALUE=DATE:${CalendarTime.day(time.local)}\r\n" else "$name:${CalendarTime.utc(time.instant)}\r\n"

    companion object {
        /** The most occurrences of one series that are written out. */
        const val MAX_EXPANDED = 5_000

        /** And the most text: a long description is repeated with every occurrence. */
        private const val MAX_EXPANDED_LENGTH = 4_000_000

        /** An event longer than ten years is looked for as if it lasted ten. */
        private const val MAX_LENGTH = 10L * 366 * 24 * 3600
    }
}
