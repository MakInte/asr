# Field Crew Android app

Gradle multi-module project. Module graph and rules: `docs/android-research/08-android-app-model.md` §1.1. Plan: `docs/android-research/13-implementation-plan.md`.

## Setup (macOS)

The Homebrew JDK is keg-only, so point Gradle at it:

```sh
export JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
./gradlew check            # JVM tests, lint, module-graph rules
./gradlew :app-fieldcrew:assembleDebug
```

`local.properties` (not committed) holds `sdk.dir`. Android Studio's own JBR also works.

## Dependency verification

`gradle/verification-metadata.xml` pins sha256 of every dependency. After changing a dependency:

```sh
./gradlew --write-verification-metadata sha256 assembleDebug check
```

Review the diff before committing: new entries are new code entering the build.
