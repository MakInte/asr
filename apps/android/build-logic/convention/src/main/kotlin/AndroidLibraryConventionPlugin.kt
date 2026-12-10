import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies

class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.library")
        extensions.configure<LibraryExtension> {
            namespace = "$NAMESPACE_ROOT.${name.replace('-', '.')}"
            compileSdk {
                version = release(version("compileSdk").toInt()) { minorApiLevel = version("compileSdkMinor").toInt() }
            }
            defaultConfig {
                minSdk = version("minSdk").toInt()
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
                consumerProguardFiles("consumer-rules.pro")
            }
            compileOptions {
                sourceCompatibility = JAVA_VERSION
                targetCompatibility = JAVA_VERSION
            }
            lint {
                targetSdk = version("targetSdk").toInt()
                abortOnError = true
                warningsAsErrors = false
            }
            testOptions.targetSdk = version("targetSdk").toInt()
        }
        configureKotlin()
        dependencies {
            add("testImplementation", libs.findLibrary("kotlin-test").get())
            add("testImplementation", libs.findLibrary("junit").get())
        }
    }
}
