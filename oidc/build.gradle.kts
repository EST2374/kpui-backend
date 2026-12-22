// OpenID Connect provider: other servers of the installation, first the Matrix homeserver, sign
// people in with kpui-backend's accounts (roadmap B15; docs/architecture.md, "One account").
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":auth"))

    testImplementation(project(":testing"))
}
