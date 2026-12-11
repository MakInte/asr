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
        // sherpa-onnx is not on Maven Central. JitPack serves the official GitHub release assets
        // byte for byte (sha256 checked against github.com/k2-fsa/sherpa-onnx/releases, T1.9);
        // verification-metadata.xml pins them. Only this group may come from JitPack.
        exclusiveContent {
            forRepository { maven("https://jitpack.io") { name = "JitPack" } }
            filter { includeGroup("com.github.k2-fsa.sherpa-onnx") }
        }
    }
}

rootProject.name = "fieldvoice-android"

// Module graph: docs/android-research/08-android-app-model.md §1.1
include(
    ":core-model",
    ":wakeword-api",
    ":wakeword-sherpa",
    ":core-audio",
    ":context-sensors",
    ":security-impl",
    ":storage",
    ":sync",
    ":capture-sdk",
    ":ui-components",
    ":app-fieldcrew",
)
