package dev.kpui.backend.pim

import kotlin.test.Test

/** The Kotlin checks of `calendars` and `calendar_items` agree with the contract's schemas. */
class CalendarsCollectionsTest {
    private val id = "0193f2c4-7a1b-7c3d-8e4f-0123456789ab"
    private val event = """BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:a\r\nDTSTART:20260601T100000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"""

    @Test
    fun calendars() {
        val calendars = CalendarsCollections.calendars
        checkAgainstContract(calendars, "CalendarPayload", """{"name":"Calendar"}""")
        checkAgainstContract(
            calendars, "CalendarPayload",
            """{"name":"Arbeit","description":"Alles","color":"#ff8800","order":2,"time_zone":"America/Argentina/Buenos_Aires","components":["VTODO"],"resource_name":"work","field_clock":{"name":"1766102400000-0000-$id"},"future":1}""",
        )
        checkAgainstContract(calendars, "CalendarPayload", """{"color":"#ff8800"}""", "name")
        checkAgainstContract(calendars, "CalendarPayload", """{"name":"x","color":"red"}""", "color")
        checkAgainstContract(calendars, "CalendarPayload", """{"name":"x","color":"#ff8800ff"}""", "color")
        checkAgainstContract(calendars, "CalendarPayload", """{"name":"x","order":-1}""", "order")
        checkAgainstContract(calendars, "CalendarPayload", """{"name":"x","time_zone":"Mitteleuropäische Zeit"}""", "time_zone")
        for (components in listOf("[]", """["VJOURNAL"]""", """["VEVENT","VEVENT"]""", """"VEVENT"""", "[1]", "null")) {
            checkAgainstContract(calendars, "CalendarPayload", """{"name":"x","components":$components}""", "components")
        }
    }

    @Test
    fun calendarItems() {
        val items = CalendarsCollections.items
        checkAgainstContract(items, "CalendarItemPayload", """{"calendar_id":"$id","icalendar":"$event"}""")
        checkAgainstContract(items, "CalendarItemPayload", """{"icalendar":"$event"}""", "calendar_id")
        checkAgainstContract(items, "CalendarItemPayload", """{"calendar_id":"$id"}""", "icalendar")
        checkAgainstContract(items, "CalendarItemPayload", """{"calendar_id":"$id","icalendar":"Arzt"}""", "icalendar")
        checkAgainstContract(items, "CalendarItemPayload", """{"calendar_id":"$id","icalendar":"${event.replace("VEVENT", "VJOURNAL")}"}""", "icalendar", inSchema = false)
        checkAgainstContract(items, "CalendarItemPayload", """{"calendar_id":"$id","icalendar":"${event.replace("UID:a\\r\\n", "")}"}""", "icalendar", inSchema = false)
        checkAgainstContract(items, "CalendarItemPayload", """{"calendar_id":"$id","icalendar":"$event$event"}""", "icalendar", inSchema = false)
    }
}
