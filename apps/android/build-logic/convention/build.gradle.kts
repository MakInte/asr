plugins {
    `kotlin-dsl`
}

dependencies {
    compileOnly(libs.android.gradle.plugin)
    compileOnly(libs.kotlin.gradle.plugin)
    compileOnly(libs.compose.gradle.plugin)
    // LogPolicy (T2.10): the planted-violation tests; run by the root `check`.
    testImplementation(libs.junit)
}

gradlePlugin {
    plugins {
        register("jvmLibrary") {
            id = "fieldvoice.jvm.library"
            implementationClass = "JvmLibraryConventionPlugin"
        }
        register("androidLibrary") {
            id = "fieldvoice.android.library"
            implementationClass = "AndroidLibraryConventionPlugin"
        }
        register("androidApplication") {
            id = "fieldvoice.android.application"
            implementationClass = "AndroidApplicationConventionPlugin"
        }
        register("logPolicy") {
            id = "fieldvoice.log.policy"
            implementationClass = "LogPolicyPlugin"
        }
        register("androidCompose") {
            id = "fieldvoice.android.compose"
            implementationClass = "AndroidComposeConventionPlugin"
        }
    }
}
