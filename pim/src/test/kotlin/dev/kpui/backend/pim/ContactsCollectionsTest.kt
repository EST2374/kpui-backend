package dev.kpui.backend.pim

import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.testing.Contract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Checks [json] with [collection] and with the contract's [schema], which both refuse it if [invalidField] is given (the schema only if [inSchema]). */
internal fun checkAgainstContract(collection: CollectionDefinition, schema: String, json: String, invalidField: String? = null, inSchema: Boolean = true) {
    val ours = collection.validate(Json.parseToJsonElement(json).jsonObject)
    val contract = Contract.problemsWithSchema(schema, json)
    if (invalidField == null) {
        assertEquals(emptyList(), ours.map { "${it.field}: ${it.message}" }, json)
        assertEquals(emptyList(), contract, "the contract disagrees about $json")
    } else {
        assertTrue(ours.any { it.field == invalidField }, "expected an error at $invalidField for $json, got $ours")
        assertEquals(inSchema, contract.isNotEmpty(), "the contract about $json: $contract")
    }
}

/** The Kotlin checks of `address_books` and `contacts` agree with the contract's schemas. */
class ContactsCollectionsTest {
    private val id = "0193f2c4-7a1b-7c3d-8e4f-0123456789ab"
    private val vcard = """BEGIN:VCARD\r\nVERSION:3.0\r\nUID:a\r\nFN:Anna\r\nEND:VCARD\r\n"""

    @Test
    fun addressBooks() {
        val books = ContactsCollections.addressBooks
        checkAgainstContract(books, "AddressBookPayload", """{"name":"Contacts"}""")
        checkAgainstContract(books, "AddressBookPayload", """{"name":"Verein","description":"Alle\nMitglieder","resource_name":"verein","field_clock":{"name":"1766102400000-0000-$id"},"future":1}""")
        checkAgainstContract(books, "AddressBookPayload", """{}""", "name")
        checkAgainstContract(books, "AddressBookPayload", """{"name":"${"n".repeat(201)}"}""", "name")
        checkAgainstContract(books, "AddressBookPayload", """{"name":"a\u0001"}""", "name")
        for (name in listOf("", ".", "..", "a/b", "a\\u0000", "a\\nb", "n".repeat(256))) {
            checkAgainstContract(books, "AddressBookPayload", """{"name":"x","resource_name":"$name"}""", "resource_name")
        }
    }

    @Test
    fun contacts() {
        val contacts = ContactsCollections.contacts
        checkAgainstContract(contacts, "ContactPayload", """{"address_book_id":"$id","vcard":"$vcard"}""")
        checkAgainstContract(contacts, "ContactPayload", """{"address_book_id":"$id","vcard":"$vcard","resource_name":"Anna Müller.vcf"}""")
        checkAgainstContract(contacts, "ContactPayload", """{"vcard":"$vcard"}""", "address_book_id")
        checkAgainstContract(contacts, "ContactPayload", """{"address_book_id":null,"vcard":"$vcard"}""", "address_book_id")
        checkAgainstContract(contacts, "ContactPayload", """{"address_book_id":"$id"}""", "vcard")
        checkAgainstContract(contacts, "ContactPayload", """{"address_book_id":"$id","vcard":"Anna"}""", "vcard")
        // What a schema cannot say is only the server's to check; the contract says it in words.
        checkAgainstContract(contacts, "ContactPayload", """{"address_book_id":"$id","vcard":"${vcard.replace("3.0", "4.0")}"}""", "vcard", inSchema = false)
        checkAgainstContract(contacts, "ContactPayload", """{"address_book_id":"$id","vcard":"$vcard$vcard"}""", "vcard", inSchema = false)
    }

    @Test
    fun theFirstAddressBookHasAKnownId() {
        // RFC 9562's example of a UUIDv5 (appendix A.4).
        assertEquals("2ed6657d-e927-568b-95e1-2665a8aea6a2", uuidV5(java.util.UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8"), "www.example.com"))
        assertEquals(ContactsCollections.defaultBookId(id), ContactsCollections.defaultBookId(id))
    }
}
