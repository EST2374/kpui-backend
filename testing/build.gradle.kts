// Fixtures for the other modules' tests: the test databases (SQLite or PostgreSQL by -Pdb) and
// the validator that checks responses against api/openapi.yaml. Never a dependency of main code.
plugins {
    id("kpui.kotlin-jvm")
}

dependencies {
    api(project(":db"))
    api(libs.ktor.client.core)
    implementation(libs.testcontainers.postgresql)
    implementation(libs.json.schema.validator)
    implementation(kotlin("test"))
    runtimeOnly(libs.postgresql)
}
