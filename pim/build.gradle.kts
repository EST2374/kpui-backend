// Contacts over CardDAV (B13); the calendar over CalDAV follows (B14).
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":sync"))

    testImplementation(project(":testing"))
}
