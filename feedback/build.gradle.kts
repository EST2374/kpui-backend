// Feedback from the apps for people without a GitHub account: reports become issues in the
// project's repository (kpui's docs/USER-FEEDBACK.md; docs/architecture.md, "Feedback").
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":auth"))

    testImplementation(project(":testing"))
}
