package dev.kpui.backend.sync

import dev.kpui.backend.core.FieldError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Checks a payload against its schema in the contract, written as Kotlin so that the server
 * needs no JSON Schema library at run time; each module's tests compare its checks with the
 * contract's schema on samples. Fields the schema does not name are allowed, as in the contract
 * (clients may add fields a newer contract describes).
 *
 * ```
 * checkPayload(payload) {
 *     string("title", required = true, maxLength = 1000)
 *     boolean("pinned")
 * }
 * ```
 */
public fun checkPayload(payload: JsonObject, block: PayloadChecks.() -> Unit): List<FieldError> =
    PayloadChecks(payload, "", mutableListOf()).apply(block).errors

/** The checks of one JSON object at [path]; see [checkPayload]. Lengths count code points, as JSON Schema does. */
public class PayloadChecks internal constructor(
    private val obj: JsonObject,
    private val path: String,
    internal val errors: MutableList<FieldError>,
) {
    private fun at(name: String) = if (path.isEmpty()) name else "$path.$name"

    /** The first [MAX_ERRORS] are told; a long list of wrong values would otherwise be answered with a longer one. */
    private fun error(field: String, message: String) {
        if (errors.size < MAX_ERRORS) errors += FieldError(field, message)
    }

    /** The value of [name], or null after recording an error if [required] and absent. */
    private fun value(name: String, required: Boolean): JsonElement? {
        val value = obj[name]
        if (value == null && required) error(at(name), "is required")
        return value
    }

    /** A string of at most [maxLength] code points, matching [pattern] if given. */
    public fun string(name: String, required: Boolean = false, maxLength: Int, pattern: Regex? = null, nullable: Boolean = false) {
        val value = value(name, required) ?: return
        if (nullable && value is JsonNull) return
        checkString(at(name), value, maxLength, pattern)
    }

    /** A boolean. */
    public fun boolean(name: String, required: Boolean = false) {
        val value = value(name, required) ?: return
        if (value !is JsonPrimitive || value.isString || value.booleanOrNull == null) error(at(name), "must be true or false")
    }

    /** A whole number from [min] to [max]. */
    public fun integer(name: String, required: Boolean = false, min: Long = Long.MIN_VALUE, max: Long = Long.MAX_VALUE) {
        val value = value(name, required) ?: return
        val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
        if (number == null) return error(at(name), "must be a whole number")
        if (number < min || number > max) error(at(name), "must be from $min to $max")
    }

    /** A number (whole or not) from [min] to [max]. */
    public fun number(name: String, required: Boolean = false, min: Double, max: Double) {
        val value = value(name, required) ?: return
        val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toDoubleOrNull()?.takeIf { it.isFinite() }
        if (number == null) return error(at(name), "must be a number")
        if (number < min || number > max) error(at(name), "must be from $min to $max")
    }

    /** A UUID, or null if [nullable]. */
    public fun id(name: String, required: Boolean = false, nullable: Boolean = false) {
        val value = value(name, required) ?: return
        if (nullable && value is JsonNull) return
        if (!isString(value) || !UUID.matches((value as JsonPrimitive).content)) error(at(name), if (nullable) "must be a UUID or null" else "must be a UUID")
    }

    /** An RFC 3339 date and time, or null if [nullable]. */
    public fun timestamp(name: String, required: Boolean = false, nullable: Boolean = false) {
        val value = value(name, required) ?: return
        if (nullable && value is JsonNull) return
        checkTimestamp(at(name), value)
    }

    /** A date (`YYYY-MM-DD`). */
    public fun date(name: String, required: Boolean = false) {
        val value = value(name, required) ?: return
        val ok = isString(value) && try {
            LocalDate.parse((value as JsonPrimitive).content)
            true
        } catch (_: DateTimeParseException) {
            false
        }
        if (!ok) error(at(name), "must be a date (YYYY-MM-DD)")
    }

    /** An array of at most [maxItems] strings of at most [maxLength] code points each. */
    public fun stringArray(name: String, maxItems: Int, maxLength: Int) {
        val items = array(name, maxItems) ?: return
        items.forEachIndexed { index, item -> checkString("${at(name)}[$index]", item, maxLength, null) }
    }

    /** An array of at most [maxItems] timestamps. */
    public fun timestampArray(name: String, maxItems: Int) {
        val items = array(name, maxItems) ?: return
        items.forEachIndexed { index, item -> checkTimestamp("${at(name)}[$index]", item) }
    }

    /** An array of at most [maxItems] objects, each checked by [block]. */
    public fun objectArray(name: String, maxItems: Int, block: PayloadChecks.() -> Unit) {
        val items = array(name, maxItems) ?: return
        items.forEachIndexed { index, item ->
            val field = "${at(name)}[$index]"
            if (item is JsonObject) PayloadChecks(item, field, errors).block() else error(field, "must be an object")
        }
    }

    /** An object checked by [block], or null if [nullable]. */
    public fun obj(name: String, required: Boolean = false, nullable: Boolean = false, block: PayloadChecks.() -> Unit) {
        val value = value(name, required) ?: return
        if (nullable && value is JsonNull) return
        if (value is JsonObject) PayloadChecks(value, at(name), errors).block() else error(at(name), "must be an object")
    }

    /** The contract's `FieldClock`: an object of strings of at most 64 characters. */
    public fun fieldClock(name: String = "field_clock") {
        val value = value(name, required = false) ?: return
        if (value !is JsonObject) return error(at(name), "must be an object")
        value.forEach { (field, clock) -> checkString("${at(name)}.$field", clock, 64, null) }
    }

    private fun array(name: String, maxItems: Int): JsonArray? {
        val value = value(name, required = false) ?: return null
        if (value !is JsonArray) {
            error(at(name), "must be an array")
            return null
        }
        if (value.size > maxItems) error(at(name), "must have at most $maxItems items")
        return value
    }

    private fun checkString(field: String, value: JsonElement, maxLength: Int, pattern: Regex?) {
        if (!isString(value)) return error(field, "must be a string")
        val text = (value as JsonPrimitive).content
        if (text.codePointCount(0, text.length) > maxLength) return error(field, "must have at most $maxLength characters")
        if (pattern != null && !pattern.containsMatchIn(text)) error(field, "must match ${pattern.pattern}")
    }

    private fun checkTimestamp(field: String, value: JsonElement) {
        val ok = isString(value) && try {
            OffsetDateTime.parse((value as JsonPrimitive).content)
            true
        } catch (_: DateTimeParseException) {
            false
        }
        if (!ok) error(field, "must be an RFC 3339 date and time")
    }

    private fun isString(value: JsonElement) = value is JsonPrimitive && value.isString

    private companion object {
        const val MAX_ERRORS = 100
        val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
