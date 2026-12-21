package dev.kpui.backend.files

import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.testing.Contract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin checks of `files` and `folders` agree with the contract's schemas: each sample is
 * valid for both or invalid for both, and the invalid ones name the field that is wrong.
 */
class FilesCollectionsTest {
    private val id = "0193f2c4-7a1b-7c3d-8e4f-0123456789ab"
    private val hash = "a".repeat(64)
    private val other = "b".repeat(64)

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
    fun files() {
        val files = FilesCollections.files
        check(files, "FilePayload", """{"name":"report.pdf","sha256":"$hash","size":0}""")
        check(
            files, "FilePayload",
            """{"name":"Urlaub 2026 – Fotos.zip","folder_id":"$id","sha256":"$hash","size":1048576,"modified_at":"2026-12-18T10:00:00Z",
               "media_type":"application/zip","trashed_at":null,
               "versions":[{"sha256":"$other","size":10,"modified_at":"2026-12-17T10:00:00Z","replaced_at":"2026-12-18T10:00:00Z"}],
               "field_clock":{"content":"1766102400000-0000-$id"},"future_field":true}""",
        )
        check(files, "FilePayload", """{"name":"x","sha256":"$hash","size":1,"folder_id":null,"trashed_at":"2026-12-18T10:00:00Z"}""")
        check(files, "FilePayload", """{"sha256":"$hash","size":1}""", "name")
        check(files, "FilePayload", """{"name":"","sha256":"$hash","size":1}""", "name")
        check(files, "FilePayload", """{"name":"a/b","sha256":"$hash","size":1}""", "name")
        check(files, "FilePayload", """{"name":"..","sha256":"$hash","size":1}""", "name")
        check(files, "FilePayload", """{"name":"${"n".repeat(256)}","sha256":"$hash","size":1}""", "name")
        check(files, "FilePayload", """{"name":"x","size":1}""", "sha256")
        check(files, "FilePayload", """{"name":"x","sha256":"${hash.uppercase()}","size":1}""", "sha256")
        check(files, "FilePayload", """{"name":"x","sha256":"$hash"}""", "size")
        check(files, "FilePayload", """{"name":"x","sha256":"$hash","size":-1}""", "size")
        check(files, "FilePayload", """{"name":"x","sha256":"$hash","size":"10"}""", "size")
        check(files, "FilePayload", """{"name":"x","sha256":"$hash","size":1,"folder_id":"root"}""", "folder_id")
        check(files, "FilePayload", """{"name":"x","sha256":"$hash","size":1,"versions":[{"sha256":"$other","size":1}]}""", "versions[0].replaced_at")
        check(files, "FilePayload", """{"name":"x","sha256":"$hash","size":1,"versions":[{"sha256":"nope","size":1,"replaced_at":"2026-12-18T10:00:00Z"}]}""", "versions[0].sha256")
        val tooMany = (1..51).joinToString { """{"sha256":"$other","size":1,"replaced_at":"2026-12-18T10:00:00Z"}""" }
        check(files, "FilePayload", """{"name":"x","sha256":"$hash","size":1,"versions":[$tooMany]}""", "versions")
    }

    @Test
    fun folders() {
        val folders = FilesCollections.folders
        check(folders, "FolderPayload", """{"name":"Documents","parent_id":null}""")
        check(folders, "FolderPayload", """{"name":".config","parent_id":"$id","trashed_at":"2026-12-18T10:00:00Z"}""")
        check(folders, "FolderPayload", """{"parent_id":null}""", "name")
        check(folders, "FolderPayload", """{"name":".","parent_id":null}""", "name")
        check(folders, "FolderPayload", """{"name":"x","parent_id":7}""", "parent_id")
        check(folders, "FolderPayload", """{"name":"x","trashed_at":"soon"}""", "trashed_at")
    }
}
