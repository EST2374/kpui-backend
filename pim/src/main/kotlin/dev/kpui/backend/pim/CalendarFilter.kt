package dev.kpui.backend.pim

import org.w3c.dom.Element
import java.time.ZoneId

/** The filter of a `calendar-query` (RFC 4791, 9.7): which events or tasks a client is looking for. */
internal class CalendarFilter private constructor(private val matches: (ICalendar, ZoneId) -> Boolean) {
    /** Whether [calendar] is one of them; times without a zone are in [zone]. */
    fun matches(calendar: ICalendar, zone: ZoneId): Boolean = matches.invoke(calendar, zone)

    /** Thrown for a filter the server does not have (`CALDAV:supported-filter`), or that is none (`valid-filter`). */
    class Unsupported(val condition: Name) : RuntimeException(null, null, false, false)

    companion object {
        /** Reads the `filter` element, which has one `comp-filter` for `VCALENDAR`. */
        fun of(filter: Element?): CalendarFilter {
            val root = filter?.elements.orEmpty().singleOrNull()?.takeIf { it.name == COMPONENT && it.getAttribute("name").equals("VCALENDAR", ignoreCase = true) } ?: throw invalid()
            if (root.child(CAL, "is-not-defined") != null) return CalendarFilter { _, _ -> false }
            if (root.child(CAL, "time-range") != null) throw Unsupported(Name(CAL, "supported-filter"))
            val own = conditions(root)
            val components = root.elements.filter { it.name == COMPONENT }.map(::item)
            return CalendarFilter { calendar, zone -> own(calendar.root, Zones.None) && components.all { it(calendar, zone) } }
        }

        /** An event, a task or a time zone. */
        private fun item(element: Element): (ICalendar, ZoneId) -> Boolean {
            val name = element.getAttribute("name").uppercase()
            if (element.child(CAL, "is-not-defined") != null) return { calendar, _ -> calendar.root.children.none { it.name == name } }
            val range = element.child(CAL, "time-range")?.let(::range)
            if (range != null && name !in ICalendar.KINDS) throw Unsupported(Name(CAL, "supported-filter"))
            val own = conditions(element)
            val inside = element.elements.filter { it.name == COMPONENT }.map(::part)
            return { calendar, zone ->
                val zones = Zones.of(calendar.root, zone)
                calendar.root.children.any { component -> component.name == name && own(component, zones) && inside.all { it(component, zones) } } &&
                    (range == null || Occurrences(calendar, zone).any(range))
            }
        }

        /** What is in an event or a task: its alarms. When one rings is not looked for. */
        private fun part(element: Element): (ICalendar.Component, Zones) -> Boolean {
            val name = element.getAttribute("name").uppercase()
            if (element.child(CAL, "is-not-defined") != null) return { parent, _ -> parent.children.none { it.name == name } }
            if (element.child(CAL, "time-range") != null || element.child(CAL, "comp-filter") != null) throw Unsupported(Name(CAL, "supported-filter"))
            val own = conditions(element)
            return { parent, zones -> parent.children.any { it.name == name && own(it, zones) } }
        }

        /** The `prop-filter`s of [element], which all have to hold for a component. */
        private fun conditions(element: Element): (ICalendar.Component, Zones) -> Boolean {
            val properties = element.elements.filter { it.name == Name(CAL, "prop-filter") }.map(::property)
            return { component, zones -> properties.all { it(component, zones) } }
        }

        private fun property(element: Element): (ICalendar.Component, Zones) -> Boolean {
            val name = element.getAttribute("name").uppercase()
            if (element.child(CAL, "is-not-defined") != null) return { component, _ -> component.first(name) == null }
            val text = element.child(CAL, "text-match")?.let { TextMatch.of(it, ASCII) }
            val range = element.child(CAL, "time-range")?.let(::range)
            val parameters = element.elements.filter { it.name == Name(CAL, "param-filter") }.map(::parameter)
            return { component, zones ->
                component.properties.any { line ->
                    line.name == name && (text == null || text(TextMatch.unescaped(line.value))) && parameters.all { it(line) } &&
                        (range == null || CalendarTime.of(line, zones)?.instant?.let { it >= range.start && it < range.end } == true)
                }
            }
        }

        private fun parameter(element: Element): (ContentLine) -> Boolean {
            val name = element.getAttribute("name").uppercase()
            if (element.child(CAL, "is-not-defined") != null) return { line -> line.parameters.none { it.name == name } }
            val match = element.child(CAL, "text-match")?.let { TextMatch.of(it, ASCII) } ?: { true }
            return { line -> line.parameters.any { it.name == name && it.values.any(match) } }
        }

        private fun range(element: Element): TimeRange = TimeRange.of(element) ?: throw invalid()

        private fun invalid() = Unsupported(Name(CAL, "valid-filter"))

        private val COMPONENT = Name(CAL, "comp-filter")
        private const val ASCII = "i;ascii-casemap"
    }
}
