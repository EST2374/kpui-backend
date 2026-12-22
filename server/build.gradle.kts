plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
    application
}

application {
    mainClass = "dev.kpui.backend.server.MainKt"
    applicationName = "kpui-backend"
    // Thumbnails (B9) draw with Java 2D, which must never look for a display on a server.
    applicationDefaultJvmArgs = listOf("-Djava.awt.headless=true")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":db"))
    implementation(project(":auth"))
    implementation(project(":sync"))
    implementation(project(":blobs"))
    implementation(project(":notes"))
    implementation(project(":files"))
    implementation(project(":photos"))
    implementation(project(":privacy"))
    implementation(project(":push"))
    implementation(project(":oidc"))
    implementation(project(":feedback"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.id)
    implementation(libs.ktor.server.body.limit)
    implementation(libs.ktor.server.sse)
    implementation(libs.ktor.serialization.json)
    runtimeOnly(libs.logback)

    testImplementation(project(":testing"))
    testImplementation(testFixtures(project(":photos")))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.logback)
}

tasks.test {
    systemProperty("java.awt.headless", "true")
}

// `./gradlew :server:run --args="--dev"` keeps its data in ./data at the repository's root.
tasks.named<JavaExec>("run") {
    workingDir = rootDir
}
