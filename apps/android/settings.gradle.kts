pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "fieldvoice-android"

// Module graph: docs/android-research/08-android-app-model.md §1.1
include(
    ":core-model",
    ":wakeword-api",
    ":core-audio",
    ":context-sensors",
    ":storage",
    ":sync",
    ":capture-sdk",
    ":ui-components",
    ":app-fieldcrew",
)
