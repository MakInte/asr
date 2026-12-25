package fieldvoice.capture.sdk.replay

import fieldvoice.capture.sdk.kws.Listening
import fieldvoice.capture.sdk.kws.RingListener
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.ListenTuning
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.sherpa.SherpaJvmBackend
import fieldvoice.wakeword.sherpa.SherpaJvmVadBackend
import fieldvoice.wakeword.sherpa.SherpaKwsEngine
import fieldvoice.wakeword.sherpa.SherpaModelFiles
import fieldvoice.wakeword.sherpa.SileroVad
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.ConcurrentSkipListMap
import kotlin.test.fail
import kotlinx.serialization.json.Json as KJson

/**
 * T3.7 on the JVM: every 08 §9.2 case in `evals/android-replay/` (but the Kannada one, US pilot) through
 * the real capture pipeline with the **real engines**: the APK's sherpa-onnx KWS and Silero VAD files
 * on sherpa-onnx's host natives, behind the same `RingListener`/`GatedSpotter` and `ListenTuning` as
 * `Listening.create`. One test per case and voice; writes `evals/android-replay/report.json`.
 *
 * Without the models or clips each test skips with the reason (a fresh checkout, the Linux CI job);
 * with `-Pfieldvoice.replay.required=true` a missing input fails instead (CI's replay job).
 */
@RunWith(Parameterized::class)
class FixtureReplayTest(private val case: ReplayCase, private val voice: String) {
    @Test fun replay() {
        assumeTrue("${case.name}: pending ${case.script.pending}", case.script.pending == null)
        need(files.missing().isEmpty() && SileroVad.modelFile(models).isFile) { "models missing in $models: run apps/android/tools/fetch-models.sh" }
        need(natives == null) { "sherpa-onnx host natives did not load: $natives" }
        val missing = clips.missing(case.script, voice)
        need(missing.isEmpty()) { "clips missing (${missing.take(3)}…): run apps/android/tools/make-kws-fixtures.sh (macOS)" }

        val o = ReplayRunner(tmp.root, ::listener, Listening.engines, bundles = bundles).run(case, voice, clips)
        val failures = ReplayCheck.failures(case.expect, o)
        val text = ReplayCheck.describe(o)
        println(text)
        results["${case.name}/$voice"] = buildJsonObject {
            put("case", case.name); put("voice", voice); put("pass", failures.isEmpty())
            put("failures", JsonArray(failures.map(::JsonPrimitive)))
            put("outcome", JsonArray(text.lines().map(::JsonPrimitive)))
        }
        if (failures.isNotEmpty()) fail("${case.name}/$voice:\n  " + failures.joinToString("\n  ") + "\n" + text)
    }

    private fun need(ok: Boolean, reason: () -> String) {
        if (ok) return
        if (REQUIRED) fail("${case.name}/$voice: ${reason()} (fieldvoice.replay.required)")
        assumeTrue(reason(), false)
    }

    private fun listener(): RingListener {
        val tuning = ListenTuning()
        val engine = SherpaKwsEngine(SherpaJvmBackend(files), files.modelId)
        val vad = SileroVad(SherpaJvmVadBackend(SileroVad.modelFile(models)), tuning.vad)
        return RingListener(GatedSpotter(engine, vad, tuning.gate), PilotKeywordSets.tuned(tuning))
    }

    companion object {
        @get:ClassRule @JvmStatic val tmp = TemporaryFolder()

        private val REQUIRED = System.getProperty("fieldvoice.replay.required") == "true"
        private val casesDir = File(System.getProperty("fieldvoice.replay.cases"))
        private val clips = ClipSource(File(System.getProperty("fieldvoice.replay.clips")))
        private val models = File(System.getProperty("fieldvoice.replay.models"))
        private val files = SherpaModelFiles.gigaspeech(Listening.kwsDir(models))
        private val reportFile = File(System.getProperty("fieldvoice.replay.report"))
        private val bundles = File(System.getProperty("fieldvoice.schemasDir"), "fixtures/review-bundle")
        private val results = ConcurrentSkipListMap<String, JsonObject>()

        /** Null when the host natives load (or the models are missing, which the test reports instead). */
        private val natives: String? by lazy {
            if (files.missing().isNotEmpty()) null
            else try { SherpaJvmBackend(files).close(); null } catch (t: Throwable) { "${System.getProperty("os.name")} ${System.getProperty("os.arch")}: $t" }
        }

        @JvmStatic @Parameterized.Parameters(name = "{0}/{1}")
        fun cases(): List<Array<Any>> = ReplayCase.all(casesDir).flatMap { c -> c.script.voices.map { arrayOf<Any>(c, it) } }

        /** Writes the report only when every case ran: a partial run (a filter, a skip) leaves the committed one. */
        @AfterClass @JvmStatic fun report() {
            val all = cases().filter { (it[0] as ReplayCase).script.pending == null }.map { "${it[0]}/${it[1]}" }
            if (!results.keys.containsAll(all)) return
            val report = buildJsonObject {
                put("ticket", "T3.7, T4.4")
                put("engines", "${SherpaKwsEngine.ENGINE_ID} ${files.modelId} + ${SileroVad.ENGINE_ID} ${SileroVad.SILERO_V4}, sherpa-onnx host natives")
                put("audio", "composed: macOS `say` clips (tools/make-kws-fixtures.sh) over a seeded floor; synthetic, not field recordings")
                put("pending", JsonArray(ReplayCase.all(casesDir).filter { it.script.pending != null }.map { JsonPrimitive("${it.name}: ${it.script.pending}") }))
                put("passed", results.values.count { (it["pass"] as JsonPrimitive).content == "true" })
                put("runs", results.size)
                put("results", JsonArray(results.values.toList()))
            }
            reportFile.writeText(KJson { prettyPrint = true }.encodeToString(JsonObject.serializer(), report) + "\n")
        }
    }
}
