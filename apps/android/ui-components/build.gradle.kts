plugins {
    alias(libs.plugins.fieldvoice.android.library)
    alias(libs.plugins.fieldvoice.android.compose)
    alias(libs.plugins.roborazzi)
}

android {
    // Robolectric renders the screens with the library's own strings (T4.6 screenshot tests).
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    api(project(":core-model"))
    api(project(":capture-sdk"))
    // The Field Crew design's icons (Material Symbols).
    api(libs.compose.material.icons.extended)
    // Home-screen widget (T2.7, 08 §8.1)
    implementation(libs.glance.appwidget)
    // BackHandler (the review screen's pin editor)
    implementation(libs.androidx.activity.compose)
    // The review map's basemap (T4.6, 07: MapLibre Native, self-hosted tiles). Off without a style URL.
    implementation(libs.maplibre.android)
    // SecureScreen (T2.10) under Robolectric.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // Compose UI and screenshot tests (T4.6): Robolectric native graphics + Roborazzi.
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.compose.ui.test.manifest)
}

// Screenshots: `recordRoborazziDebug` writes the goldens to src/test/screenshots (commit them),
// `verifyRoborazziDebug` compares against them. They are recorded on macOS: font rendering differs on
// Linux, so CI's plain test run renders every case and checks its semantics without comparing pixels.
roborazzi {
    outputDir.set(file("src/test/screenshots"))
}

// The review fixtures (/schemas/fixtures/review-bundle) are the screenshot cases.
val schemasDir = rootProject.layout.projectDirectory.dir("../../schemas")
tasks.withType<Test>().configureEach {
    inputs.dir(schemasDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("schemas")
    systemProperty("fieldvoice.schemasDir", schemasDir.asFile.absolutePath)
    systemProperty("robolectric.graphicsMode", "NATIVE")
    systemProperty("robolectric.pixelCopyRenderMode", "hardware")
}
