// The generic sync engine: spaces, entities, push and pull, tombstones, change events (B2).
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":core"))
    api(project(":db"))
    api(project(":auth"))
    api(libs.ktor.server.core)
    implementation(libs.ktor.server.sse)

    testImplementation(project(":testing"))
}
