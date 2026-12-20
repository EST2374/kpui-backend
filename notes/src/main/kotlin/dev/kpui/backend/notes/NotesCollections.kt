package dev.kpui.backend.notes

import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.PayloadChecks
import dev.kpui.backend.sync.checkPayload

/**
 * The collections of notes and tasks (roadmap B3): `notes`, `note_folders`, `tasks` and
 * `task_lists`, with the payload schemas of the contract (`NotePayload`, `NoteFolderPayload`,
 * `TaskPayload`, `TaskListPayload`) and their size limits.
 *
 * The server only stores them: merging is the client's (the rules are in the contract's
 * descriptions of the payloads), and reminders fire on the devices.
 */
public object NotesCollections {
    /** The largest note or task payload: 1 MiB of UTF-8 JSON. */
    public const val MAX_ITEM_BYTES: Int = 1024 * 1024

    /** The largest folder or list payload: a name and a few fields. */
    public const val MAX_CONTAINER_BYTES: Int = 16 * 1024

    /** `notes`: `NotePayload`. */
    public val notes: CollectionDefinition = CollectionDefinition("notes", MAX_ITEM_BYTES) { payload ->
        checkPayload(payload) {
            string("title", required = true, maxLength = 1000)
            string("body", required = true, maxLength = 1_000_000)
            id("folder_id", nullable = true)
            stringArray("tags", maxItems = 100, maxLength = 100)
            boolean("pinned")
            timestamp("trashed_at", nullable = true)
            timestamp("created_at")
            fieldClock()
        }
    }

    /** `note_folders`: `NoteFolderPayload`. */
    public val noteFolders: CollectionDefinition = CollectionDefinition("note_folders", MAX_CONTAINER_BYTES) { payload ->
        checkPayload(payload) {
            string("name", required = true, maxLength = 200)
            id("parent_id", nullable = true)
            fieldClock()
        }
    }

    /** `tasks`: `TaskPayload`. */
    public val tasks: CollectionDefinition = CollectionDefinition("tasks", MAX_ITEM_BYTES) { payload ->
        checkPayload(payload) {
            string("title", required = true, maxLength = 1000)
            string("notes", maxLength = 100_000)
            boolean("done", required = true)
            timestamp("completed_at", nullable = true)
            id("list_id", nullable = true)
            obj("due", nullable = true) { due() }
            timestampArray("reminders", maxItems = 20)
            objectArray("checklist", maxItems = 500) {
                id("id", required = true)
                string("text", required = true, maxLength = 1000)
                boolean("done", required = true)
            }
            string("order", maxLength = 64)
            timestamp("trashed_at", nullable = true)
            fieldClock()
        }
    }

    /** `task_lists`: `TaskListPayload`. */
    public val taskLists: CollectionDefinition = CollectionDefinition("task_lists", MAX_CONTAINER_BYTES) { payload ->
        checkPayload(payload) {
            string("name", required = true, maxLength = 200)
            string("order", maxLength = 64)
            fieldClock()
        }
    }

    /** All four, for the server to register. */
    public val all: List<CollectionDefinition> = listOf(notes, noteFolders, tasks, taskLists)

    /** A task's `due`: a date, or a local date and time in a time zone. */
    private fun PayloadChecks.due() {
        date("date", required = true)
        string("time", maxLength = 5, pattern = TIME)
        string("time_zone", maxLength = 64)
    }

    private val TIME = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
}
