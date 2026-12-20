// Push without Google: UnifiedPush endpoints per device and the content-free messages the
// server posts to them (Web Push, RFC 8030, 8291 and 8292) (B10; docs/architecture.md).
plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":sync"))

    testImplementation(project(":testing"))
}
