package dev.kpui.backend.sync

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import java.util.BitSet

/**
 * One mutation of a push on its way into the engine: everything but its payload, and the payload
 * as something to read when its turn comes. [mutation] has no payload.
 */
internal class IncomingMutation(val mutation: Mutation, val payload: IncomingPayload?) {
    companion object {
        /** A mutation that is an object already, as the server's own are. */
        fun of(mutation: Mutation): IncomingMutation =
            IncomingMutation(mutation.copy(payload = null), mutation.payload?.takeUnless { it is JsonNull }?.let { IncomingPayload(it.toString()) { it } })
    }
}

/** A payload whose [size] is known before it is made. */
internal class IncomingPayload(
    /** The bytes it takes as compact JSON text in UTF-8, which is how it is stored. */
    val size: Int,
    private val make: () -> JsonElement,
) {
    constructor(text: String, make: () -> JsonElement) : this(text.toByteArray(Charsets.UTF_8).size, make)

    /** The payload as a tree, which takes many times the memory of its text. */
    fun read(): JsonElement = make()
}

/**
 * The body of `POST /api/v1/sync/push`, a `PushRequest`, taken apart without making a tree of it:
 * a payload of small values takes forty times the memory of its text, so a body of the size the
 * contract allows would take hundreds of megabytes. Instead the text is checked and measured in
 * place, and each payload is read from it when the engine comes to it.
 *
 * Everything else about the body is as if it were decoded in one go: a body that is not JSON, or
 * a mutation without a field it needs, is a [SerializationException] here, before any mutation is
 * applied. Of what cannot be right, only as much is kept as it takes to say so.
 */
internal class PushBody(
    /** The mutations in their order, at most [SyncEngine.MAX_MUTATIONS] of them. */
    val mutations: List<IncomingMutation>,
    /** How many there are in the body. */
    val count: Int,
) {
    companion object {
        /** Takes [text] apart, or throws a [SerializationException] if it is no `PushRequest`. */
        fun of(text: String): PushBody = Reader(text).read()

        /** The mutations of a push that does not come as text. */
        fun of(mutations: List<Mutation>): PushBody =
            PushBody(mutations.take(SyncEngine.MAX_MUTATIONS).map(IncomingMutation::of), mutations.size)
    }

    private class Reader(private val text: String) {
        private val scanner = JsonScanner(text)

        fun read(): PushBody {
            var body: PushBody? = null
            scanner.members { name -> if (name == "mutations") body = mutations() else scanner.value() }
            scanner.end()
            return body ?: throw SerializationException("no mutations")
        }

        private fun mutations(): PushBody {
            val kept = ArrayList<IncomingMutation>()
            var count = 0
            scanner.items {
                val mutation = mutation()
                if (count++ < SyncEngine.MAX_MUTATIONS) kept += mutation
            }
            return PushBody(kept, count)
        }

        /** The mutation at the scanner: its payload stays where it is, the rest is decoded as ever. */
        private fun mutation(): IncomingMutation {
            var payload: IncomingPayload? = null
            val rest = StringBuilder("{")
            scanner.members { name ->
                if (name == "payload") {
                    payload = payload()
                    return@members
                }
                if (rest.length > 1) rest.append(',')
                rest.append(Json.encodeToString(name)).append(':')
                when (name) {
                    "blob_refs" -> blobRefs(rest)
                    "base_rev" -> baseRev(rest)
                    else -> copy(rest)
                }
            }
            return IncomingMutation(SyncEngine.storage.decodeFromString(Mutation.serializer(), rest.append('}').toString()), payload)
        }

        private fun payload(): IncomingPayload? {
            val start = scanner.start()
            val size = scanner.value()
            val end = scanner.at
            if (text.startsWith("null", start) && end - start == 4) return null
            return IncomingPayload(size) { Json.parseToJsonElement(text.substring(start, end)) }
        }

        private fun copy(to: StringBuilder) {
            val start = scanner.start()
            scanner.value()
            to.append(text, start, scanner.at)
        }

        /** A list or an object is no revision, whatever is in it: an empty one says as much. */
        private fun baseRev(to: StringBuilder) {
            when (text[scanner.start()]) {
                '[', '{' -> {
                    scanner.value()
                    to.append("[]")
                }
                else -> copy(to)
            }
        }

        /** One blob more than an entity may have is enough to say that there are too many. */
        private fun blobRefs(to: StringBuilder) {
            if (text[scanner.start()] != '[') return copy(to)
            to.append('[')
            var count = 0
            scanner.items {
                if (count <= SyncEngine.MAX_BLOB_REFS) {
                    if (count > 0) to.append(',')
                    copy(to)
                } else {
                    if (text[scanner.start()] != '"') scanner.fail("a string expected")
                    scanner.value()
                }
                count++
            }
            to.append(']')
        }
    }
}

/**
 * Walks through JSON [text] without keeping any of it. It takes what `Json.parseToJsonElement`
 * takes and refuses what that refuses (`PushBodyTest` compares the two), and says how long the
 * text of a value is that `JsonElement.toString` would write.
 */
internal class JsonScanner(private val text: String) {
    /** Where the scanner stands. */
    var at: Int = 0
        private set

    fun fail(why: String): Nothing = throw SerializationException("$why at $at")

    /** Goes to the beginning of the next value and returns where that is. */
    fun start(): Int {
        skipSpace()
        if (at == text.length) fail("the end of the text")
        return at
    }

    /** Nothing but space may follow. */
    fun end() {
        skipSpace()
        if (at != text.length) fail("more text")
    }

    /** Goes through the object at the scanner; [member] goes past the value of each name. */
    fun members(member: (name: String) -> Unit) {
        open('{')
        if (!enter('}')) return
        do {
            val from = start()
            if (text[from] != '"') fail("a name expected")
            string()
            val name = text.substring(from, at)
            open(':')
            member(if ('\\' in name) Json.decodeFromString<String>(name) else name.substring(1, name.length - 1))
        } while (continues('}'))
        depth--
    }

    /** Goes through the list at the scanner; [item] goes past each value. */
    fun items(item: () -> Unit) {
        open('[')
        if (!enter(']')) return
        do item() while (continues(']'))
        depth--
    }

    /** Goes past the next value and returns its size as compact JSON text in UTF-8. */
    fun value(): Int {
        var size = 0
        val outside = depth
        while (true) {
            when (text[start()]) {
                '{' -> {
                    at++
                    size += 2
                    if (enter('}')) {
                        size += name()
                        continue
                    }
                }
                '[' -> {
                    at++
                    size += 2
                    if (enter(']')) continue
                }
                '"' -> size += string()
                else -> size += literal()
            }
            // The value is over, and with it perhaps what it is in.
            while (true) {
                if (depth == outside) return size
                val inObject = objects[depth - 1]
                if (continues(if (inObject) '}' else ']')) {
                    size += 1
                    if (inObject) size += name()
                    break
                }
                depth--
            }
        }
    }

    // What the scanner is in, from the outside: true for an object, false for a list.
    private val objects = BitSet()
    private var depth = 0

    /** After an opening bracket: whether there is anything before [close], and the scanner is in it now. */
    private fun enter(close: Char): Boolean {
        if (depth == MAX_DEPTH) fail("nested too deeply")
        if (closes(close)) return false
        objects[depth++] = close == '}'
        return true
    }

    /** Goes past a name and its colon. */
    private fun name(): Int {
        if (text[start()] != '"') fail("a name expected")
        val size = string()
        open(':')
        return size + 1
    }

    private fun skipSpace() {
        while (at < text.length) {
            when (text[at]) {
                ' ', '\n', '\r', '\t' -> at++
                else -> return
            }
        }
    }

    private fun open(char: Char) {
        if (text[start()] != char) fail("$char expected")
        at++
    }

    private fun closes(char: Char): Boolean = (text[start()] == char).also { if (it) at++ }

    /** After a value: whether another one follows, or else [close]. */
    private fun continues(close: Char): Boolean {
        if (closes(close)) return false
        open(',')
        return true
    }

    /** Goes past the string at the scanner, and returns the size of what would be written for it. */
    private fun string(): Int {
        at++
        high = false
        var size = 2
        while (true) {
            if (at == text.length) fail("a string without an end")
            val char = text[at++]
            if (char == '"') return size
            size += if (char == '\\') sizeOf(escaped()) else sizeOf(char)
        }
    }

    /** The character after a backslash. */
    private fun escaped(): Char {
        if (at == text.length) fail("a string without an end")
        return when (val char = text[at++]) {
            '"', '\\', '/' -> char
            'b' -> '\b'
            'f' -> '\u000c'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                if (at + 4 > text.length) fail("a string without an end")
                var code = 0
                repeat(4) {
                    val digit = Character.digit(text[at], 16)
                    if (digit < 0 || text[at] > 'f') fail("no hexadecimal digit")
                    code = code * 16 + digit
                    at++
                }
                code.toChar()
            }
            else -> fail("no such escape")
        }
    }

    private var high = false

    /** The bytes of [char] in a string; the second half of a pair completes the four of both. */
    private fun sizeOf(char: Char): Int {
        val pair = high && char.isLowSurrogate()
        high = char.isHighSurrogate()
        return when {
            pair -> 3 // with the one byte counted for its first half
            char.isSurrogate() -> 1 // half a character is written as a question mark
            char == '"' || char == '\\' -> 2
            char == '\b' || char == '\u000c' || char == '\n' || char == '\r' || char == '\t' -> 2
            char < ' ' -> 6
            char < '\u0080' -> 1
            char < '\u0800' -> 2
            else -> 3
        }
    }

    /** Goes past a number, `true`, `false` or `null`; like the parser it leaves open what else is one. */
    private fun literal(): Int {
        high = false
        var size = 0
        while (at < text.length && isLiteral(text[at])) {
            size += sizeOf(text[at])
            at++
        }
        if (size == 0) fail("a value expected")
        return size
    }

    private fun isLiteral(char: Char) = char > ' ' && char !in ",:{}[]\"\\"

    private companion object {
        /** How deep the parser goes, counted from the beginning of the text. */
        const val MAX_DEPTH = 400
    }
}
