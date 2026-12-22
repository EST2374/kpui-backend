package dev.kpui.backend.pim

import org.w3c.dom.Element

/** The filter of an `addressbook-query` (RFC 6352, 10.5): which contacts a client is looking for. */
internal class ContactFilter private constructor(private val matches: (VCard) -> Boolean) {
    /** Whether [card] is one of them. */
    fun matches(card: VCard): Boolean = matches.invoke(card)

    companion object {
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
                    Name(CARD, "text-match") -> TextMatch.of(child, UNICODE).let { match -> { property: ContentLine -> match(TextMatch.unescaped(property.value)) } }
                    Name(CARD, "param-filter") -> parameter(child)
                    else -> null
                }
            }
            val holds = if (conditions.isEmpty()) { _: ContentLine -> true } else combined(element, conditions)
            return { card -> card.properties.any { it.name == name && holds(it) } }
        }

        private fun parameter(element: Element): (ContentLine) -> Boolean {
            val name = element.getAttribute("name").uppercase()
            if (element.child(CARD, "is-not-defined") != null) return { property -> property.parameters.none { it.name == name } }
            val match = element.child(CARD, "text-match")?.let { TextMatch.of(it, UNICODE) } ?: { true }
            return { property -> property.parameters.any { it.name == name && it.values.any(match) } }
        }

        private const val UNICODE = "i;unicode-casemap"
    }
}
