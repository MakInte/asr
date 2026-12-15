plugins {
    alias(libs.plugins.fieldvoice.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

// Room index over the Session packages (T2.3, 08 §3). Exported schemas are committed and reviewed
// (08 §3.4); MigrationTestHelper reads them from the test assets.
room {
    schemaDirectory("$projectDir/schemas")
}

android {
    testOptions.unitTests.isIncludeAndroidResources = true
    sourceSets.getByName("test").assets.directories.add("$projectDir/schemas")
    sourceSets.getByName("androidTest").assets.directories.add("$projectDir/schemas")
}

dependencies {
    api(project(":core-model"))
    // The SQLCipher open-helper factory is passed in (security-impl builds it; capture-sdk wires it).
    api(libs.androidx.sqlite)
    api(libs.room.runtime)
    api(libs.kotlinx.coroutines.core)
    ksp(libs.room.compiler)

    testImplementation(testFixtures(project(":core-model")))
    testImplementation(libs.json.schema.validator)
    // T2.2: package writer over the real Tink cipher (test only; main code sees just FileCipher).
    testImplementation(project(":security-impl"))
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.room.testing)

    androidTestImplementation(project(":security-impl"))
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.kotlin.test)
}

// Package files are held to the shared contract in /schemas (T1.6).
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
}
