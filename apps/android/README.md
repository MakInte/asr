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

## Push (FCM)

FCM is off until the app has a Firebase project. The build doesn't use the google-services plugin. To turn FCM on, add the standard resources (`google_app_id`, `gcm_defaultSenderId`, `google_api_key`, `project_id`) to the app's resources; `FirebaseInitProvider` then initialises and `FieldVoiceMessagingService` receives the server's only push, `{"t":"sync","v":"1"}`. Without it, results arrive by polling after upload, the sweep, and sign-in.
