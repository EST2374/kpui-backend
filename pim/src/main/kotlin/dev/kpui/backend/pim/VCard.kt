package dev.kpui.backend.pim

/**
 * A vCard (version 3.0, RFC 2426) as far as the server has to understand one: its properties
 * with their parameters, for the checks on storing, for a client's filters, and to answer with
 * some of the properties only. The text itself is stored and given out as it came, so nothing
 * that the server does not know is ever lost.
 */
internal class VCard private constructor(
    val properties: List<Property>,
) {
    /**
     * One property: `item1.TEL;TYPE=CELL:+49 151 2345678`. [name] is in upper case and without
     * the group, [lines] is the text it came as, folded lines and line ends included.
     */
    class Property(val name: String, val parameters: List<Parameter>, val value: String, val lines: String)

    /** One parameter with its values, the quotes around them removed; [name] in upper case. */
    class Parameter(val name: String, val values: List<String>)

    /** The value of the first property [name], if there is one with text in it. */
    fun first(name: String): String? = properties.firstOrNull { it.name == name }?.value?.trim()?.takeIf { it.isNotEmpty() }

    /** The card with the properties [names] only, as an `address-data` of a report may ask for. */
    fun only(names: Set<String>): String =
        properties.filter { it.name in names || it.name in FRAME }.joinToString("") { it.lines }

    companion object {
        /** The version of vCard the server takes; every CardDAV server and client has it (RFC 6352, 5.1). */
        const val VERSION = "3.0"

        /** The longest `UID`, which is also a column of the index. */
        const val MAX_UID = 255

        private val FRAME = setOf("BEGIN", "VERSION", "END")

        /**
         * The problem with [text] as one contact of an address book, or null if it can be
         * stored: exactly one vCard 3.0 with a `UID`, and no characters that XML cannot carry
         * (a client could store such a contact but never read it).
         */
        fun problemWith(text: String): String? {
            if (text.indices.any { !isXmlChar(text, it) }) return "has characters that are not allowed in text"
            val card = parse(text) ?: return "is not a vCard"
            val names = card.properties.map { it.name }
            return when {
                names.first() != "BEGIN" || names.last() != "END" || !card.properties.first().value.trim().equals("VCARD", ignoreCase = true) ->
                    "must begin with BEGIN:VCARD and end with END:VCARD"
                names.count { it == "BEGIN" } != 1 || names.count { it == "END" } != 1 -> "must be a single vCard"
                card.first("VERSION") != VERSION -> "must be a vCard of version $VERSION"
                names.count { it == "UID" } != 1 || card.first("UID") == null -> "must have one UID"
                card.first("UID")!!.length > MAX_UID -> "must have a UID of at most $MAX_UID characters"
                else -> null
            }
        }

        /** Reads [text], or returns null if a line of it is no property. */
        fun parse(text: String): VCard? {
            val properties = ArrayList<Property>()
            var start = 0
            while (start < text.length) {
                var end = lineEnd(text, start)
                val line = StringBuilder(text.substring(start, end).trimEnd('\r', '\n'))
                // A line that begins with a space or a tab continues the one before it.
                while (end < text.length && (text[end] == ' ' || text[end] == '\t')) {
                    val next = lineEnd(text, end)
                    line.append(text.substring(end + 1, next).trimEnd('\r', '\n'))
                    end = next
                }
                if (line.isNotBlank()) properties += property(line.toString(), text.substring(start, end)) ?: return null
                start = end
            }
            return if (properties.isEmpty()) null else VCard(properties)
        }

        private fun lineEnd(text: String, start: Int): Int = text.indexOf('\n', start).let { if (it < 0) text.length else it + 1 }

        private fun property(line: String, lines: String): Property? {
            val colon = unquoted(line, 0) { it == ':' }
            if (colon <= 0) return null
            val parts = split(line.substring(0, colon), ';')
            val name = parts.first().substringAfterLast('.').trim().uppercase()
            if (!NAME.matches(name)) return null
            val parameters = parts.drop(1).map { part ->
                // `TEL;CELL:` is vCard 2.1's short form of a type, which some apps still write.
                if ('=' !in part) return@map Parameter("TYPE", listOf(part.trim()))
                Parameter(part.substringBefore('=').trim().uppercase(), split(part.substringAfter('='), ',').map { it.trim().removeSurrounding("\"") })
            }
            return Property(name, parameters, line.substring(colon + 1), lines)
        }

        private fun split(text: String, separator: Char): List<String> {
            val parts = ArrayList<String>()
            var start = 0
            while (true) {
                val end = unquoted(text, start) { it == separator }
                if (end < 0) return parts.apply { add(text.substring(start)) }
                parts += text.substring(start, end)
                start = end + 1
            }
        }

        /** The first character from [from] that [matches] outside of quotes, or -1. */
        private inline fun unquoted(text: String, from: Int, matches: (Char) -> Boolean): Int {
            var quoted = false
            for (i in from until text.length) {
                if (text[i] == '"') quoted = !quoted else if (!quoted && matches(text[i])) return i
            }
            return -1
        }

        private val NAME = Regex("^[A-Z0-9-]+$")
    }
}

/** Whether the character of [text] at [index] may stand in XML 1.0 (a surrogate only with its other half). */
internal fun isXmlChar(text: String, index: Int): Boolean {
    val c = text[index]
    return when {
        c == '\t' || c == '\n' || c == '\r' -> true
        c < ' ' || c == '\uFFFE' || c == '\uFFFF' -> false
        c.isHighSurrogate() -> index + 1 < text.length && text[index + 1].isLowSurrogate()
        c.isLowSurrogate() -> index > 0 && text[index - 1].isHighSurrogate()
        else -> true
    }
}
