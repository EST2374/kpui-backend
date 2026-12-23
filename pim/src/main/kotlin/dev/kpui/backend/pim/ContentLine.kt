package dev.kpui.backend.pim

/** One parameter of a [ContentLine] with its values, the quotes around them removed; [name] in upper case. */
internal class Parameter(val name: String, val values: List<String>)

/**
 * One property of a vCard or an iCalendar object, which share their syntax (RFC 2425, RFC 5545
 * section 3.1): `item1.TEL;TYPE=CELL:+49 151 2345678`. [name] is in upper case and without the
 * group, [lines] is the text it came as, folded lines and line ends included.
 */
internal class ContentLine(val name: String, val parameters: List<Parameter>, val value: String, val lines: String) {
    /** The first value of the parameter [name], or null. */
    fun parameter(name: String): String? = parameters.firstOrNull { it.name == name }?.values?.firstOrNull()

    companion object {
        /** Reads the lines of [text], or returns null if one of them is no property, or there are none. */
        fun parse(text: String): List<ContentLine>? {
            val properties = ArrayList<ContentLine>()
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
            return properties.takeIf { it.isNotEmpty() }
        }

        private fun lineEnd(text: String, start: Int): Int = text.indexOf('\n', start).let { if (it < 0) text.length else it + 1 }

        private fun property(line: String, lines: String): ContentLine? {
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
            return ContentLine(name, parameters, line.substring(colon + 1), lines)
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

/** Whether [text] has only characters that XML can carry, without which a DAV client could never read it. */
internal fun isXmlText(text: String): Boolean = text.indices.all { isXmlChar(text, it) }

/** Whether the character of [text] at [index] may stand in XML 1.0 (a surrogate only with its other half). */
private fun isXmlChar(text: String, index: Int): Boolean {
    val c = text[index]
    return when {
        c == '\t' || c == '\n' || c == '\r' -> true
        c < ' ' || c == '\uFFFE' || c == '\uFFFF' -> false
        c.isHighSurrogate() -> index + 1 < text.length && text[index + 1].isLowSurrogate()
        c.isLowSurrogate() -> index > 0 && text[index - 1].isHighSurrogate()
        else -> true
    }
}
