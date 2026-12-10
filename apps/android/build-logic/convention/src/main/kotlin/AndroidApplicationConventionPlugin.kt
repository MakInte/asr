import com.android.build.api.dsl.ApplicationExtension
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
            }
            lint {
                abortOnError = true
                warningsAsErrors = false
            }
        }
        configureKotlin()
    }
}
