package dev.kpui.backend.auth

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Bytes that are not the CBOR [CborReader] expects. */
internal class CborException(message: String) : Exception(message)

/**
 * A small CBOR decoder (RFC 8949) for what WebAuthn hands the server: the attestation object
 * and the COSE key inside authenticator data. Authenticators write CTAP2's canonical form, so
 * only definite lengths are accepted. Values come out as Long (integers), ByteArray, String,
 * List, Map (keys in order, no duplicates), Boolean, Double and null; tags are skipped. Every
 * length is checked against the bytes left before anything is allocated, and nesting is
 * limited, so hostile input fails fast instead of exhausting memory or the stack.
 */
internal class CborReader(private val bytes: ByteArray, start: Int = 0, private val end: Int = bytes.size) {
    /** Where the next value starts; after [read], where the one read ended. */
    var position: Int = start
        private set

    /** Reads one value. */
    fun read(): Any? = read(0)

    private fun read(depth: Int): Any? {
        if (depth > MAX_DEPTH) throw CborException("nested too deeply")
        val initial = byte()
        val major = initial ushr 5
        val info = initial and 0x1f
        return when (major) {
            0 -> argument(info)
            1 -> -1 - argument(info)
            2 -> take(length(info))
            3 -> utf8(take(length(info)))
            4 -> {
                val count = length(info)
                List(count) { read(depth + 1) }
            }
            5 -> {
                // Each entry takes two bytes at least, which [length] checks against what is left.
                val count = length(info)
                if (count > (end - position) / 2) throw CborException("map longer than the input")
                val map = LinkedHashMap<Any?, Any?>(count)
                repeat(count) {
                    val key = read(depth + 1)
                    if (key is ByteArray || key is List<*> || key is Map<*, *>) throw CborException("unsupported map key")
                    if (map.containsKey(key)) throw CborException("duplicate map key")
                    map[key] = read(depth + 1)
                }
                map
            }
            6 -> {
                argument(info)
                read(depth + 1)
            }
            else -> simple(info)
        }
    }

    private fun simple(info: Int): Any? = when (info) {
        20 -> false
        21 -> true
        22, 23 -> null
        24 -> {
            byte()
            null
        }
        25 -> java.lang.Float.float16ToFloat(((byte() shl 8) or byte()).toShort()).toDouble()
        26 -> Float.fromBits(ByteBuffer.wrap(take(4)).int).toDouble()
        27 -> Double.fromBits(ByteBuffer.wrap(take(8)).long)
        in 0..19 -> null
        else -> throw CborException("unsupported simple value $info")
    }

    /** The argument of a head: the value itself, or a length or count. */
    private fun argument(info: Int): Long = when {
        info < 24 -> info.toLong()
        info == 24 -> byte().toLong()
        info == 25 -> ((byte() shl 8) or byte()).toLong()
        info == 26 -> ByteBuffer.wrap(take(4)).int.toLong() and 0xffffffffL
        info == 27 -> ByteBuffer.wrap(take(8)).long.also { if (it < 0) throw CborException("integer too large") }
        info == 31 -> throw CborException("indefinite lengths are not canonical CTAP2")
        else -> throw CborException("reserved additional information $info")
    }

    /** A length or count, which cannot be more than the bytes left (every item takes one). */
    private fun length(info: Int): Int {
        val value = argument(info)
        if (value > end - position) throw CborException("length beyond the input")
        return value.toInt()
    }

    private fun byte(): Int {
        if (position >= end) throw CborException("unexpected end of input")
        return bytes[position++].toInt() and 0xff
    }

    private fun take(count: Int): ByteArray {
        if (count > end - position) throw CborException("unexpected end of input")
        return bytes.copyOfRange(position, position + count).also { position += count }
    }

    private fun utf8(raw: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(raw)).toString()
    } catch (_: CharacterCodingException) {
        throw CborException("text that is not UTF-8")
    }

    private companion object {
        /** Deeper than any COSE key or attestation statement nests. */
        const val MAX_DEPTH = 16
    }
}
