package fieldvoice.capture.sdk.replay

import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.capture.sdk.kws.Listening
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * T3.7 on a device: the same `evals/android-replay` cases and runner as the JVM's `FixtureReplayTest`,
 * with the engines the app runs (`Listening.create`: the sherpa-onnx AAR's KWS and Silero VAD, loaded
 * from files). The cases, the clips they use and the models go into the test APK's assets only
 * (capture-sdk/build.gradle.kts, `syncKwsTestAssets`); without them each test skips with the reason.
 * Run it on the 16 KB-page emulator image (Pixel_7a, API 37).
 */
@RunWith(Parameterized::class)
class FixtureReplayOnDeviceTest(private val case: ReplayCase, private val voice: String) {
    @Test fun replay() {
        assumeTrue("${case.name}: pending ${case.script.pending}", case.script.pending == null)
        assumeTrue("models not in the test APK: run apps/android/tools/fetch-models.sh, then rebuild", Listening.available(models))
        val missing = clips.missing(case.script, voice)
        assumeTrue("clips not in the test APK (${missing.take(2)}): run apps/android/tools/make-kws-fixtures.sh, then rebuild", missing.isEmpty())

        val o = ReplayRunner(File(root, "runs"), { Listening.create(models) }, Listening.engines, bundles = File(root, "assets/replay/bundles")).run(case, voice, clips)
        val failures = ReplayCheck.failures(case.expect, o)
        val text = ReplayCheck.describe(o)
        println("$TAG: $text")
        if (failures.isNotEmpty()) fail("${case.name}/$voice:\n  " + failures.joinToString("\n  ") + "\n" + text)
    }

    companion object {
        private const val TAG = "FixtureReplay"
        private val assets = InstrumentationRegistry.getInstrumentation().context.assets
        private val root = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "t37")
        private val models get() = File(root, "assets/models")
        private val clips get() = ClipSource(File(root, "assets/replay/clips"))

        private fun unpack(path: String) {
            val children = assets.list(path).orEmpty()
            if (children.isEmpty()) {
                val f = File(root, "assets/$path")
                f.parentFile!!.mkdirs()
                assets.open(path).use { i -> f.outputStream().use { i.copyTo(it) } }
            } else children.forEach { unpack("$path/$it") }
        }

        @JvmStatic @Parameterized.Parameters(name = "{0}/{1}")
        fun cases(): List<Array<Any>> {
            root.deleteRecursively()
            listOf("models", "replay").filter { assets.list(it).orEmpty().isNotEmpty() }.forEach(::unpack)
            val dir = File(root, "assets/replay/cases")
            return ReplayCase.all(dir).flatMap { c -> c.script.voices.map { arrayOf<Any>(c, it) } }
                .ifEmpty { listOf(arrayOf(ReplayCase("no-cases", ReplayScript("", emptyList(), emptyList(), 0.0, null, "builtin", emptyList(), "the cases are not in the test APK", seed = 0), ReplayExpect(emptyList(), null, null, null, null, emptyMap(), emptyList(), emptyList())), "none")) }
        }
    }
}
