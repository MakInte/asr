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

## Server events (no FCM)

The app talks only to the utility's own appliance. There is no Firebase or other push service: while the app is on screen or a shift runs, `DeviceEventListener` keeps `GET /api/v1/events/device` open (Server-Sent Events, read token). Events carry only a kind (`{"t":"sync","type":"session_result"}`); the app then fetches over the API. A fresh stream fetches everything, so nothing is lost while it was closed; results also arrive by polling after upload, the sweep, and sign-in. The merged-manifest check fails on any `com.google.firebase` component.
