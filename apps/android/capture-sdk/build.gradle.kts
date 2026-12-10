plugins {
    alias(libs.plugins.fieldvoice.android.library)
}

dependencies {
    api(project(":core-model"))
    api(project(":wakeword-api"))
    implementation(project(":core-audio"))
    implementation(project(":context-sensors"))
    implementation(project(":storage"))
    implementation(project(":sync"))
}
