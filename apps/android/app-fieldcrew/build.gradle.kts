plugins {
    alias(libs.plugins.fieldvoice.android.application)
    alias(libs.plugins.fieldvoice.android.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "fieldvoice.app.fieldcrew"
    defaultConfig {
        applicationId = "fieldvoice.app.fieldcrew"
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation(project(":capture-sdk"))
    implementation(project(":ui-components"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
}
