package dev.kpui.backend.pim

import dev.kpui.backend.auth.Scopes
import io.ktor.http.ContentType

/**
 * The two things served over DAV, which differ in little but their names: address books with
 * vCards, and calendars with iCalendar objects.
 */
internal enum class DavKind(
    /** The part of the address after [DAV_PATH] below which they are. */
    val area: String,
    /** The collection of the address books or calendars, the containers. */
    val containers: String,
    /** The collection of what is in them. */
    val items: String,
    /** The field of an item that names its container. */
    val parent: String,
    /** The field of an item with its text. */
    val text: String,
    /** The largest text over DAV. */
    val maxBytes: Int,
    /** The name of the container that every account starts with. */
    val first: String,
    val read: String,
    val write: String,
    /** The namespace of the protocol. */
    val namespace: String,
    /** The resource type of a container, which the names of the protocol are made of. */
    val type: String,
    /** The property with the text of an item. */
    val data: String,
    /** The media types of the text, the current one first. */
    val mediaTypes: List<ContentType>,
) {
    CONTACTS(
        "addressbooks", ContactsCollections.BOOKS, ContactsCollections.CONTACTS, "address_book_id", "vcard", ContactsCollections.MAX_VCARD_BYTES, "Contacts", Scopes.CONTACTS_READ, Scopes.CONTACTS_WRITE,
        // `text/vcard` and what it was called before RFC 6350.
        CARD, "addressbook", "address-data", listOf(ContentType("text", "vcard"), ContentType("text", "x-vcard"), ContentType("text", "directory")),
    ) {
        override fun uid(text: String): String? = VCard.parse(text)?.first("UID")

        override fun refusal(container: Container, text: String): Refusal? {
            // The one common mistake with an error of its own: a vCard of another version is valid, but not here.
            if (VCard.parse(text)?.first("VERSION")?.let { it != VCard.VERSION } == true) return Refusal(Name(CARD, "supported-address-data"), "must be a vCard of version ${VCard.VERSION}")
            return VCard.problemWith(text)?.let { Refusal(invalid, it) }
        }

        override val invalid = Name(CARD, "valid-address-data")
    },
    CALENDARS(
        "calendars", CalendarsCollections.CALENDARS, CalendarsCollections.ITEMS, "calendar_id", "icalendar", CalendarsCollections.MAX_ICALENDAR_BYTES, "Calendar", Scopes.CALENDAR_READ, Scopes.CALENDAR_WRITE,
        CAL, "calendar", "calendar-data", listOf(ContentType("text", "calendar")),
    ) {
        override fun uid(text: String): String? = ICalendar.parse(text)?.uid

        override fun refusal(container: Container, text: String): Refusal? = ICalendar.problemWith(text)
            ?: Refusal(Name(CAL, "supported-calendar-component"), "is of a kind that this calendar does not take").takeIf { ICalendar.parse(text)?.kind !in CalendarsCollections.components(container.payload) }

        override val invalid = Name(CAL, "valid-calendar-data")
    },
    ;

    /** The name [local] in the namespace of the protocol. */
    fun name(local: String): Name = Name(namespace, local)

    /** The `UID` in [text], or null if there is none or the text is something else. */
    abstract fun uid(text: String): String?

    /** Why [container] does not take [text], or null if it does. */
    abstract fun refusal(container: Container, text: String): Refusal?

    /** The protocol's condition for a text that cannot be stored. */
    abstract val invalid: Name
}
