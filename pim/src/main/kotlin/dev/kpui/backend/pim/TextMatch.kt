package dev.kpui.backend.pim

import org.w3c.dom.Element

/** Thrown for a comparison the server does not have (`supported-collation`). */
internal class UnknownCollation : RuntimeException(null, null, false, false)

/** The `text-match` of a filter in CardDAV (RFC 6352, 10.5.4) and CalDAV (RFC 4791, 9.7.5). */
internal object TextMatch {
    /** How texts are compared: without regard to case in ASCII or everywhere, or exactly. */
    val COLLATIONS = listOf("i;ascii-casemap", "i;unicode-casemap", "i;octet")

    /** What tells whether a text matches [element]; [default] is the collation where it names none. */
    fun of(element: Element, default: String): (String) -> Boolean {
        val fold: (String) -> String = when (element.getAttribute("collation").ifEmpty { default }) {
            "i;ascii-casemap" -> ::asciiLowercase
            "i;unicode-casemap", "default" -> String::lowercase
            "i;octet" -> { text -> text }
            else -> throw UnknownCollation()
        }
        val wanted = fold(element.textContent)
        val negated = element.getAttribute("negate-condition") == "yes"
        val compare: (String) -> Boolean = when (element.getAttribute("match-type")) {
            "equals" -> { text -> text == wanted }
            "starts-with" -> { text -> text.startsWith(wanted) }
            "ends-with" -> { text -> text.endsWith(wanted) }
            else -> { text -> wanted in text }
        }
        return { text -> compare(fold(text)) != negated }
    }

    private fun asciiLowercase(text: String) = String(CharArray(text.length) { if (text[it] in 'A'..'Z') text[it] + 32 else text[it] })

    /** A property's text as a person wrote it: vCard and iCalendar escape commas, semicolons and line ends. */
    fun unescaped(value: String): String {
        if ('\\' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            if (value[i] == '\\' && i + 1 < value.length) {
                i++
                out.append(if (value[i] == 'n' || value[i] == 'N') '\n' else value[i])
            } else {
                out.append(value[i])
            }
            i++
        }
        return out.toString()
    }
}
