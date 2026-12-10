plugins {
    alias(libs.plugins.fieldvoice.android.library)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":core-model"))
    implementation(project(":storage"))
    api(libs.okhttp)
    testImplementation(libs.okhttp.mockwebserver)
}

// The API client is held to the shared contract in /schemas (T0.7): openapi.yaml and the review-bundle fixtures.
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
