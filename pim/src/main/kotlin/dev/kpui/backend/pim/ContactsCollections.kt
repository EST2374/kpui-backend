package dev.kpui.backend.pim

import dev.kpui.backend.core.FieldError
import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.checkPayload
import java.util.UUID

/**
 * The collections of contacts (roadmap B13): `address_books` and `contacts`, with the payload
 * schemas of the contract (`AddressBookPayload`, `ContactPayload`) and their size limits.
 *
 * kpui's apps use them through the sync engine like everything else, offline included; every
 * other app reads and writes the same entities over CardDAV ([AddressBooks]). A contact is its
 * vCard as text, so what one app writes and another does not know survives both ways.
 */
public object ContactsCollections {
    /** The largest contact: its vCard with the picture in it, as UTF-8 JSON. */
    public const val MAX_CONTACT_BYTES: Int = 2 * 1024 * 1024

    /** The largest vCard over CardDAV; the rest of [MAX_CONTACT_BYTES] is for writing it as JSON. */
    public const val MAX_VCARD_BYTES: Int = 1_900_000

    /** The largest address book payload: a name, a description and a few fields. */
    public const val MAX_BOOK_BYTES: Int = 16 * 1024

    internal const val BOOKS = "address_books"
    internal const val CONTACTS = "contacts"

    /** `address_books`: `AddressBookPayload`. */
    public val addressBooks: CollectionDefinition = CollectionDefinition(
        BOOKS, MAX_BOOK_BYTES,
        index = DavResources.index { id, payload -> DavResources.Place(BOOKS, payload.text("resource_name") ?: id, null) },
    ) { payload ->
        checkPayload(payload) {
            string("name", required = true, maxLength = 200, pattern = XML_TEXT)
            string("description", maxLength = 1000, pattern = XML_TEXT)
            resourceName()
            fieldClock()
        }
    }

    /** `contacts`: `ContactPayload`. */
    public val contacts: CollectionDefinition = CollectionDefinition(
        CONTACTS, MAX_CONTACT_BYTES,
        index = DavResources.index { id, payload ->
            DavResources.Place(payload.text("address_book_id")!!.lowercase(), payload.text("resource_name") ?: "$id.vcf", VCard.parse(payload.text("vcard")!!)?.first("UID"))
        },
    ) { payload ->
        val errors = checkPayload(payload) {
            id("address_book_id", required = true)
            string("vcard", required = true, maxLength = 2_000_000)
            resourceName()
            fieldClock()
        }
        // What a schema cannot say: that the text is one vCard that every client can read.
        val problem = payload.text("vcard")?.takeIf { errors.none { it.field == "vcard" } }?.let(VCard::problemWith)
        if (problem == null) errors else errors + FieldError("vcard", problem)
    }

    /** Both, for the server to register. */
    public val all: List<CollectionDefinition> = listOf(addressBooks, contacts)

    /**
     * The id of the address book every account starts with, in its personal space [spaceId]: the
     * UUIDv5 (RFC 9562) of `address_books` in the space's namespace. An app that makes the book
     * offline and the server that makes it for a CardDAV client so make the same one.
     */
    public fun defaultBookId(spaceId: String): String = uuidV5(UUID.fromString(spaceId), BOOKS)
}
