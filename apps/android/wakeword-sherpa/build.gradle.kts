plugins {
    alias(libs.plugins.fieldvoice.jvm.library)
    `java-test-fixtures`
}

// Engine module: may depend only on wakeword-api/core-model (checkModuleGraph). The sherpa
// binding itself is not a main dependency: the Android AAR and the JVM jar define the same class
// names with different APIs, so each side implements KwsBackend (Android: capture-sdk).
dependencies {
    api(project(":wakeword-api"))
    testImplementation(testFixtures(project(":core-model")))
    // The host KwsBackend/VadBackend on sherpa-onnx's Java API (test fixtures): this module's replay and
    // capture-sdk's fixture replay suite (T3.7) both run the real engines on the JVM.
    testFixturesApi(libs.sherpa.onnx.jvm)
    testFixturesRuntimeOnly(libs.sherpa.onnx.native.osx.aarch64)
    testFixturesRuntimeOnly(libs.sherpa.onnx.native.linux.x64)
}

// Host replay (08 §9.2): the same model files as the APK, fetched by tools/fetch-models.sh;
// audio from tools/make-kws-fixtures.sh; Silero VAD (T3.1) from the same fetch script. The replay test skips (with the reason) if either is missing.
val repoRoot = rootProject.layout.projectDirectory.dir("../..")
val kwsModelDir = rootProject.layout.projectDirectory.dir("models/kws/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01")
val kwsAudioDir = repoRoot.dir("evals/wakeword/audio")
val vadModel = rootProject.layout.projectDirectory.file("models/vad/silero_vad.onnx")
tasks.withType<Test>().configureEach {
    systemProperty("fieldvoice.kws.modelDir", kwsModelDir.asFile.absolutePath)
    systemProperty("fieldvoice.kws.audioDir", kwsAudioDir.asFile.absolutePath)
    systemProperty("fieldvoice.vad.model", vadModel.asFile.absolutePath)
    systemProperty("fieldvoice.kws.report", repoRoot.file("evals/wakeword/report.json").asFile.absolutePath)
    // Re-run when the model or the audio changes (the directories may be absent).
    inputs.files(fileTree(kwsModelDir)).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("kwsModel")
    inputs.files(fileTree(kwsAudioDir)).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("kwsAudio")
    inputs.files(files(vadModel).filter { it.isFile }).withPathSensitivity(PathSensitivity.NONE).withPropertyName("vadModel")
    outputs.file(repoRoot.file("evals/wakeword/report.json")).withPropertyName("kwsReport").optional()
    // T7.10's wake-phrase tuning (WakePhraseEvalTest) writes beside it, and holds minutes of audio per candidate.
    outputs.file(repoRoot.file("evals/wakeword/rscribe-report.json")).withPropertyName("rscribeReport").optional()
    inputs.files(files(repoRoot.file("evals/wakeword/neg_confusable_lines.txt"))).withPathSensitivity(PathSensitivity.NONE).withPropertyName("confusableLines")
    // T8.5's voice commands (CommandPhraseEvalTest) at each candidate threshold.
    outputs.file(repoRoot.file("evals/wakeword/commands-report.json")).withPropertyName("commandsReport").optional()
    inputs.files(files(repoRoot.file("evals/wakeword/neg_command_lines.txt"))).withPathSensitivity(PathSensitivity.NONE).withPropertyName("commandLines")
    maxHeapSize = "2g"
}

// Draft STT eval (T5.16, DraftSttReplayTest): the candidate models from tools/fetch-models.sh, the same speech
// clips, and their reference lines. Skips (with the reason) when the models or clips are missing.
val sttModelsDir = rootProject.layout.projectDirectory.dir("models/stt")
val sttReferences = repoRoot.file("evals/wakeword/neg_lines.txt")
val sttReport = repoRoot.file("evals/draft-stt/report.json")
tasks.withType<Test>().configureEach {
    systemProperty("fieldvoice.stt.modelsDir", sttModelsDir.asFile.absolutePath)
    systemProperty("fieldvoice.stt.references", sttReferences.asFile.absolutePath)
    systemProperty("fieldvoice.stt.report", sttReport.asFile.absolutePath)
    inputs.files(fileTree(sttModelsDir) { include("**/*.onnx", "**/tokens.txt") }).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("sttModels")
    inputs.file(sttReferences).withPathSensitivity(PathSensitivity.NONE).withPropertyName("sttReferences")
    outputs.file(sttReport).withPropertyName("sttReport").optional()
}
