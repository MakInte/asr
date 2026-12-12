import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.application")
        extensions.configure<ApplicationExtension> {
            compileSdk {
                version = release(version("compileSdk").toInt()) { minorApiLevel = version("compileSdkMinor").toInt() }
            }
            defaultConfig {
                minSdk = version("minSdk").toInt()
                targetSdk = version("targetSdk").toInt()
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            compileOptions {
                sourceCompatibility = JAVA_VERSION
                targetCompatibility = JAVA_VERSION
            }
            buildTypes {
                getByName("release") {
                    isMinifyEnabled = true
                    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
                }
            }
            packaging {
                // 16 KB page alignment for native libs (08 §1.1 rule 5): keep .so uncompressed and aligned.
                jniLibs.useLegacyPackaging = false
                jniLibs.excludes += UNUSED_NATIVE_LIBS
            }
            lint {
                abortOnError = true
                warningsAsErrors = false
            }
        }
        extensions.configure<ApplicationAndroidComponentsExtension> {
            val debugAbis = debugExcludedAbis()
            onVariants(selector().withBuildType("debug")) { variant ->
                variant.packaging.jniLibs.excludes.addAll(debugAbis)
                variant.deviceTests.values.forEach { it.packaging.jniLibs.excludes.addAll(debugAbis) }
            }
            // The battery bench build (T1.10) runs on the same dev phones and emulators.
            onVariants(selector().withBuildType("bench")) { variant ->
                variant.packaging.jniLibs.excludes.addAll(debugAbis)
            }
        }
        configureKotlin()
    }
}
