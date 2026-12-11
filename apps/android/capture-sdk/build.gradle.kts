plugins {
    alias(libs.plugins.fieldvoice.android.library)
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

    testImplementation(testFixtures(project(":core-audio")))
    testImplementation(testFixtures(project(":core-model")))
    testImplementation(libs.json.schema.validator)
}

// The session package is held to the shared contract in /schemas (T1.6).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
