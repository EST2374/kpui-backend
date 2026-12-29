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
    implementation(project(":chat"))
    implementation(project(":pim"))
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

// The files of an installation, which `kpui-backend setup` writes (Setup.FILES).
tasks.processResources {
    from(rootProject.layout.projectDirectory.dir("deploy")) {
        include("compose.yaml", "Caddyfile", "matrix/tuwunel.toml", "backup.sh", "restore.sh")
        into("deploy")
    }
}

tasks.test {
    systemProperty("kpui.deploy", rootProject.layout.projectDirectory.dir("deploy").asFile.absolutePath)
    systemProperty("java.awt.headless", "true")
}

// The real Matrix homeserver with the configuration of deploy/ (B15), in Docker. Not part of
// `check`: CI runs it as a job of its own, and nobody else has to pull its image.
val matrixTest = sourceSets.create("matrixTest") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations[matrixTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[matrixTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())
dependencies {
    "matrixTestImplementation"(libs.testcontainers.core)
}
tasks.register<Test>("matrixTest") {
    group = "verification"
    description = "Signs people in at a real Matrix homeserver and erases them there (needs Docker)."
    testClassesDirs = matrixTest.output.classesDirs
    classpath = matrixTest.runtimeClasspath
    val deploy = rootProject.layout.projectDirectory.dir("deploy")
    inputs.files(deploy.file("matrix/tuwunel.toml"), deploy.file("compose.yaml"))
    systemProperty("kpui.deploy", deploy.asFile.absolutePath)
}

// `./gradlew :server:run --args="--dev"` keeps its data in ./data at the repository's root.
tasks.named<JavaExec>("run") {
    workingDir = rootDir
}
