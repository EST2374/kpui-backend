pluginManagement {
    // Convention plugins: dependencies and compiler settings are written once, in build-logic.
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "kpui-backend"

// Later roadmap items add their modules here (auth with B1, sync with B2, ...).
include(":core", ":db", ":testing", ":server")
