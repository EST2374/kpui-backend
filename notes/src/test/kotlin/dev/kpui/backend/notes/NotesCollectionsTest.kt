package dev.kpui.backend.notes

import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.testing.Contract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin checks of every collection agree with the contract's schemas: each sample is valid
 * for both or invalid for both, and the invalid ones name the field that is wrong.
 */
class NotesCollectionsTest {
    private val id = "0193f2c4-7a1b-7c3d-8e4f-0123456789ab"

    private fun check(collection: CollectionDefinition, schema: String, json: String, invalidField: String? = null) {
        val payload = Json.parseToJsonElement(json).jsonObject
        val ours = collection.validate(payload)
        val contract = Contract.problemsWithSchema(schema, json)
        if (invalidField == null) {
            assertEquals(emptyList(), ours.map { "${it.field}: ${it.message}" }, json)
            assertEquals(emptyList(), contract, "the contract disagrees about $json")
        } else {
            assertTrue(ours.any { it.field == invalidField }, "expected an error at $invalidField for $json, got $ours")
            assertTrue(contract.isNotEmpty(), "the contract accepts $json, the server does not")
        }
    }

    @Test
    fun notes() {
        val note = NotesCollections.notes
        check(note, "NotePayload", """{"title":"","body":""}""")
        check(
            note, "NotePayload",
            """{"title":"Shopping","body":"# List\n- milk","folder_id":"$id","tags":["home","weekly"],"pinned":true,
               "trashed_at":null,"created_at":"2026-12-18T10:00:00Z","field_clock":{"title":"1766102400000-0000-$id"},"future_field":1}""",
        )
        check(note, "NotePayload", """{"title":"x","body":"y","folder_id":null,"trashed_at":"2026-12-18T10:00:00.123Z"}""")
        check(note, "NotePayload", """{"body":"no title"}""", "title")
        check(note, "NotePayload", """{"title":"x","body":3}""", "body")
        check(note, "NotePayload", """{"title":"${"t".repeat(1001)}","body":""}""", "title")
        check(note, "NotePayload", """{"title":"x","body":"","folder_id":"not-a-uuid"}""", "folder_id")
        check(note, "NotePayload", """{"title":"x","body":"","tags":["ok",7]}""", "tags[1]")
        check(note, "NotePayload", """{"title":"x","body":"","tags":[${(1..101).joinToString { "\"t$it\"" }}]}""", "tags")
        check(note, "NotePayload", """{"title":"x","body":"","pinned":"yes"}""", "pinned")
        check(note, "NotePayload", """{"title":"x","body":"","trashed_at":"yesterday"}""", "trashed_at")
        check(note, "NotePayload", """{"title":"x","body":"","field_clock":{"title":5}}""", "field_clock.title")
        check(note, "NotePayload", """{"title":"x","body":"","field_clock":{"title":"${"9".repeat(65)}"}}""", "field_clock.title")
    }

    @Test
    fun noteFolders() {
        val folders = NotesCollections.noteFolders
        check(folders, "NoteFolderPayload", """{"name":"Work","parent_id":null}""")
        check(folders, "NoteFolderPayload", """{"name":"Sub","parent_id":"$id"}""")
        check(folders, "NoteFolderPayload", """{"parent_id":null}""", "name")
        check(folders, "NoteFolderPayload", """{"name":"x","parent_id":42}""", "parent_id")
    }

    @Test
    fun tasks() {
        val tasks = NotesCollections.tasks
        check(tasks, "TaskPayload", """{"title":"Call","done":false}""")
        check(
            tasks, "TaskPayload",
            """{"title":"Dentist","notes":"bring card","done":true,"completed_at":"2026-12-18T09:00:00Z","list_id":"$id",
               "due":{"date":"2026-12-24","time":"09:30","time_zone":"Europe/Vienna"},"reminders":["2026-12-24T08:00:00Z"],
               "checklist":[{"id":"$id","text":"Insurance card","done":false}],"order":"a0V","trashed_at":null}""",
        )
        check(tasks, "TaskPayload", """{"title":"x","done":false,"due":{"date":"2026-12-24"}}""")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"due":null,"list_id":null,"completed_at":null}""")
        check(tasks, "TaskPayload", """{"title":"x"}""", "done")
        check(tasks, "TaskPayload", """{"title":"x","done":"no"}""", "done")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"due":{"time":"09:30"}}""", "due.date")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"due":{"date":"2026-02-30"}}""", "due.date")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"due":{"date":"2026-12-24","time":"24:00"}}""", "due.time")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"due":"tomorrow"}""", "due")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"reminders":["soon"]}""", "reminders[0]")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"reminders":[${(1..21).joinToString { "\"2026-12-24T08:00:00Z\"" }}]}""", "reminders")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"checklist":[{"id":"$id","text":"a"}]}""", "checklist[0].done")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"checklist":[{"id":"x","text":"a","done":true}]}""", "checklist[0].id")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"checklist":["a"]}""", "checklist[0]")
        check(tasks, "TaskPayload", """{"title":"x","done":false,"order":"${"a".repeat(65)}"}""", "order")
    }

    @Test
    fun taskLists() {
        val lists = NotesCollections.taskLists
        check(lists, "TaskListPayload", """{"name":"Home","order":"a1"}""")
        check(lists, "TaskListPayload", """{"order":"a1"}""", "name")
        check(lists, "TaskListPayload", """{"name":"${"n".repeat(201)}"}""", "name")
    }

    @Test
    fun lengthsCountCharactersNotBytes() {
        // 1000 umlauts are 2000 bytes and still a valid title, as JSON Schema counts characters.
        check(NotesCollections.notes, "NotePayload", """{"title":"${"ä".repeat(1000)}","body":""}""")
        check(NotesCollections.notes, "NotePayload", """{"title":"${"😀".repeat(1000)}","body":""}""")
    }

    @Test
    fun theLimitsAreThoseOfTheRoadmap() {
        assertEquals(1024 * 1024, NotesCollections.notes.maxPayloadBytes)
        assertEquals(1024 * 1024, NotesCollections.tasks.maxPayloadBytes)
        assertEquals(listOf("notes", "note_folders", "tasks", "task_lists"), NotesCollections.all.map { it.name })
    }
}
