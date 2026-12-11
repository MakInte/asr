plugins {
    alias(libs.plugins.fieldvoice.jvm.library)
}

dependencies {
    api(project(":core-model"))
    testImplementation(testFixtures(project(":core-model")))
    testImplementation(libs.json.schema.validator)
}

// The logger test validates its lines against the shared contract in /schemas.
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
