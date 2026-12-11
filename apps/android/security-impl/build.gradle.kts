plugins {
    alias(libs.plugins.fieldvoice.android.library)
}

// Encryption at rest (T2.2, 10 §4.1–4.2): Keystore wrapping key → Tink keyset → per-scope
// StreamingAead keys, and the SQLCipher passphrase. Depends only on core-model (checkModuleGraph);
// capture-sdk wires it in.
dependencies {
    api(project(":core-model"))
    api(libs.tink.android)
    api(libs.androidx.sqlite)
    implementation(libs.sqlcipher.android)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
}
