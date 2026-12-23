plugins {
    alias(libs.plugins.fieldvoice.android.library)
}

android {
    testOptions.unitTests.isIncludeAndroidResources = true
    // Fixture replay suite (T3.7, 08 §9.2): one case parser, composer, runner and checker for the JVM test
    // (host sherpa-onnx natives) and the device test (the AAR).
    sourceSets.getByName("test").kotlin.directories.add("src/replay/kotlin")
    sourceSets.getByName("androidTest").kotlin.directories.add("src/replay/kotlin")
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
    // The fixture replay suite (T3.7) runs the real engines on the JVM: sherpa-onnx's Java API and host natives.
    testImplementation(testFixtures(project(":wakeword-sherpa")))
    testImplementation(libs.snakeyaml)

    // CaptureService instrumented skeleton (compile-checked; runs only on a device/emulator).
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
    // T3.2's WakeOnDeviceTest drives the controller from fixture audio on the device.
    androidTestImplementation(testFixtures(project(":core-audio")))
    androidTestImplementation(testFixtures(project(":core-model")))
    androidTestImplementation(libs.snakeyaml)
}

// The AAR and sherpa-onnx-jvm define the same class names with different APIs: JVM unit tests get only
// the jvm jar (SherpaAndroidBackend is never loaded there).
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx")
}

// The session package is held to the shared contract in /schemas (T1.6).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}

// Fixture replay (T3.7): cases in evals/android-replay, clips from tools/make-kws-fixtures.sh, models from
// tools/fetch-models.sh. Without clips or models the suite skips with the reason, unless
// -Pfieldvoice.replay.required=true (CI's replay job), where a skip is a failure.
val repoRoot = rootProject.layout.projectDirectory.dir("../..")
val replayCases = repoRoot.dir("evals/android-replay")
val replayClips = repoRoot.dir("evals/wakeword/audio")
val modelsDir = rootProject.layout.projectDirectory.dir("models")
tasks.withType<Test>().configureEach {
    systemProperty("fieldvoice.replay.cases", replayCases.asFile.absolutePath)
    systemProperty("fieldvoice.replay.clips", replayClips.asFile.absolutePath)
    systemProperty("fieldvoice.replay.models", modelsDir.asFile.absolutePath)
    systemProperty("fieldvoice.replay.report", replayCases.file("report.json").asFile.absolutePath)
    systemProperty("fieldvoice.replay.required", providers.gradleProperty("fieldvoice.replay.required").orElse("false").get())
    // The bundled voice's eval (T7.9, BundledVoiceEvalTest): same models dir; writes evals/tts/report.json.
    systemProperty("fieldvoice.tts.report", repoRoot.file("evals/tts/report.json").asFile.absolutePath)
    inputs.files(fileTree(modelsDir) { include("tts/**", "stt/**/*.onnx", "stt/**/tokens.txt") }).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("ttsModels")
    outputs.file(repoRoot.file("evals/tts/report.json")).withPropertyName("ttsReport").optional()
    inputs.files(fileTree(replayCases) { include("**/*.yaml", "**/audio.wav", "tts_lines.txt") }).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("replayCases")
    inputs.files(fileTree(replayClips)).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("replayClips")
    inputs.files(fileTree(modelsDir) { include("kws/**/*.onnx", "kws/**/tokens.txt", "vad/*.onnx") }).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("replayModels")
    outputs.file(replayCases.file("report.json")).withPropertyName("replayReport").optional()
}

// The clips each replay case composes from (`say:` keyword ids, `talk:` lines) × its voices, read from the
// case scripts at configuration time so the test APK carries only what the cases use.
val replayClipFiles: List<String> = replayCases.asFile.listFiles().orEmpty().mapNotNull { File(it, "script.yaml").takeIf(File::isFile) }.flatMap { f ->
    val text = f.readText()
    val voices = Regex("""(?m)^voices:\s*\[(.*)]""").find(text)?.groupValues?.get(1)?.split(',')?.map { it.trim() }.orEmpty()
    val says = Regex("""(?m)^\s*-?\s*say:\s*(\S+)""").findAll(text).map { "pos/${it.groupValues[1]}" }.toList()
    val talks = Regex("""(?m)^\s*-?\s*talk:\s*(\d+)""").findAll(text).map { "neg/%02d".format(it.groupValues[1].toInt()) }.toList()
    (says + talks).flatMap { c -> voices.map { v -> "${c}__$v.wav" } }
}.distinct().sorted()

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
    // The fixture replay cases (T3.7) and only the clips they name, for only their voices.
    from(replayCases) {
        include("*/script.yaml", "*/expect.yaml", "*/audio.wav", "tts_lines.txt")
        into("replay/cases")
    }
    // Voice review cases (T4.4): the reports they queue, and the read-back clips.
    from(schemasDir.dir("fixtures/review-bundle")) {
        include("*.json")
        into("replay/bundles")
    }
    from(replayClips) {
        include("tts/**")
        into("replay/clips")
    }
    // The scripted end-to-end run (T4.7, e2e/HandsFreeEndToEndTest): what its worker says, in samantha's voice.
    from(replayClips) {
        val e2e = listOf("start.okay_field_voice", "urgent.this_is_urgent", "end.stop_recording", "confirm.yes_confirm").map { "pos/${it}__samantha.wav" } +
            (1..7).map { "neg/%02d__samantha.wav".format(it) }
        // Those the replay cases already carry come with them (one copy each).
        e2e.filter { it !in replayClipFiles }.forEach { include(it) }
        into("replay/clips")
    }
    from(replayClips) {
        replayClipFiles.forEach { include(it) }
        if (replayClipFiles.isEmpty()) exclude("**")
        into("replay/clips")
    }
    // Draft STT (T5.16, stt/DraftSttOnDeviceTest): a few speech clips and their reference lines. The 137 MB model is
    // not in the APK (an emulator's /data can't hold it twice); `tools/push-models.sh --stage-stt` puts it on the device.
    from(replayClips.dir("neg")) {
        for ((n, voice) in listOf(1 to "samantha", 5 to "eddy", 10 to "reed", 13 to "samantha")) include("%02d__%s.wav".format(n, voice))
        into("stt-clips")
    }
    from(repoRoot.file("evals/wakeword/neg_lines.txt")) { rename { "stt-clips-references.txt" } }
    into(kwsTestAssets)
}
android.sourceSets.getByName("androidTest").assets.srcDir(kwsTestAssets.get().asFile)
// Everything that reads the androidTest assets: the merge, and lint's androidTest analysis/model (which
// otherwise fails Gradle's implicit-dependency check when `check` and a device run share a build).
tasks.matching {
    it.name.endsWith("AndroidTestAssets") || it.name.endsWith("AndroidTestLintModel") ||
        (it.name.startsWith("lint") && it.name.endsWith("AndroidTest"))
}.configureEach { dependsOn(syncKwsTestAssets) }
