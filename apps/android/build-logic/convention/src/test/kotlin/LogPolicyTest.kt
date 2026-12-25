import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LogPolicyTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun write(rel: String, text: String): File =
        File(tmp.root, rel).also { it.parentFile.mkdirs(); it.writeText(text) }

    private val r8 = "-assumenosideeffects class android.util.Log {\n    public static int v(...);\n    public static int d(...);\n}\n"

    @Test
    fun `a planted android util Log use fails the check`() {
        val clean = write("capture-sdk/src/main/kotlin/Ok.kt", "package x\n/** Uses Telemetry, not `android.util.Log`. */\nfun ok(t: Telemetry) = t.event(\"ok\")\n")
        val bad = write("capture-sdk/src/main/kotlin/Planted.kt", "package x\n\nimport android.util.Log\n\nfun f() { Log.d(\"T\", \"x\") }\n")
        val fqn = write("sync/src/test/kotlin/PlantedTest.java", "class P { void f() { android.util.Log.i(\"T\", \"x\"); } }\n")
        val wildcard = write("storage/src/androidTest/kotlin/W.kt", "import android.util.*\n")
        val v = AndroidLogPolicy.violations(tmp.root, listOf(clean, bad, fqn, wildcard))
        assertEquals(
            listOf(
                "capture-sdk/src/main/kotlin/Planted.kt:3: import android.util.Log",
                "storage/src/androidTest/kotlin/W.kt:1: import android.util.*",
                "sync/src/test/kotlin/PlantedTest.java:1: class P { void f() { android.util.Log.i(\"T\", \"x\"); } }",
            ),
            v,
        )
    }

    @Test
    fun `the Telemetry implementation is the one exception`() {
        val impl = write(AndroidLogPolicy.TELEMETRY_IMPL, "import android.util.Log\n")
        assertEquals(emptyList<String>(), AndroidLogPolicy.violations(tmp.root, listOf(impl)))
    }

    @Test
    fun `the gradle task fails on a planted violation and passes without it`() {
        val project = ProjectBuilder.builder().withProjectDir(tmp.root).build()
        val proguard = write("app-fieldcrew/proguard-rules.pro", r8)
        write("core-model/src/main/kotlin/Fine.kt", "package x\nfun f() = Unit\n")
        project.pluginManager.apply(LogPolicyPlugin::class.java)
        val task = project.tasks.getByName("checkNoAndroidLog") as CheckNoAndroidLog
        task.check() // clean tree passes
        write("capture-sdk/src/main/kotlin/Planted.kt", "import android.util.Log\nfun f() = Log.w(\"T\", \"seal 01JF3Z8Q4W5X6Y7Z8A9BCDEFGH\")\n")
        val err = runCatching { task.check() }.exceptionOrNull()
        assertTrue("expected a failure, got $err", err is GradleException)
        assertTrue(err!!.message!!, "capture-sdk/src/main/kotlin/Planted.kt:1: import android.util.Log" in err.message!!)
        proguard.writeText("# nothing\n")
        File(tmp.root, "capture-sdk/src/main/kotlin/Planted.kt").delete()
        try {
            task.check()
            fail("a missing R8 rule must fail")
        } catch (e: GradleException) {
            assertTrue(e.message!!, "no '-assumenosideeffects class android.util.Log" in e.message!!)
        }
    }

    @Test
    fun `the R8 rule must strip both v and d`() {
        assertEquals(emptyList<String>(), AndroidLogPolicy.r8RuleProblems(r8))
        assertEquals(
            listOf("the android.util.Log rule does not strip Log.v"),
            AndroidLogPolicy.r8RuleProblems("-assumenosideeffects class android.util.Log { public static int d(...); }"),
        )
    }
}
