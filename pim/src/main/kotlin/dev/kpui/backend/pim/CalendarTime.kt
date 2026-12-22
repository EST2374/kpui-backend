package dev.kpui.backend.pim

import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Turns a local time into a moment. */
internal fun interface Zone {
    fun instant(local: LocalDateTime): Instant

    companion object {
        val UTC = Zone { it.toInstant(ZoneOffset.UTC) }

        /**
         * A zone that Java knows. A time that the clocks skip in spring is read with the offset
         * from before, one that comes twice in autumn is the first one, as RFC 5545 wants it.
         */
        fun of(id: ZoneId) = Zone { it.atZone(id).toInstant() }
    }
}

/** The time zones of one iCalendar object by their `TZID`. */
internal fun interface Zones {
    /** The zone named [id]; a time without one gets the calendar's (null). */
    fun zone(id: String?): Zone

    companion object {
        /** For looking at a time without asking which moment it is. */
        val None = Zones { Zone.UTC }

        private val known = ZoneId.getAvailableZoneIds()

        /** The IANA zone that [id] names, also behind the prefix of the program that wrote it (`/mozilla.org/.../Europe/Vienna`). */
        fun iana(id: String): ZoneId? {
            var rest = id.trim().trim('/')
            while (true) {
                if (rest in known) return ZoneId.of(rest)
                if ('/' !in rest) return null
                rest = rest.substringAfter('/')
            }
        }

        /**
         * The zones of [calendar], with [default] for times that name none. A name that is not
         * IANA's (Outlook's `W. Europe Standard Time`) is looked up in the object's own `VTIMEZONE`.
         */
        fun of(calendar: ICalendar.Component, default: ZoneId): Zones {
            val found = HashMap<String, Zone>()
            val fallback = Zone.of(default)
            return Zones { id ->
                if (id == null) fallback else found.getOrPut(id) {
                    val described = calendar.children.firstOrNull { it.name == "VTIMEZONE" && it.text("TZID") == id }
                    (iana(id) ?: described?.text("X-LIC-LOCATION")?.let(::iana))?.let(Zone::of) ?: described?.let(DescribedZone::of) ?: fallback
                }
            }
        }
    }
}

/** A zone as a `VTIMEZONE` describes it (RFC 5545, 3.6.5): when standard and daylight time begin. */
internal class DescribedZone private constructor(private val observances: List<Observance>) : Zone {
    private class Observance(val start: LocalDateTime, val before: ZoneOffset, val offset: ZoneOffset, val rule: RecurrenceRule?, val dates: List<LocalDateTime>) {
        /** The last time at or before [local] that it began. */
        fun last(local: LocalDateTime): LocalDateTime? {
            if (local < start) return null
            val byRule = rule?.from(start, near = local.minusYears(2), allDay = false)?.takeWhile { it != null && it <= local }?.lastOrNull()
            return (dates.filter { it <= local } + listOfNotNull(byRule, start)).max()
        }
    }

    override fun instant(local: LocalDateTime): Instant {
        val current = observances.mapNotNull { observance -> observance.last(local)?.let { it to observance } }.maxByOrNull { it.first }?.second
        return local.toInstant(current?.offset ?: observances.minBy { it.start }.before)
    }

    companion object {
        fun of(component: ICalendar.Component): Zone? {
            val observances = component.children.mapNotNull { part ->
                val start = CalendarTime.of(part.first("DTSTART"), Zones.None)?.local ?: return@mapNotNull null
                val offset = part.text("TZOFFSETTO")?.let(::offset) ?: return@mapNotNull null
                Observance(
                    start, part.text("TZOFFSETFROM")?.let(::offset) ?: offset, offset, part.text("RRULE")?.let(RecurrenceRule::parse),
                    part.properties.filter { it.name == "RDATE" }.flatMap { CalendarTime.all(it, Zones.None) }.map { it.local },
                )
            }
            return if (observances.isEmpty()) null else DescribedZone(observances)
        }

        private fun offset(text: String): ZoneOffset? = try {
            ZoneOffset.of(text)
        } catch (_: DateTimeException) {
            null
        }
    }
}

/** A `DATE` ([date]) or a `DATE-TIME` in its zone. */
internal class CalendarTime(val local: LocalDateTime, val date: Boolean, val zone: Zone) {
    val instant: Instant get() = zone.instant(local)

    /** The same kind of time at [local]. */
    fun at(local: LocalDateTime) = CalendarTime(local, date, zone)

    companion object {
        private val DATE = DateTimeFormatter.ofPattern("uuuuMMdd")
        private val DATE_TIME = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
        private val UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        /** The time of a property such as `DTSTART`, or null if there is none that can be read. */
        fun of(line: ContentLine?, zones: Zones): CalendarTime? = line?.let { of(it.value.trim(), it.parameter("TZID"), zones) }

        /** Every time of a property that takes several, `EXDATE` or `RDATE`; of a period its beginning. */
        fun all(line: ContentLine, zones: Zones): List<CalendarTime> =
            line.value.split(',').mapNotNull { of(it.trim().substringBefore('/'), line.parameter("TZID"), zones) }

        fun of(text: String, zone: String?, zones: Zones): CalendarTime? = try {
            when (text.length) {
                8 -> CalendarTime(LocalDate.parse(text, DATE).atStartOfDay(), date = true, zones.zone(null))
                15 -> CalendarTime(LocalDateTime.parse(text, DATE_TIME), date = false, zones.zone(zone))
                16 -> if (text.endsWith('Z')) CalendarTime(LocalDateTime.parse(text.dropLast(1), DATE_TIME), date = false, Zone.UTC) else null
                else -> null
            }
        } catch (_: DateTimeException) {
            null
        }

        /** [instant] as iCalendar writes a moment: `20261222T140000Z`. */
        fun utc(instant: Instant): String = UTC.format(instant)

        /** The day of [time] as iCalendar writes it: `20261222`. */
        fun day(time: LocalDateTime): String = DATE.format(time)
    }
}

/** A `DURATION` (RFC 5545, 3.3.6): days are days of the calendar, the rest is exact. */
internal class CalendarDuration(private val days: Period, private val exact: Duration) {
    fun after(time: CalendarTime): Instant = time.at(time.local.plus(days)).instant.plus(exact)

    companion object {
        private val DURATION = Regex("^([+-])?P(?:([0-9]{1,6})W)?(?:([0-9]{1,6})D)?(?:T(?:([0-9]{1,6})H)?(?:([0-9]{1,6})M)?(?:([0-9]{1,9})S)?)?$")

        fun parse(text: String): CalendarDuration? {
            val match = DURATION.matchEntire(text.trim().uppercase()) ?: return null
            val sign = if (match.groupValues[1] == "-") -1 else 1
            fun part(index: Int) = match.groupValues[index].ifEmpty { "0" }.toLong() * sign
            return CalendarDuration(Period.ofDays((part(2) * 7 + part(3)).toInt()), Duration.ofHours(part(4)).plusMinutes(part(5)).plusSeconds(part(6)))
        }
    }
}
