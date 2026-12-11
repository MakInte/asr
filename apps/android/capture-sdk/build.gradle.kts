plugins {
    alias(libs.plugins.fieldvoice.android.library)
}

android {
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    api(project(":core-model"))
    api(project(":wakeword-api"))
    implementation(project(":wakeword-sherpa"))
    // The AAR's POM lists no dependencies; non-transitive anyway so the JVM jar (same class names,
    // different API) can never join it on the Android classpath.
    implementation(libs.sherpa.onnx.android) { isTransitive = false }
    implementation(project(":core-audio"))
    implementation(project(":context-sensors"))
    implementation(project(":storage"))
    implementation(project(":sync"))
    // Encryption at rest (T2.2): the Keystore/Tink FileCipher replaces PlaintextFileCipher.
    implementation(project(":security-impl"))
    implementation(libs.androidx.core.ktx)
    // SweepWorker and RetentionWorker (T2.9, 08 §3.5).
    implementation(libs.work.runtime)

    testImplementation(testFixtures(project(":core-audio")))
    testImplementation(testFixtures(project(":core-model")))
    testImplementation(libs.json.schema.validator)
    // Trigger entry points (T2.7): receiver, trampoline and start intents under Robolectric.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // Capture → Room → uploader wiring (T2.6) against a MockWebServer.
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.work.testing)

    // CaptureService instrumented skeleton (compile-checked; runs only on a device/emulator).
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
}

// The session package is held to the shared contract in /schemas (T1.6).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
