plugins {
    alias(libs.plugins.fieldvoice.android.library)
}

android {
    // FixtureAudioCapture & co. for other modules' JVM tests (T3.x):
    // testImplementation(testFixtures(project(":core-audio")))
    testFixtures {
        enable = true
    }
}

dependencies {
    api(project(":core-model"))

    testFixturesApi(project(":core-model"))
    testFixturesApi(testFixtures(project(":core-model")))
    testFixturesApi(libs.kotlinx.coroutines.core)

    testImplementation(testFixtures(project(":core-model")))
    testImplementation(libs.json.schema.validator)

    // Device smoke test skeleton (compile-checked in CI; runs only on a device/emulator).
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
}

// Audio events are held to the shared contract in /schemas (T1.3).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
