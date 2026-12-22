package dev.kpui.backend.pim

import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** The name of an XML element: WebDAV's own, CardDAV's or CalDAV's, or one a client made up. */
internal data class Name(val namespace: String, val local: String)

internal const val DAV = "DAV:"
internal const val CARD = "urn:ietf:params:xml:ns:carddav"
internal const val CAL = "urn:ietf:params:xml:ns:caldav"

/** Apple's extensions, of which every client reads `getctag`. */
internal const val CALENDAR_SERVER = "http://calendarserver.org/ns/"

/** Apple's for how a calendar looks, which DAVx⁵ and Thunderbird use as well. */
internal const val ICAL = "http://apple.com/ns/ical/"

/**
 * The root element of a request's XML [body], or null if there is none. A document type is
 * refused, and with it entities, which is how XML reads files or grows without end.
 */
internal fun parseXml(body: ByteArray): Element? {
    if (body.isEmpty()) return null
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    val builder = factory.newDocumentBuilder().apply { setErrorHandler(Throwing) }
    try {
        return builder.parse(ByteArrayInputStream(body)).documentElement
    } catch (_: SAXException) {
        throw malformed("The body is not well-formed XML, or has a document type.")
    }
}

/** A 400 problem for a request that WebDAV does not know. */
internal fun malformed(detail: String): ProblemException =
    ProblemException(Problem(title = "Invalid request", status = 400, code = ProblemCodes.REQUEST_INVALID, detail = detail))

/** Without a handler of its own the parser writes every error to standard error. */
private object Throwing : ErrorHandler {
    override fun warning(exception: SAXParseException) = Unit

    override fun error(exception: SAXParseException) = throw exception

    override fun fatalError(exception: SAXParseException) = throw exception
}

internal val Element.name: Name get() = Name(namespaceURI.orEmpty(), localName)

/** The element's children that are elements. */
internal val Element.elements: List<Element>
    get() = generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().toList()

/** The first child [local] of [namespace]. */
internal fun Element.child(namespace: String, local: String): Element? = elements.firstOrNull { it.name == Name(namespace, local) }

/** Writes XML with the namespaces that the server uses declared at the root. */
internal class XmlWriter(private val out: Appendable) {
    /** The document's root element [name] with what [content] writes. */
    fun root(name: Name, content: XmlWriter.() -> Unit) {
        begin(name)
        content()
        end(name)
    }

    /** The start of a root element, for a document that is written while it is read from the database. */
    fun begin(name: Name) {
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<").append(tag(name))
        for ((namespace, prefix) in PREFIXES) out.append(" xmlns:").append(prefix).append("=\"").append(namespace).append('"')
        out.append('>')
    }

    /** The end of the element [name]. */
    fun end(name: Name) {
        out.append("</").append(tag(name)).append('>')
    }

    /** The element [name] with [attributes] and what [content] writes. */
    fun element(name: Name, vararg attributes: Pair<String, String>, content: (XmlWriter.() -> Unit)? = null) {
        out.append('<').append(tag(name))
        if (name.namespace !in PREFIXES && name.namespace.isNotEmpty()) attribute("xmlns:x", name.namespace)
        for ((attribute, value) in attributes) attribute(attribute, value)
        if (content == null) {
            out.append("/>")
        } else {
            out.append('>')
            content()
            end(name)
        }
    }

    /** The element [name] of DAV: with [text] in it. */
    fun dav(name: String, text: String): Unit = element(Name(DAV, name)) { text(text) }

    /**
     * [text] as character data. A carriage return is written as a reference, since a parser
     * turns a bare one into a line feed and the text would not be the one that was stored.
     */
    fun text(text: String) {
        for (c in text) {
            when (c) {
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '&' -> out.append("&amp;")
                '\r' -> out.append("&#13;")
                else -> out.append(c)
            }
        }
    }

    private fun attribute(name: String, value: String) {
        out.append(' ').append(name).append("=\"").append(value.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")).append('"')
    }

    private fun tag(name: Name): String = when (val prefix = PREFIXES[name.namespace]) {
        null -> if (name.namespace.isEmpty()) name.local else "x:${name.local}"
        else -> "$prefix:${name.local}"
    }

    private companion object {
        val PREFIXES = mapOf(DAV to "D", CARD to "C", CAL to "CAL", CALENDAR_SERVER to "CS", ICAL to "I")
    }
}
