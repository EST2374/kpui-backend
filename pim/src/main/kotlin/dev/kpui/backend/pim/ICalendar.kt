package dev.kpui.backend.pim

/**
 * An iCalendar object (RFC 5545) as far as the server has to understand one: for the checks on
 * storing, for a client's search by time, and for free and busy times. Like a vCard, the text
 * itself is stored and given out as it came.
 */
internal class ICalendar private constructor(val root: Component) {
    /** `VEVENT`, `VTODO` or whatever is between a `BEGIN` and its `END`; [name] in upper case. */
    class Component(val name: String, private val begin: ContentLine) {
        /** Its own properties, in order. */
        val properties = ArrayList<ContentLine>()

        /** The components in it: a calendar's events, an event's alarms. */
        val children = ArrayList<Component>()

        private var end: ContentLine? = null

        /** The first property [name], or null. */
        fun first(name: String): ContentLine? = properties.firstOrNull { it.name == name }

        /** The value of the first property [name], or null. */
        fun text(name: String): String? = first(name)?.value?.trim()

        /** Its text, with each of its own properties as [write] has it (null: left out). */
        fun write(out: StringBuilder, write: (ContentLine) -> String? = { it.lines }) {
            out.append(begin.lines)
            for (property in properties) write(property)?.let(out::append)
            for (child in children) child.write(out)
            out.append(end?.lines.orEmpty())
        }

        fun close(line: ContentLine) {
            end = line
        }
    }

    /** What the object is about: its events or its tasks, all of one kind and with one `UID`. */
    val items: List<Component> = root.children.filter { it.name != "VTIMEZONE" }

    /** The kind of [items]: `VEVENT` or `VTODO`. */
    val kind: String get() = items.first().name

    val uid: String? get() = items.firstOrNull()?.text("UID")

    companion object {
        /** The components the server stores; a calendar may take only one of them. */
        val KINDS = listOf("VEVENT", "VTODO")

        /** Deeper than anything in RFC 5545, and far from what would exhaust a stack. */
        private const val MAX_DEPTH = 8

        /** Reads [text], or returns null if it is not exactly one `VCALENDAR` with everything closed. */
        fun parse(text: String): ICalendar? {
            val open = ArrayDeque<Component>()
            var root: Component? = null
            for (line in ContentLine.parse(text) ?: return null) {
                if (root != null) return null
                when (line.name) {
                    "BEGIN" -> {
                        if (open.size == MAX_DEPTH) return null
                        val component = Component(line.value.trim().uppercase(), line)
                        open.lastOrNull()?.children?.add(component)
                        open.addLast(component)
                    }
                    "END" -> {
                        val component = open.removeLastOrNull() ?: return null
                        if (component.name != line.value.trim().uppercase()) return null
                        component.close(line)
                        if (open.isEmpty()) root = component
                    }
                    else -> (open.lastOrNull() ?: return null).properties += line
                }
            }
            return root?.takeIf { it.name == "VCALENDAR" }?.let(::ICalendar)
        }

        /**
         * Why [text] cannot be stored as one item of a calendar (RFC 4791, 4.1), or null if it
         * can: one calendar object of version 2.0 with one event or task, of which it may hold
         * changed occurrences beside the series, and no `METHOD`, which is for messages.
         */
        fun problemWith(text: String): Refusal? {
            fun data(why: String) = Refusal(Name(CAL, "valid-calendar-data"), why)
            fun resource(why: String) = Refusal(Name(CAL, "valid-calendar-object-resource"), why)
            if (!isXmlText(text)) return data("has characters that are not allowed in text")
            val calendar = parse(text) ?: return data("is not an iCalendar object")
            if (calendar.root.text("VERSION") != "2.0") return data("must be an iCalendar object of version 2.0")
            val items = calendar.items
            return when {
                calendar.root.first("METHOD") != null -> resource("must not have a METHOD")
                items.isEmpty() -> resource("has no event or task")
                items.any { it.name !in KINDS } -> Refusal(Name(CAL, "supported-calendar-component"), "may only hold events or tasks")
                items.any { it.name != items.first().name } -> resource("must not hold events and tasks at once")
                items.any { it.text("UID").isNullOrEmpty() } -> resource("must have a UID")
                items.any { it.text("UID") != items.first().text("UID") } -> resource("must be about one event or task: all its parts have one UID")
                calendar.uid!!.length > VCard.MAX_UID -> resource("must have a UID of at most ${VCard.MAX_UID} characters")
                items.count { it.first("RECURRENCE-ID") == null } > 1 -> resource("must hold the event or task itself only once")
                items.any { it.name == "VEVENT" && CalendarTime.of(it.first("DTSTART"), Zones.None) == null } -> data("has an event without a valid DTSTART")
                else -> null
            }
        }
    }
}

/** Why the text of a contact or a calendar item is not stored: the condition of the protocol, and the reason for people. */
internal class Refusal(val condition: Name, val why: String)
