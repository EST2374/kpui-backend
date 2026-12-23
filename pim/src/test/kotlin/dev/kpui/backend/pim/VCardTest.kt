package dev.kpui.backend.pim

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VCardTest {
    private val anna = listOf(
        "BEGIN:VCARD", "VERSION:3.0", "UID:anna-1", "FN:Anna Müller", "N:Müller;Anna;;;",
        "item1.TEL;TYPE=CELL,VOICE:+49 151 2345678", "item1.X-ABLabel:Mobil", "NOTE;X-A=\"a:b;c,d\":Lange", "  Notiz", "END:VCARD", "",
    ).joinToString("\r\n")

    @Test
    fun readsPropertiesWithGroupsParametersAndFoldedLines() {
        val card = assertNotNull(VCard.parse(anna))
        val phone = card.properties.single { it.name == "TEL" }
        assertEquals("+49 151 2345678", phone.value)
        assertEquals(listOf("CELL", "VOICE"), phone.parameters.single { it.name == "TYPE" }.values)
        val note = card.properties.single { it.name == "NOTE" }
        assertEquals("Lange Notiz", note.value)
        assertEquals(listOf("a:b;c,d"), note.parameters.single().values)
        assertEquals(anna, card.properties.joinToString("") { it.lines }, "the text is kept as it came")
        assertNull(VCard.problemWith(anna))
    }

    @Test
    fun givesOnlyTheAskedProperties() {
        assertEquals("BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Anna Müller\r\nEND:VCARD\r\n", assertNotNull(VCard.parse(anna)).only(setOf("FN")))
    }

    @Test
    fun saysWhatIsWrong() {
        fun problem(vararg lines: String) = VCard.problemWith(lines.joinToString("\n")).orEmpty()
        assertEquals("", problem("BEGIN:VCARD", "VERSION:3.0", "UID:a", "END:VCARD"))
        assertEquals("", problem("begin:vcard", "version:3.0", "uid:a", "end:vcard"))
        assertTrue("version" in problem("BEGIN:VCARD", "VERSION:4.0", "UID:a", "END:VCARD"))
        assertTrue("UID" in problem("BEGIN:VCARD", "VERSION:3.0", "FN:a", "END:VCARD"))
        assertTrue("UID" in problem("BEGIN:VCARD", "VERSION:3.0", "UID:a", "UID:b", "END:VCARD"))
        assertTrue("UID" in problem("BEGIN:VCARD", "VERSION:3.0", "UID:" + "a".repeat(256), "END:VCARD"))
        assertTrue("single" in problem("BEGIN:VCARD", "VERSION:3.0", "UID:a", "END:VCARD", "BEGIN:VCARD", "VERSION:3.0", "UID:b", "END:VCARD"))
        assertTrue("characters" in problem("BEGIN:VCARD", "VERSION:3.0", "UID:a", "FN:\u0001", "END:VCARD"))
        assertTrue("characters" in problem("BEGIN:VCARD", "VERSION:3.0", "UID:a", "FN:\uD83D", "END:VCARD"))
        assertEquals("", problem("BEGIN:VCARD", "VERSION:3.0", "UID:a", "FN:\uD83D\uDE00", "END:VCARD"))
        assertTrue("END" in problem("BEGIN:VCARD", "VERSION:3.0", "UID:a"))
        assertTrue("not a vCard" in problem("hello"))
        assertTrue("not a vCard" in problem(""))
    }

    private fun matches(filter: String): Boolean =
        ContactFilter.of(parseXml("""<filter xmlns="$CARD" $filter</filter>""".toByteArray())).matches(VCard.parse(anna)!!)

    @Test
    fun filtersByText() {
        fun name(match: String) = matches("""><prop-filter name="FN">$match</prop-filter>""")
        assertTrue(matches(">"))
        assertTrue(name(""))
        assertTrue(name("<text-match>MÜLLER</text-match>"))
        assertTrue(name("""<text-match match-type="starts-with">anna</text-match>"""))
        assertEquals(false, name("""<text-match match-type="ends-with">anna</text-match>"""))
        assertEquals(false, name("""<text-match match-type="equals">anna</text-match>"""))
        assertEquals(false, name("""<text-match negate-condition="yes">anna</text-match>"""))
        // In ASCII only, the umlaut's case counts.
        assertEquals(false, name("""<text-match collation="i;ascii-casemap">MÜLLER</text-match>"""))
        assertTrue(name("""<text-match collation="i;ascii-casemap">ANNA</text-match>"""))
        assertTrue(runCatching { name("""<text-match collation="i;klingon">a</text-match>""") }.exceptionOrNull() is ContactFilter.UnknownCollation)
    }

    @Test
    fun combinesConditions() {
        val yes = """<prop-filter name="TEL"><param-filter name="TYPE"><text-match>cell</text-match></param-filter></prop-filter>"""
        val no = """<prop-filter name="EMAIL"/>"""
        assertTrue(matches(">$yes$no"))
        assertEquals(false, matches("""test="allof">$yes$no"""))
        assertTrue(matches("""test="allof">$yes<prop-filter name="EMAIL"><is-not-defined/></prop-filter>"""))
        assertEquals(false, matches("""><prop-filter name="TEL"><param-filter name="TYPE"><is-not-defined/></param-filter></prop-filter>"""))
    }

    @Test
    fun refusesDocumentTypes() {
        val bomb = """<?xml version="1.0"?><!DOCTYPE a [<!ENTITY b SYSTEM "file:///etc/passwd">]><a>&b;</a>"""
        assertTrue(runCatching { parseXml(bomb.toByteArray()) }.isFailure)
        assertNull(parseXml(ByteArray(0)))
    }
}
