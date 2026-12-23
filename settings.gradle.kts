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

// Later roadmap items add their modules here (files with B8, ...).
include(":core", ":db", ":testing", ":auth", ":sync", ":blobs", ":notes", ":files", ":photos", ":privacy", ":push", ":oidc", ":chat", ":pim", ":feedback", ":server")
