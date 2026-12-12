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
    // T3.2's WakeOnDeviceTest drives the controller from fixture audio on the device.
    androidTestImplementation(testFixtures(project(":core-audio")))
    androidTestImplementation(testFixtures(project(":core-model")))
}

// The session package is held to the shared contract in /schemas (T1.6).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}

// On-device engine test (T3.1, SherpaOnDeviceTest): the gitignored models (tools/fetch-models.sh) and a
// few replay clips (tools/make-kws-fixtures.sh) go into the **test** APK's assets only, never the AAR.
// Missing inputs give an empty directory and the test skips.
val kwsTestAssets = layout.buildDirectory.dir("generated/kwsTestAssets")
val syncKwsTestAssets = tasks.register<Sync>("syncKwsTestAssets") {
    from(rootProject.layout.projectDirectory.dir("models")) {
        include("kws/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/*.int8.onnx")
        include("kws/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/decoder-epoch-12-avg-2-chunk-16-left-64.onnx")
        include("kws/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/tokens.txt")
        include("kws/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/keywords-empty.txt")
        include("vad/silero_vad.onnx")
        into("models")
    }
    from(rootProject.layout.projectDirectory.dir("../../evals/wakeword/audio/pos")) {
        // Three voices × one phrase per set; the replay report has the per-voice picture.
        for (id in listOf("start.okay_field_voice", "end.stop_recording", "continue.continue", "later.ask_me_later"))
            for (voice in listOf("samantha", "eddy", "reed")) include("${id}__$voice.wav")
        into("clips")
    }
    into(kwsTestAssets)
}
android.sourceSets.getByName("androidTest").assets.srcDir(kwsTestAssets.get().asFile)
// Everything that reads the androidTest assets: the merge, and lint's androidTest analysis/model (which
// otherwise fails Gradle's implicit-dependency check when `check` and a device run share a build).
tasks.matching {
    it.name.endsWith("AndroidTestAssets") || it.name.endsWith("AndroidTestLintModel") ||
        (it.name.startsWith("lint") && it.name.endsWith("AndroidTest"))
}.configureEach { dependsOn(syncKwsTestAssets) }
