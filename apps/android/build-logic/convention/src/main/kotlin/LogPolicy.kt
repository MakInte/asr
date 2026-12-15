import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Logging hygiene (08 §10, 10 §4.9, T2.10): `android.util.Log` is banned in every source set of every
 * module, except the one `Telemetry` implementation. Code logs through `Telemetry`, which redacts; a
 * direct `Log` call would bypass the `Redactor`. Comment lines are ignored (KDoc may name the class).
 */
object AndroidLogPolicy {
    /** The only file that may touch `android.util.Log`. */
    const val TELEMETRY_IMPL = "security-impl/src/main/kotlin/fieldvoice/security/LogcatTelemetry.kt"

    private val BANNED = listOf(
        Regex("""\bandroid\.util\.Log\b"""),
        // A wildcard import would let a bare `Log.d(...)` through.
        Regex("""^\s*import\s+android\.util\.\*"""),
    )
    private val COMMENT = Regex("""^\s*(//|/\*|\*)""")

    /** `path:line: text` for each use of `android.util.Log` in [files] outside [allowed] (paths relative to [root]). */
    fun violations(root: File, files: Iterable<File>, allowed: Set<String> = setOf(TELEMETRY_IMPL)): List<String> =
        files.filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .map { it to it.relativeTo(root).invariantSeparatorsPath }
            .filter { (_, rel) -> rel !in allowed }
            .sortedBy { it.second }
            .flatMap { (f, rel) ->
                f.readLines().mapIndexedNotNull { i, line ->
                    if (!COMMENT.containsMatchIn(line) && BANNED.any { it.containsMatchIn(line) }) "$rel:${i + 1}: ${line.trim()}" else null
                }
            }

    /** Release builds must strip `Log.v` and `Log.d` (08 §10): the R8 rule has to be in the app's ProGuard file. */
    fun r8RuleProblems(proguard: String): List<String> {
        val block = Regex("""-assumenosideeffects\s+class\s+android\.util\.Log\s*\{([^}]*)}""").find(proguard)
            ?: return listOf("no '-assumenosideeffects class android.util.Log { ... }' rule")
        return listOf("v", "d").filter { m -> !Regex("""\b$m\s*\(\s*\.\.\.\s*\)""").containsMatchIn(block.groupValues[1]) }
            .map { "the android.util.Log rule does not strip Log.$it" }
    }
}

/** `checkNoAndroidLog`: fails the build on any [AndroidLogPolicy] violation. Wired into `check`. */
abstract class CheckNoAndroidLog : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val rootDir: DirectoryProperty

    @get:Input
    abstract val allowed: SetProperty<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val releaseProguardRules: RegularFileProperty

    @TaskAction
    fun check() {
        val root = rootDir.get().asFile
        val errors = AndroidLogPolicy.violations(root, sources.files, allowed.get()).map {
            "$it\n    use fieldvoice.core.telemetry.Telemetry (CaptureSdk.telemetry), not android.util.Log"
        } + releaseProguardRules.orNull?.asFile?.let { AndroidLogPolicy.r8RuleProblems(it.readText()) }.orEmpty()
        if (errors.isNotEmpty()) throw GradleException("Logging policy violations (08 §10, T2.10):\n  " + errors.joinToString("\n  "))
        logger.lifecycle("Logging policy OK (${sources.files.size} source files)")
    }
}

/**
 * Applied to the root project: registers [CheckNoAndroidLog] over every module's sources (main, test,
 * androidTest, testFixtures) and the release ProGuard file of `app-fieldcrew`.
 */
class LogPolicyPlugin : org.gradle.api.Plugin<org.gradle.api.Project> {
    override fun apply(target: org.gradle.api.Project) {
        check(target == target.rootProject) { "fieldvoice.log.policy is for the root project" }
        target.tasks.register("checkNoAndroidLog", CheckNoAndroidLog::class.java) {
            group = "verification"
            description = "Fails on android.util.Log outside the Telemetry implementation, or a missing R8 Log.v/d rule (T2.10)."
            sources.from(
                target.fileTree(target.layout.projectDirectory) {
                    include("*/src/**/*.kt", "*/src/**/*.java")
                    exclude("build-logic/**", "*/build/**")
                },
            )
            rootDir.set(target.layout.projectDirectory)
            allowed.set(setOf(AndroidLogPolicy.TELEMETRY_IMPL))
            releaseProguardRules.set(target.layout.projectDirectory.file("app-fieldcrew/proguard-rules.pro"))
        }
    }
}
