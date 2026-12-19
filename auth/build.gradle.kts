// Accounts, passwords, device sessions, tokens, invites and rate limits (roadmap B1).
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":core"))
    api(project(":db"))
    api(libs.ktor.server.core)
    implementation(libs.bouncycastle)

    testImplementation(project(":testing"))
}
