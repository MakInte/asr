plugins {
    alias(libs.plugins.fieldvoice.android.library)
    alias(libs.plugins.fieldvoice.android.compose)
}

dependencies {
    api(project(":core-model"))
    api(project(":capture-sdk"))
    // Home-screen widget (T2.7, 08 §8.1)
    implementation(libs.glance.appwidget)
}
