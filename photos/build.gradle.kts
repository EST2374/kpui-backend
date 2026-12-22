// Photos: backup of the camera folder, albums, thumbnails and EXIF (B9). The collections are
// sync collections over blobs; the server reads EXIF and makes thumbnails for plaintext
// uploads with the JDK's ImageIO, so no image library is added.
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
    // Pictures with EXIF for the tests here and in :server.
    `java-test-fixtures`
}

dependencies {
    api(project(":blobs"))

    testImplementation(project(":testing"))
}

tasks.test {
    systemProperty("java.awt.headless", "true")
}
