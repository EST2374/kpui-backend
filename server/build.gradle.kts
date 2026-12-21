plugins {
    id("kpui.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
    application
}

application {
    mainClass = "dev.kpui.backend.server.MainKt"
    applicationName = "kpui-backend"
}

dependencies {
    implementation(project(":core"))
    implementation(project(":db"))
    implementation(project(":auth"))
    implementation(project(":sync"))
    implementation(project(":blobs"))
    implementation(project(":notes"))
    implementation(project(":files"))
    implementation(project(":privacy"))
    implementation(project(":push"))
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
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.logback)
}

// `./gradlew :server:run --args="--dev"` keeps its data in ./data at the repository's root.
tasks.named<JavaExec>("run") {
    workingDir = rootDir
}
