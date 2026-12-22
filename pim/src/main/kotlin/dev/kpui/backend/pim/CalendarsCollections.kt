package dev.kpui.backend.pim

import dev.kpui.backend.core.FieldError
import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.checkPayload
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/**
 * The calendar as collections of the sync engine (roadmap B14): calendars, and the events and
 * tasks in them, with the schemas of the contract (`CalendarPayload`, `CalendarItemPayload`)
 * and their size limits.
 *
 * They work as [ContactsCollections] do: an item is its iCalendar text, a series with its
 * changed occurrences being one item, and other apps reach the same entities over CalDAV.
 */
public object CalendarsCollections {
    /** The largest item: its iCalendar text as UTF-8 JSON. */
    public const val MAX_ITEM_BYTES: Int = 1024 * 1024

    /** The largest iCalendar text over CalDAV; the rest of [MAX_ITEM_BYTES] is for writing it as JSON. */
    public const val MAX_ICALENDAR_BYTES: Int = 900_000

    /** The largest calendar payload: a name, a description and a few fields. */
    public const val MAX_CALENDAR_BYTES: Int = 16 * 1024

    internal const val CALENDARS = "calendars"
    internal const val ITEMS = "calendar_items"

    /** A colour as the payload has it. */
    internal val COLOR = Regex("^#[0-9A-Fa-f]{6}$")

    /** The highest place in a client's order of calendars. */
    internal const val MAX_ORDER = 1_000_000L

    private val TIME_ZONE = Regex("^[A-Za-z0-9_+/-]+$")

    /** `calendars`: `CalendarPayload`. */
    public val calendars: CollectionDefinition = CollectionDefinition(
        CALENDARS, MAX_CALENDAR_BYTES,
        index = DavResources.index { id, payload -> DavResources.Place(CALENDARS, payload.text("resource_name") ?: id, null) },
    ) { payload ->
        val errors = checkPayload(payload) {
            string("name", required = true, maxLength = 200, pattern = XML_TEXT)
            string("description", maxLength = 1000, pattern = XML_TEXT)
            string("color", maxLength = 7, pattern = COLOR)
            integer("order", min = 0, max = MAX_ORDER)
            string("time_zone", maxLength = 64, pattern = TIME_ZONE)
            stringArray("components", maxItems = ICalendar.KINDS.size, maxLength = 16)
            resourceName()
            fieldClock()
        }
        val components = payload["components"] as? JsonArray
        if (components == null || (components.isNotEmpty() && components.distinct().size == components.size && components.all { (it as? JsonPrimitive)?.content in ICalendar.KINDS })) {
            errors
        } else {
            errors + FieldError("components", "must name VEVENT, VTODO or both, each once")
        }
    }

    /** `calendar_items`: `CalendarItemPayload`. */
    public val items: CollectionDefinition = CollectionDefinition(
        ITEMS, MAX_ITEM_BYTES,
        index = DavResources.index { id, payload ->
            DavResources.Place(payload.text("calendar_id")!!.lowercase(), payload.text("resource_name") ?: "$id.ics", ICalendar.parse(payload.text("icalendar")!!)?.uid)
        },
    ) { payload ->
        val errors = checkPayload(payload) {
            id("calendar_id", required = true)
            string("icalendar", required = true, maxLength = 1_000_000)
            resourceName()
            fieldClock()
        }
        val problem = payload.text("icalendar")?.takeIf { errors.none { it.field == "icalendar" } }?.let(ICalendar::problemWith)
        if (problem == null) errors else errors + FieldError("icalendar", problem.why)
    }

    /** Both, for the server to register. */
    public val all: List<CollectionDefinition> = listOf(calendars, items)

    /** The id of the calendar every account starts with, made like [ContactsCollections.defaultBookId]. */
    public fun defaultCalendarId(spaceId: String): String = uuidV5(UUID.fromString(spaceId), CALENDARS)

    /** Which components the calendar with this [payload] takes: those it names, or both. */
    internal fun components(payload: JsonObject): List<String> =
        (payload["components"] as? JsonArray)?.map { (it as JsonPrimitive).content } ?: ICalendar.KINDS
}
