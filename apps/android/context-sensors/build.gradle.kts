plugins {
    alias(libs.plugins.fieldvoice.android.library)
}

dependencies {
    api(project(":core-model"))
    implementation(libs.play.services.location)
    testImplementation(libs.json.schema.validator)
}

// Trail points are held to the shared contract in /schemas (T1.5).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
