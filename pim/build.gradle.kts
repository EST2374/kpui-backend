// Contacts over CardDAV (B13) and the calendar over CalDAV (B14).
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":sync"))

    testImplementation(project(":testing"))
}
