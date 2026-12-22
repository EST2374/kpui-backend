package dev.kpui.backend.photos

import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.testing.Contract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin checks of `photos`, `albums` and `album_photos` agree with the contract's schemas:
 * each sample is valid for both or invalid for both, and the invalid ones name the field.
 */
class PhotosCollectionsTest {
    private val id = "0193f2c4-7a1b-7c3d-8e4f-0123456789ab"
    private val other = "0193f2c4-7a1b-7c3d-8e4f-0123456789ac"
    private val hash = "a".repeat(64)
    private val small = "b".repeat(64)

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
    fun photos() {
        val photos = PhotosCollections.photos
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":0}""")
        check(
            photos, "PhotoPayload",
            """{"sha256":"$hash","size":3145728,"media_type":"image/heic","file_name":"IMG_20260501_140322.heic",
               "taken_at":"2026-05-01T14:03:22.123+02:00","width":4032,"height":3024,"orientation":6,
               "camera":{"make":"samsung","model":"Galaxy S24"},
               "location":{"latitude":48.2082,"longitude":16.3738,"altitude":171.5},
               "thumbnails":{"small":{"sha256":"$small","size":20000,"width":400,"height":300,"media_type":"image/jpeg"},
                             "large":{"sha256":"$small","size":200000,"width":1600,"height":1200}},
               "favorite":true,"caption":"Stephansplatz","trashed_at":null,"field_clock":{"favorite":"1766102400000-0000-$id"},"future":1}""",
        )
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"taken_at":"2026-05-01T14:03:22","location":null,"duration_ms":12000}""")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"location":{"latitude":-33,"longitude":-70}}""")
        check(photos, "PhotoPayload", """{"size":1}""", "sha256")
        check(photos, "PhotoPayload", """{"sha256":"$hash"}""", "size")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"taken_at":"2026-05-01 14:03:22"}""", "taken_at")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"orientation":9}""", "orientation")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"width":0}""", "width")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"location":{"latitude":91,"longitude":0}}""", "location.latitude")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"location":{"latitude":"48.2","longitude":0}}""", "location.latitude")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"location":{"latitude":48.2}}""", "location.longitude")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"camera":{"make":"${"m".repeat(101)}"}}""", "camera.make")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"thumbnails":{"small":{"sha256":"$small","size":1,"width":1}}}""", "thumbnails.small.height")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"thumbnails":{"large":{"sha256":"nope","size":1,"width":1,"height":1}}}""", "thumbnails.large.sha256")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"favorite":"yes"}""", "favorite")
        check(photos, "PhotoPayload", """{"sha256":"$hash","size":1,"caption":"${"c".repeat(2001)}"}""", "caption")
    }

    @Test
    fun albums() {
        check(PhotosCollections.albums, "AlbumPayload", """{"name":"Urlaub 2026","cover_photo_id":"$id"}""")
        check(PhotosCollections.albums, "AlbumPayload", """{"name":"Leer","cover_photo_id":null}""")
        check(PhotosCollections.albums, "AlbumPayload", """{"cover_photo_id":null}""", "name")
        check(PhotosCollections.albums, "AlbumPayload", """{"name":"x","cover_photo_id":"first"}""", "cover_photo_id")
        check(PhotosCollections.albumPhotos, "AlbumPhotoPayload", """{"album_id":"$id","photo_id":"$other","added_at":"2026-12-21T10:00:00Z"}""")
        check(PhotosCollections.albumPhotos, "AlbumPhotoPayload", """{"album_id":"$id"}""", "photo_id")
        check(PhotosCollections.albumPhotos, "AlbumPhotoPayload", """{"album_id":"$id","photo_id":"$other","added_at":"today"}""", "added_at")
    }
}
