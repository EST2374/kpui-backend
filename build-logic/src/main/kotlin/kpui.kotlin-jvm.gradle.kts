// The settings every module shares: Kotlin on JVM 21, warnings as errors, JUnit, and the test
// properties that pick the database and point at the contract.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

val libs = the<VersionCatalogsExtension>().named("libs")
fun lib(alias: String) = libs.findLibrary(alias).get()

kotlin {
    jvmToolchain(libs.findVersion("jvm").get().requiredVersion.toInt())
    compilerOptions {
        allWarningsAsErrors = true
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(platform(lib("junit-bom")))
    testRuntimeOnly(lib("junit-launcher"))
}

// `-Pdb=postgres` runs every test against PostgreSQL (Testcontainers); the default is SQLite.
val testDb = providers.gradleProperty("db").orElse("sqlite")
val contract = rootProject.layout.projectDirectory.file("api/openapi.yaml")
val notImplemented = rootProject.layout.projectDirectory.file("api/not-implemented.txt")

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    inputs.property("db", testDb)
    inputs.file(contract)
    inputs.file(notImplemented)
    systemProperty("kpui.test.db", testDb.get())
    systemProperty("kpui.contract", contract.asFile.absolutePath)
    systemProperty("kpui.notImplemented", notImplemented.asFile.absolutePath)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
