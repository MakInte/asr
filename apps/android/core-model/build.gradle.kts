plugins {
    alias(libs.plugins.fieldvoice.jvm.library)
    alias(libs.plugins.kotlin.serialization)
    // VirtualClock & co. for other modules' tests: testImplementation(testFixtures(project(":core-model")))
    `java-test-fixtures`
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json.schema.validator)
}

// Conformance tests read the shared contract in /schemas (T0.6).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
