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

// Later roadmap items add their modules here (privacy with B5, blobs with B6, ...).
include(":core", ":db", ":testing", ":auth", ":sync", ":notes", ":server")
