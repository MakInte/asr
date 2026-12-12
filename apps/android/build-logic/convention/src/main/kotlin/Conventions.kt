import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

internal val Project.libs: VersionCatalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

internal fun Project.version(alias: String): String =
    libs.findVersion(alias).get().requiredVersion

internal val JAVA_VERSION = JavaVersion.VERSION_17

internal fun Project.configureKotlin() {
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.fromTarget(version("jvmTarget")))
            allWarningsAsErrors.set(false)
            freeCompilerArgs.add("-Xjdk-release=${version("jvmTarget")}")
        }
    }
}

internal const val NAMESPACE_ROOT = "fieldvoice"

/**
 * Debug APKs (the app's debug build and every module's androidTest APK) carry only the ABIs a dev
 * device or emulator can run: arm64-v8a (every phone, and emulators on ARM hosts), plus x86_64 on an
 * x86_64 host. sherpa-onnx ships onnxruntime for four ABIs (~90 MB, uncompressed for 16 KB alignment),
 * which made the debug app ~207 MB: PackageManager stages the APK and keeps a low-storage reserve, so it
 * didn't install on an emulator with ~800 MB free. `-Pfieldvoice.debugAbis=arm64-v8a,x86_64` overrides.
 * The bench build (T1.10) is filtered the same way; release builds are not.
 */
internal fun Project.debugExcludedAbis(): List<String> {
    val keep = (findProperty("fieldvoice.debugAbis") as String?)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
    return (ALL_ABIS - keep.toSet()).map { "lib/$it/**" }
}

private val ALL_ABIS = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

/**
 * sherpa-onnx's C and C++ API libraries: its Kotlin API loads only `libsherpa-onnx-jni.so`, which needs
 * only `libonnxruntime.so` (readelf NEEDED). ~8 MB per ABI, in every variant.
 */
internal val UNUSED_NATIVE_LIBS = listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
