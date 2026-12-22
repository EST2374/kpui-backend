package dev.kpui.backend.pim

import org.w3c.dom.Element

/** The filter of an `addressbook-query` (RFC 6352, 10.5): which contacts a client is looking for. */
internal class ContactFilter private constructor(private val matches: (VCard) -> Boolean) {
    /** Whether [card] is one of them. */
    fun matches(card: VCard): Boolean = matches.invoke(card)

    /** Thrown for a comparison the server does not have (`CARDDAV:supported-collation`). */
    class UnknownCollation : RuntimeException(null, null, false, false)

    companion object {
        /** How texts are compared: both without regard to case, the first in ASCII only. */
        val COLLATIONS = listOf("i;ascii-casemap", "i;unicode-casemap")

        /** Reads the `filter` element; without one, or with an empty one, everything matches. */
        fun of(filter: Element?): ContactFilter {
            val conditions = filter?.elements.orEmpty().filter { it.name == Name(CARD, "prop-filter") }.map(::property)
            if (conditions.isEmpty()) return ContactFilter { true }
            return ContactFilter(combined(filter!!, conditions))
        }

        private fun <T> combined(element: Element, conditions: List<(T) -> Boolean>): (T) -> Boolean =
            if (element.getAttribute("test") == "allof") { value -> conditions.all { it(value) } } else { value -> conditions.any { it(value) } }

        private fun property(element: Element): (VCard) -> Boolean {
            val name = element.getAttribute("name").substringAfterLast('.').uppercase()
            if (element.child(CARD, "is-not-defined") != null) return { card -> card.properties.none { it.name == name } }
            val conditions = element.elements.mapNotNull { child ->
                when (child.name) {
                    Name(CARD, "text-match") -> textMatch(child).let { match -> { property: VCard.Property -> match(unescaped(property.value)) } }
                    Name(CARD, "param-filter") -> parameter(child)
                    else -> null
                }
            }
            val holds = if (conditions.isEmpty()) { _: VCard.Property -> true } else combined(element, conditions)
            return { card -> card.properties.any { it.name == name && holds(it) } }
        }

        private fun parameter(element: Element): (VCard.Property) -> Boolean {
            val name = element.getAttribute("name").uppercase()
            if (element.child(CARD, "is-not-defined") != null) return { property -> property.parameters.none { it.name == name } }
            val match = element.child(CARD, "text-match")?.let(::textMatch) ?: { true }
            return { property -> property.parameters.any { it.name == name && it.values.any(match) } }
        }

        private fun textMatch(element: Element): (String) -> Boolean {
            val collation = element.getAttribute("collation").ifEmpty { COLLATIONS[1] }
            if (collation !in COLLATIONS && collation != "default") throw UnknownCollation()
            val fold: (String) -> String = if (collation == COLLATIONS[0]) ::asciiLowercase else String::lowercase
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

        /** A property's text as a person wrote it: vCard escapes commas, semicolons and line ends. */
        private fun unescaped(value: String): String {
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
}
