package dev.kpui.backend.sync

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The body of a push is taken apart in place, with the outcome of decoding it in one go. */
class PushBodyTest {
    /** What the scanner says of [text] as one value: its size, or null if it is none. */
    private fun scan(text: String): Int? = try {
        JsonScanner(text).run { value().also { end() } }
    } catch (_: SerializationException) {
        null
    }

    private fun parse(text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (_: SerializationException) {
        null
    }

    /** JSON at random, spread out and escaped as nobody writes it, with names that do not repeat. */
    private class Texts(private val random: Random) {
        private val characters = listOf(
            "a", "Z", "7", " ", "/", "ä", "€", "𝄞", "\u007f", "\u0001", "\uD834", "\uDD1E", "\\\"", "\\\\", "\\/", "\\b", "\\f", "\\n", "\\r", "\\t",
            "\\u0000", "\\u001f", "\\u00e4", "\\u20AC", "\\ud834\\udd1e", "\\ud834", "\\udd1e", "{", "}", "[", "]", ",", ":", "\n",
        )
        private var names = 0

        private fun space() = if (random.nextInt(4) == 0) listOf(" ", "\n", "\t", "\r", "  ").random(random) else ""

        fun string(before: String = "") = "\"" + before + List(random.nextInt(6)) { characters.random(random) }.joinToString("") + "\""

        fun value(depth: Int = 0): String {
            val text = when (random.nextInt(if (depth > 4) 4 else 7)) {
                0 -> listOf("0", "-1", "12.5e-3", "9007199254740993", "true", "false", "null").random(random)
                1 -> listOf("1.", "nul", "TRUE", "'x'", "a\\b", "ä", "+1").random(random)
                2, 3 -> string()
                4 -> List(random.nextInt(4)) { value(depth + 1) }.joinToString(",", "[" + space(), "]")
                else -> List(random.nextInt(4)) { string("${names++}") + space() + ":" + value(depth + 1) }.joinToString("," + space(), "{" + space(), "}")
            }
            return space() + text + space()
        }

        /** [text] with something missing, twice there or in the wrong place. */
        fun broken(text: String): String {
            if (text.isEmpty()) return text
            val at = random.nextInt(text.length)
            return when (random.nextInt(4)) {
                0 -> text.removeRange(at, at + 1)
                1 -> text.substring(0, at)
                2 -> text.substring(0, at) + listOf(",", ":", "\"", "[", "]", "{", "}", "\\", "\\u12", "x", "\u0001", "\u000b").random(random) + text.substring(at)
                else -> text.substring(0, at) + text[random.nextInt(text.length)] + text.substring(at + 1)
            }
        }
    }

    @Test
    fun theScannerTakesWhatTheParserTakesAndKnowsItsSize() {
        val texts = Texts(Random(1))
        var taken = 0
        repeat(60_000) { round ->
            val text = texts.value().let { if (round % 2 == 0) it else texts.broken(it) }
            val parsed = parse(text)
            val size = scan(text)
            assertEquals(parsed != null, size != null, text)
            if (parsed != null) {
                taken++
                val written = parsed.toString().toByteArray().size
                // A name that is there twice is written once, but was sent, and counted, twice.
                if (round % 2 == 0) assertEquals(written, size, text) else assertTrue(size!! >= written, text)
            }
        }
        assertTrue(taken in 30_000..59_000, "$taken")
    }

    @Test
    fun deeplyNestedValuesAreTakenLikeByTheParser() {
        for (depth in listOf(1, 100, 399, 400, 401, 5000)) {
            for ((open, close) in listOf("[" to "]", "{\"a\":" to "}")) {
                val text = open.repeat(depth) + "0" + close.repeat(depth)
                assertEquals(parse(text) != null, scan(text) != null, "$depth times $open")
            }
        }
        for (depth in listOf(396, 397, 398)) {
            val text = """{"mutations":[{"mutation_id":"m","space_id":"s","collection":"notes","id":"i","op":"put","payload":${"[".repeat(depth) + "]".repeat(depth)}}]}"""
            val decoded = runCatching { SyncEngine.storage.decodeFromString(PushRequest.serializer(), text) }.getOrNull()
            assertEquals(decoded?.mutations?.single()?.payload, runCatching { PushBody.of(text) }.getOrNull()?.mutations?.single()?.payload?.read(), "$depth deep")
        }
    }

    @Test
    fun aPushIsWhatDecodingItInOneGoGives() {
        val random = Random(2)
        val texts = Texts(random)
        fun field(name: String, vararg values: String) = if (random.nextInt(12) == 0) null else "\"$name\":" + values.random(random)
        fun mutation() = listOfNotNull(
            field("mutation_id", "\"m\"", texts.string()), field("space_id", "\"s\""), field("collection", "\"notes\"", texts.string()), field("id", "\"i\""),
            field("op", "\"put\"", "\"delete\""), field("base_rev", "null", "3", "\"*\"", "true"), field("payload_format", "\"json\"", "null"),
            field("key_id", "\"k\"", "null"), field("payload", texts.value(), "null", texts.value()), field("blob_refs", "[]", "null", "[\"a\",\"b\"]", "[1]"),
            field("pay\\u006coad", texts.value()), field("later", texts.value()),
        ).shuffled(random).joinToString(",", "{", "}")
        var taken = 0
        repeat(20_000) { round ->
            val whole = "{\"mutations\":[" + List(random.nextInt(3)) { mutation() }.joinToString(" , ") + "],\"later\":" + texts.value() + "}"
            val text = if (round % 3 == 0) texts.broken(whole) else whole
            val decoded = runCatching { SyncEngine.storage.decodeFromString(PushRequest.serializer(), text) }.getOrNull()
            val read = try { PushBody.of(text) } catch (_: SerializationException) { null }
            // What nobody reads the decoder skips without looking closely; here it has to be JSON too.
            if (read == null && decoded != null) return@repeat assertEquals(null, parse(text), text)
            assertEquals(decoded?.mutations, read?.mutations?.map { it.mutation.copy(payload = it.payload?.read()) }, text)
            if (read != null) taken++
        }
        assertTrue(taken > 5_000, "$taken")
    }

    @Test
    fun aLargeBodyIsTakenApartWithoutBuildingWhatIsInIt() {
        val ids = """"mutation_id":"m","space_id":"s","collection":"notes","id":"i","op":"put""""
        val many = PUSH_BODY_LIMIT.toInt() - 1000
        val bodies = mapOf(
            "payload" to """{"mutations":[{$ids,"payload":{"title":"x","x":[${"0,".repeat(many / 2)}0]}}]}""",
            "base_rev" to """{"mutations":[{$ids,"payload":{},"base_rev":[${"0,".repeat(many / 2)}0]}]}""",
            "blob_refs" to """{"mutations":[{$ids,"payload":{},"blob_refs":[${"\"\",".repeat(many / 3)}""]}]}""",
            "mutations" to """{"mutations":[${"{$ids},".repeat(many / (ids.length + 3))}{$ids}]}""",
        )
        val thread = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        PushBody.of("""{"mutations":[{$ids,"payload":{}}]}""") // so that loading classes is not counted
        for ((what, text) in bodies) {
            val before = thread.currentThreadAllocatedBytes
            val body = PushBody.of(text)
            val allocated = thread.currentThreadAllocatedBytes - before
            assertTrue(body.count >= 1)
            // Many mutations are decoded one after the other, so that they are garbage at once.
            if (what != "mutations") assertTrue(allocated < 4L * 1024 * 1024, "$what: $allocated bytes")
            assertTrue(body.mutations.size <= SyncEngine.MAX_MUTATIONS)
            assertTrue(body.mutations.sumOf { it.mutation.blobRefs.orEmpty().size } <= SyncEngine.MAX_BLOB_REFS + 1)
        }
    }

    @Test
    fun aPayloadOverTheLimitOfItsCollectionIsRefusedWithoutReadingIt() = SyncFixture.run {
        val device = device()
        fun json(id: String, payload: String, collection: String = "test_items", op: String = "put") =
            """{"mutation_id":"${newId()}","space_id":"${device.space}","collection":"$collection","id":"$id","op":"$op","base_rev":null,"payload":$payload}"""
        val zeros = """{ "text" : "x", "x" : [${"0, ".repeat(500)}0] }"""
        val exact = JsonObject(mapOf("text" to JsonPrimitive("ä".repeat(93) + "\na")))
        val body = PushBody.of(
            "{\"mutations\":[" + listOf(
                json(newId(), text("first").toString()), json(newId(), zeros), json(newId(), zeros, collection = "unknown"), json(newId(), zeros, op = "delete"),
                json(newId(), exact.toString().replace(":", " :\n ")), json(newId(), text("last").toString()),
            ).joinToString(",") + "]}",
        )
        val read = ArrayList<Int>()
        val counted = body.mutations.mapIndexed { index, it -> IncomingMutation(it.mutation, it.payload?.let { payload -> IncomingPayload(payload.size) { read += index; payload.read() } }) }
        val results = engine.push(device.principal, PushBody(counted, counted.size)).results

        assertEquals(listOf(0, 4, 5), read, "only what fits is read")
        assertEquals(listOf("applied", "rejected", "rejected", "applied", "applied", "applied"), results.map { it.status })
        val tooLarge = assertNotNull(results[1].problem)
        assertEquals(SyncCodes.PAYLOAD_TOO_LARGE, tooLarge.code)
        assertEquals("The payload has ${parse(zeros).toString().length} bytes; test_items takes at most 200.", tooLarge.detail)
        assertEquals(SyncCodes.UNKNOWN_COLLECTION, results[2].problem?.code)
        assertEquals(200, body.mutations[4].payload?.size, "as large as it may be")
    }

    @Test
    fun aLongListOfWrongValuesIsAnsweredWithTheFirstOfThem() {
        val payload = buildJsonObject { put("list", JsonArray(List(5000) { JsonNull })) }
        val errors = checkPayload(payload) { stringArray("list", maxItems = 10, maxLength = 5) }
        assertEquals(100, errors.size)
        assertEquals(listOf("list", "list[0]"), errors.take(2).map { it.field })
    }

    @Test
    fun aBodyThatIsNoPushIsRefused() {
        for (text in listOf("", " ", "null", "[]", "{}", "{\"mutations\":null}", "{\"mutations\":[]", "{\"mutations\":[]}x", "{\"mutations\":[null]}")) {
            assertFailsWith<SerializationException>(text) { PushBody.of(text) }
        }
        assertEquals(0, PushBody.of("{\"mutations\":[]}").count)
    }
}
