plugins {
    alias(libs.plugins.fieldvoice.android.library)
}

dependencies {
    api(project(":core-model"))
    testImplementation(testFixtures(project(":core-model")))
    testImplementation(libs.json.schema.validator)
    // T2.2: package writer over the real Tink cipher (test only; main code sees just FileCipher).
    testImplementation(project(":security-impl"))
}

// Package files are held to the shared contract in /schemas (T1.6).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
