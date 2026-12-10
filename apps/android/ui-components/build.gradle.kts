plugins {
    alias(libs.plugins.fieldvoice.android.library)
    alias(libs.plugins.fieldvoice.android.compose)
}

dependencies {
    api(project(":core-model"))
    api(project(":capture-sdk"))
}
