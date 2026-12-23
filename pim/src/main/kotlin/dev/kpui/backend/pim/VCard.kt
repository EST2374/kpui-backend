package dev.kpui.backend.pim

/**
 * A vCard (version 3.0, RFC 2426) as far as the server has to understand one: its properties
 * with their parameters, for the checks on storing, for a client's filters, and to answer with
 * some of the properties only. The text itself is stored and given out as it came, so nothing
 * that the server does not know is ever lost.
 */
internal class VCard private constructor(
    val properties: List<ContentLine>,
) {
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
            if (!isXmlText(text)) return "has characters that are not allowed in text"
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
        fun parse(text: String): VCard? = ContentLine.parse(text)?.let(::VCard)
    }
}
