// Blobs: the bytes of files and photos in a store (the file system or S3), their resumable
// uploads, ranged downloads, references from entities, quotas (B6; docs/architecture.md).
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":sync"))

    testImplementation(project(":testing"))
    testImplementation(libs.testcontainers.core)
}
