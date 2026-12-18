plugins {
    id("kpui.kotlin-jvm")
}

dependencies {
    api(libs.coroutines.core)
    implementation(libs.hikari)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    runtimeOnly(libs.sqlite.jdbc)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":testing"))
}
