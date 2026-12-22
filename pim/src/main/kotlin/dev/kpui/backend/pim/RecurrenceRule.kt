package dev.kpui.backend.pim

import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields

/**
 * A recurrence rule (`RRULE`, RFC 5545, 3.3.10): `FREQ=MONTHLY;BYDAY=-1FR`. It counts in local
 * time, as the rule does; which moment an occurrence is, is for the time zone to say.
 */
internal class RecurrenceRule private constructor(
    private val unit: ChronoUnit,
    private val interval: Long,
    /** How many occurrences there are, the first one included; null: no such limit. */
    val count: Int?,
    /** The last moment an occurrence may be at, as the rule writes it; null: no such limit. */
    val until: String?,
    private val parts: Map<String, List<Int>>,
    private val weekdays: List<Weekday>,
    private val weekStart: DayOfWeek,
) {
    /** `MO`, or `-1FR`: the last Friday of the month or the year. */
    private class Weekday(val position: Int?, val day: DayOfWeek)

    private val weeks = WeekFields.of(weekStart, 4)

    /**
     * The occurrences of a series that begins at [start], in order. Those before [near] may be
     * left out, except for a rule with a [count], which has to count them. A null at the end says
     * that the search was given up: a rule may ask for the 30th of February for ever.
     */
    fun from(start: LocalDateTime, near: LocalDateTime, allDay: Boolean): Sequence<LocalDateTime?> = sequence {
        val days = Days(start.toLocalDate())
        val first = periodOf(start)
        val skipped = if (count == null && near > start) maxOf(0, unit.between(start, near) / interval - 1) else 0
        // The start is always the first occurrence, also where the rule would not have it.
        if (skipped == 0L) yield(start)
        var steps = 0
        var left = (count ?: Int.MAX_VALUE) - 1
        for (n in 0L until MAX_PERIODS) {
            if (left <= 0) return@sequence
            if (steps > MAX_STEPS) break
            val period = try {
                first.plus((skipped + n) * interval, unit)
            } catch (_: DateTimeException) {
                return@sequence
            }
            if (period.year > MAX_YEAR) return@sequence
            for (occurrence in chosen(occurrences(period, start, days, allDay)) ?: break) {
                if (++steps > MAX_STEPS) break
                if (occurrence <= start) continue
                if (left-- <= 0) return@sequence
                yield(occurrence)
            }
        }
        yield(null)
    }

    /** The beginning of the year, month, week, day, hour... that [start] is in. */
    private fun periodOf(start: LocalDateTime): LocalDateTime = when (unit) {
        ChronoUnit.YEARS -> start.toLocalDate().withDayOfYear(1).atStartOfDay()
        ChronoUnit.MONTHS -> start.toLocalDate().withDayOfMonth(1).atStartOfDay()
        ChronoUnit.WEEKS -> start.toLocalDate().with(TemporalAdjusters.previousOrSame(weekStart)).atStartOfDay()
        else -> start.truncatedTo(unit)
    }

    private fun occurrences(period: LocalDateTime, start: LocalDateTime, days: Days, allDay: Boolean): Sequence<LocalDateTime> {
        val date = period.toLocalDate()
        val dates = when (unit) {
            ChronoUnit.YEARS -> (0 until date.lengthOfYear()).map { date.plusDays(it.toLong()) }
            ChronoUnit.MONTHS -> (0 until date.lengthOfMonth()).map { date.plusDays(it.toLong()) }
            ChronoUnit.WEEKS -> (0 until 7).map { date.plusDays(it.toLong()) }
            else -> listOf(date)
        }.filter(days::match)
        if (dates.isEmpty()) return emptySequence()
        if (allDay) return dates.asSequence().map { it.atStartOfDay() }
        val hours = clock("BYHOUR", ChronoUnit.HOURS, period.hour, start.hour)
        val minutes = clock("BYMINUTE", ChronoUnit.MINUTES, period.minute, start.minute)
        // A leap second (60) is not a time that Java has.
        val seconds = clock("BYSECOND", ChronoUnit.SECONDS, period.second, start.second).filter { it < 60 }
        return dates.asSequence().flatMap { day -> hours.asSequence().flatMap { hour -> minutes.asSequence().flatMap { minute -> seconds.asSequence().map { day.atTime(LocalTime.of(hour, minute, it)) } } } }
    }

    /** The hours (minutes, seconds) of a period: the one it is, if the rule steps by them, or those the rule names. */
    private fun clock(part: String, step: ChronoUnit, period: Int, start: Int): List<Int> {
        val named = parts[part]
        if (unit <= step) return if (named == null || period in named) listOf(period) else emptyList()
        return named?.distinct()?.sorted() ?: listOf(start)
    }

    /** Of the occurrences of one period, those that `BYSETPOS` picks; null if there are too many to pick from. */
    private fun chosen(period: Sequence<LocalDateTime>): Sequence<LocalDateTime>? {
        val positions = parts["BYSETPOS"] ?: return period
        val all = period.take(MAX_SET + 1).toList()
        if (all.size > MAX_SET) return null
        return positions.mapNotNull { all.getOrNull(if (it > 0) it - 1 else all.size + it) }.distinct().sorted().asSequence()
    }

    /** Which days the rule is about, with what it leaves to the day the series [start]s on. */
    private inner class Days(start: LocalDate) {
        private val open = weekdays.isEmpty() && listOf("BYWEEKNO", "BYYEARDAY", "BYMONTHDAY").none { it in parts }
        private val months = parts["BYMONTH"] ?: listOf(start.monthValue).takeIf { open && unit == ChronoUnit.YEARS }
        private val monthDays = parts["BYMONTHDAY"] ?: listOf(start.dayOfMonth).takeIf { open && (unit == ChronoUnit.YEARS || unit == ChronoUnit.MONTHS) }
        private val yearDays = parts["BYYEARDAY"]
        private val weekNumbers = parts["BYWEEKNO"]
        private val days = weekdays.ifEmpty { if (open && unit == ChronoUnit.WEEKS) listOf(Weekday(null, start.dayOfWeek)) else emptyList() }

        fun match(date: LocalDate): Boolean =
            (months == null || date.monthValue in months) &&
                (monthDays == null || either(date.dayOfMonth, date.lengthOfMonth(), monthDays)) &&
                (yearDays == null || either(date.dayOfYear, date.lengthOfYear(), yearDays)) &&
                (weekNumbers == null || either(date.get(weeks.weekOfWeekBasedYear()), date.range(weeks.weekOfWeekBasedYear()).maximum.toInt(), weekNumbers)) &&
                (days.isEmpty() || days.any { matches(it, date) })

        private fun matches(weekday: Weekday, date: LocalDate): Boolean {
            if (weekday.day != date.dayOfWeek) return false
            if (weekday.position == null) return true
            return when {
                unit == ChronoUnit.MONTHS || (unit == ChronoUnit.YEARS && "BYMONTH" in parts) -> nth(date.dayOfMonth, date.lengthOfMonth(), weekday.position)
                unit == ChronoUnit.YEARS -> nth(date.dayOfYear, date.lengthOfYear(), weekday.position)
                else -> true
            }
        }

        /** Whether [day] of [length] days is the [position]th of its weekday, from the end if negative. */
        private fun nth(day: Int, length: Int, position: Int) = if (position > 0) (day - 1) / 7 + 1 == position else (length - day) / 7 + 1 == -position

        /** Whether [wanted] names [number], counted from the start or, negative, from the end of [length]. */
        private fun either(number: Int, length: Int, wanted: List<Int>) = number in wanted || number - length - 1 in wanted
    }

    companion object {
        /** After so many years, months, ... without an end the search is given up. */
        private const val MAX_PERIODS = 50_000L

        /** And after so many occurrences: a rule may ask for every second of every year. */
        private const val MAX_STEPS = 50_000

        /** The most occurrences of one period that `BYSETPOS` picks from. */
        private const val MAX_SET = 10_000

        private const val MAX_YEAR = 9999

        private val UNITS = mapOf(
            "YEARLY" to ChronoUnit.YEARS, "MONTHLY" to ChronoUnit.MONTHS, "WEEKLY" to ChronoUnit.WEEKS, "DAILY" to ChronoUnit.DAYS,
            "HOURLY" to ChronoUnit.HOURS, "MINUTELY" to ChronoUnit.MINUTES, "SECONDLY" to ChronoUnit.SECONDS,
        )
        private val DAYS = DayOfWeek.entries.associateBy { it.name.take(2) }
        private val WEEKDAY = Regex("^([+-]?[0-9]{1,2})?([A-Z]{2})$")
        private val RANGES = mapOf(
            "BYSECOND" to 0..60, "BYMINUTE" to 0..59, "BYHOUR" to 0..23, "BYMONTH" to 1..12,
            "BYMONTHDAY" to -31..31, "BYYEARDAY" to -366..366, "BYWEEKNO" to -53..53, "BYSETPOS" to -366..366,
        )

        /** Reads the value of an `RRULE`, or returns null if it is not one. */
        fun parse(text: String): RecurrenceRule? {
            val fields = text.trim().uppercase().split(';').filter { it.isNotEmpty() }.associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val parts = HashMap<String, List<Int>>()
            for ((name, range) in RANGES) {
                val numbers = (fields[name] ?: continue).split(',').map { it.toIntOrNull()?.takeIf { number -> number in range } ?: return null }
                // Zero is a second, a minute and an hour, but no day, week or position.
                if (range.first < 0 && 0 in numbers) return null
                parts[name] = numbers
            }
            val weekdays = fields["BYDAY"]?.split(',')?.map {
                val match = WEEKDAY.matchEntire(it) ?: return null
                Weekday(match.groupValues[1].takeIf { number -> number.isNotEmpty() }?.toInt()?.also { number -> if (number == 0) return null }, DAYS[match.groupValues[2]] ?: return null)
            }
            return RecurrenceRule(
                unit = UNITS[fields["FREQ"]] ?: return null,
                interval = fields["INTERVAL"]?.let { it.toIntOrNull()?.takeIf { number -> number > 0 } ?: return null }?.toLong() ?: 1,
                count = fields["COUNT"]?.let { it.toIntOrNull()?.takeIf { number -> number > 0 } ?: return null },
                until = fields["UNTIL"],
                parts = parts,
                weekdays = weekdays.orEmpty(),
                weekStart = fields["WKST"]?.let { DAYS[it] ?: return null } ?: DayOfWeek.MONDAY,
            )
        }
    }
}
