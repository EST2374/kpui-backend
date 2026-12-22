// The Matrix homeserver beside this server (roadmap B15; docs/architecture.md, "One account"):
// where it is, which Matrix name an account has there, and erasing that with the account.
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":auth"))

    testImplementation(project(":testing"))
}
