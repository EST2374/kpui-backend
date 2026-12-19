// Export and erasure of an account's data, and the retention jobs (B5; docs/PRIVACY.md).
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":sync"))
    api(project(":blobs"))

    testImplementation(project(":testing"))
}
