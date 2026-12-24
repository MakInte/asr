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

## Release builds and in-app updates (Rscribe T8.11)

CI's `supply-chain` job uploads `app-release-unsigned`: the release APK (the first of its two reproducible
builds) and Gradle's `output-metadata.json`. The release signing key is the utility's and never goes to CI.
Sign the APK on a trusted machine, beside the metadata, then offer it to the phones from the appliance:

    apksigner sign --ks release.jks --out app-fieldcrew-release.apk app-fieldcrew-release-unsigned.apk
    sudo birdseye app import app-fieldcrew-release.apk --notes "What changed, in a line"

Phones check the appliance at most every 12 hours (`GET /app/release`) and show "App update available" on
the home screen when its version code is above their own. The download resumes after a break and is checked
against the SHA-256 the server lists; Install waits until the shift ends (installing restarts the app) and
Android asks the user before it installs. Android refuses a build signed by another key, so every build must
be signed with the same release key as the one on the phones; a phone set up from a debug build must be
reinstalled once. Raise `versionCode` in `app-fieldcrew/build.gradle.kts` for every release.
