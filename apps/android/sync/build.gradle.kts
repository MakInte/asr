plugins {
    alias(libs.plugins.fieldvoice.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    testOptions.unitTests.isIncludeAndroidResources = true
    // The push → fetch device test (T4.2) serves the contract's review-bundle fixtures.
    sourceSets.getByName("androidTest").assets.directories.add("$rootDir/../../schemas/fixtures")
}

dependencies {
    api(project(":core-model"))
    implementation(project(":storage"))
    api(libs.okhttp)
    // Sign-in (T2.5): AppAuth only drives the Custom Tab; tokens go through OkHttp (TokenEndpoint).
    implementation(libs.appauth)
    // Uploads (T2.6): SessionSyncWorker is the WorkManager fallback after a shift (08 §3.5, F4).
    implementation(libs.work.runtime)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(testFixtures(project(":core-model")))
    // Uploader tests: Room (framework SQLite) and WorkManager's test driver under Robolectric.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.work.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json.schema.validator)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.work.testing)
    androidTestImplementation(libs.okhttp.mockwebserver)
}

// The API client is held to the shared contract in /schemas (T0.7): openapi.yaml and the review-bundle fixtures.
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
