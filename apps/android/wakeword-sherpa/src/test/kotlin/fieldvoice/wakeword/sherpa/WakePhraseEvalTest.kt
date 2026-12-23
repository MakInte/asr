package fieldvoice.wakeword.sherpa

import fieldvoice.wakeword.api.GateConfig
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordRole
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.PilotKeywordSets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json as KJson

/**
 * Rscribe T7.10: tunes the wake phrase "okay Rscribe" on the real engines (sherpa KWS behind the Silero gate, as the app
 * runs) and writes evals/wakeword/rscribe-report.json. "Rscribe" is said "are scribe", which the model spells as words,
 * so each candidate is a set of spellings (one keyword id) and a threshold. Each is measured for:
 *  - **hits**: the 12 synthetic voices saying it clean, under cab noise at 10 and 5 dB SNR, and through a radio;
 *  - **false accepts**: field-report speech, speech that sounds near it ("okay describe", "our scribe", …), cab noise
 *    alone and radio chatter.
 * The pick is the highest worst-case hit rate with no false accept, then the higher threshold; the test checks the app's
 * [PilotKeywordSets.START] is that pick. Synthetic voices and synthetic noise: the scouters' own recordings are [HW].
 */
class WakePhraseEvalTest {
    private val modelDir = File(System.getProperty("fieldvoice.kws.modelDir"))
    private val vadModel = File(System.getProperty("fieldvoice.vad.model"))
    private val audioDir = File(System.getProperty("fieldvoice.kws.audioDir"))
    private val reportFile = File(System.getProperty("fieldvoice.kws.report")).resolveSibling("rscribe-report.json")
    private val files = SherpaModelFiles.gigaspeech(modelDir)

    private class Candidate(val spellings: List<String>, val threshold: Float) {
        val name = spellings.joinToString("+") { it.removePrefix("okay ").replace(' ', '_') } + "@" + threshold
        fun keyword() = Keyword(ID, KeywordRole.START, "okay rscribe", threshold = threshold, sounds = spellings)
    }

    @Test fun `tune the okay Rscribe wake phrase and write its report`() {
        assumeTrue("KWS model missing in $modelDir: run apps/android/tools/fetch-models.sh", files.missing().isEmpty())
        assumeTrue("VAD model missing at $vadModel: run apps/android/tools/fetch-models.sh", vadModel.isFile)
        fun clips(dir: String, filter: (File) -> Boolean = { true }) =
            audioDir.resolve(dir).listFiles { f -> f.name.endsWith(".wav") && filter(f) }.orEmpty().sortedBy { it.name }
        val pos = clips("pos") { it.name.startsWith("${ID}__") }
        val neg = clips("neg")
        val near = clips("confusable")
        assumeTrue("no Rscribe clips in $audioDir: run apps/android/tools/make-kws-fixtures.sh (macOS)", pos.isNotEmpty() && near.isNotEmpty())
        try {
            SherpaJvmBackend(files).close()
        } catch (e: Throwable) {
            assumeTrue("sherpa-onnx host natives did not load: $e", false); return
        }
        val said = pos.map { HostAudio.readWav(it) }
        val speech = neg.map { HostAudio.readWav(it) }
        val nearSpeech = near.map { HostAudio.readWav(it) }
        val rnd = java.util.Random(710)
        val cabRef = cabNoise(30.0, rnd)
        val radioSaid = said.map { radio(it, java.util.Random(it.size.toLong())) }
        val radioSpeech = speech.map { radio(it, java.util.Random(it.size.toLong())) }
        val cabAlone = scaled(loop(cabRef, (CAB_SECONDS * KWS_SAMPLE_RATE).toInt()), 3_000.0)

        val candidates = SPELLINGS.flatMap { s -> THRESHOLDS.map { Candidate(s, it) } }
        val pool = Executors.newFixedThreadPool(minOf(3, Runtime.getRuntime().availableProcessors()))
        val results = try {
            candidates.map { c ->
                pool.submit<JsonObject> { measure(c, said, radioSaid, speech, nearSpeech, radioSpeech, cabRef, cabAlone) }
            }.map { it.get() }
        } finally { pool.shutdown() }

        val clean = results.filter { (it["false_accepts"] as JsonObject).values.sumOf { v -> (v as JsonPrimitive).content.toInt() } == 0 }
        val pick = (clean.ifEmpty { results }).maxWith(
            compareBy<JsonObject> { num(it, "worst_hit_rate") }.thenBy { num(it, "mean_hit_rate") }.thenBy { num(it, "threshold") },
        )
        val report = buildJsonObject {
            put("ticket", "T7.10")
            put("engine", SherpaKwsEngine.ENGINE_ID)
            put("model_id", files.modelId)
            put("gate", "Silero VAD gate, GatedSpotter defaults (what the app runs)")
            putJsonObject("audio") {
                put("source", "macOS `say` (12 voices) via apps/android/tools/make-kws-fixtures.sh: synthetic, not scouters")
                put("wake_clips", said.size)
                put("speech_clips", speech.size)
                put("confusable_clips", nearSpeech.size)
                put("confusable_lines", "evals/wakeword/neg_confusable_lines.txt")
                put("cab_noise", "synthetic: engine firing at 30 Hz with 8 harmonics and a slow rpm wobble, brown road noise, white hiss; " +
                    "under every clip and gap of the run, at the SNR against each clip's speech RMS; ${CAB_SECONDS.toInt()} s alone for false accepts")
                put("radio", "300–3000 Hz band, driven into clipping, hiss while keyed, a 150 ms squelch tail")
            }
            put("pick_rule", "no false accept anywhere, then the highest worst-case hit rate, then mean hit rate, then the higher threshold")
            put("known_weakness", "radio: every candidate hears the phrase in at most 2 of 12 clips through the synthetic radio chain; " +
                "the gate is worst_hit_rate_cab > 0.5 (clean and cab), radio is reported only")
            put("pick", pick["candidate"]!!)
            put("candidates", JsonArray(results))
        }
        reportFile.parentFile.mkdirs()
        reportFile.writeText(KJson { prettyPrint = true }.encodeToString(JsonObject.serializer(), report) + "\n")

        val app = PilotKeywordSets.START
        assertEquals(app.id, ID)
        val chosen = candidates.single { it.name == (pick["candidate"] as JsonPrimitive).content }
        assertEquals(chosen.spellings, app.sounds, "PilotKeywordSets.START is not the report's pick ${chosen.name}")
        assertEquals(chosen.threshold, app.threshold, "PilotKeywordSets.START is not the report's pick ${chosen.name}")
        // Radio is reported, not gated: every candidate hears it in 0-2 of 12 clips through the synthetic radio chain
        // (band-limit plus clipping), so it ranks the candidates but no threshold or spelling fixes it.
        assertTrue(num(pick, "worst_hit_rate_cab") > 0.5, "the pick hears the phrase in under half the clips, clean or in the cab: $pick")
    }

    private fun measure(
        c: Candidate, said: List<ShortArray>, radioSaid: List<ShortArray>,
        speech: List<ShortArray>, near: List<ShortArray>, radioSpeech: List<ShortArray>, cabRef: ShortArray, cabAlone: ShortArray,
    ): JsonObject {
        val set = KeywordSet(PilotKeywordSets.IDLE.name, listOf(c.keyword()))
        val spotter = GatedSpotter(
            SherpaKwsEngine(SherpaJvmBackend(files), files.modelId, TOKENS).also { it.prepare(listOf(set)) },
            SileroVad(SherpaJvmVadBackend(vadModel)),
            GateConfig(),
        )
        return spotter.measuring {
            fun hits(clips: List<ShortArray>, snrDb: Double?): Double {
                val speechRms = clips.map { rms(it, HostAudio.speechBounds(it)) }.average()
                val bed: ((Int) -> ShortArray)? =
                    if (snrDb == null) null else { n: Int -> scaled(loop(cabRef, n), speechRms / 10.0.pow(snrDb / 20)) }
                val run = Replay.run(spotter, set, clips, java.util.Random(c.name.hashCode().toLong()), 0.6, 4.0, bed)
                val heard = run.utterances.count { u ->
                    run.detections.any { d -> d.endFrame.value in u.speechStart..(u.speechEnd + KWS_SAMPLE_RATE) }
                }
                return heard.toDouble() / clips.size
            }
            fun falseAccepts(clips: List<ShortArray>, lo: Double, hi: Double): Pair<Int, Double> {
                val run = Replay.run(spotter, set, clips, java.util.Random(c.name.hashCode().toLong() + 1), lo, hi)
                return run.detections.size to run.frames.toDouble() / KWS_SAMPLE_RATE
            }
            val rates = linkedMapOf(
                "clean" to hits(said, null),
                "cab_10db" to hits(said, 10.0),
                "cab_5db" to hits(said, 5.0),
                "radio" to hits(radioSaid, null),
            )
            val fa = linkedMapOf(
                "speech" to falseAccepts(speech, 0.3, 3.0),
                "confusable" to falseAccepts(near, 0.3, 3.0),
                "cab_noise" to falseAccepts(listOf(cabAlone), 0.0, 0.0),
                "radio_chatter" to falseAccepts(radioSpeech, 0.3, 2.0),
            )
            buildJsonObject {
                put("candidate", c.name)
                put("spellings", JsonArray(c.spellings.map(::JsonPrimitive)))
                put("threshold", round3(c.threshold.toDouble()))
                putJsonObject("hit_rate") { rates.forEach { (k, v) -> put(k, round3(v)) } }
                put("worst_hit_rate", round3(rates.values.min()))
                put("worst_hit_rate_cab", round3(rates.filterKeys { it != "radio" }.values.min()))
                put("mean_hit_rate", round3(rates.values.average()))
                putJsonObject("false_accepts") { fa.forEach { (k, v) -> put(k, v.first) } }
                putJsonObject("false_accept_seconds") { fa.forEach { (k, v) -> put(k, round3(v.second)) } }
            }
        }
    }

    private fun GatedSpotter.measuring(block: GatedSpotter.() -> JsonObject): JsonObject = try { block() } finally { close() }

    companion object {
        private const val ID = "start.okay_rscribe"
        private const val CAB_SECONDS = 180.0

        /** BPE pieces for the GigaSpeech KWS model: tools/kws-tokens.py spells every candidate below. */
        private val TOKENS = GigaspeechKwsTokens.TABLE

        private val SPELLINGS = listOf(
            listOf("okay are scribe"),
            listOf("okay our scribe"),
            listOf("okay r scribe"),
            listOf("okay are scribe", "okay our scribe"),
            listOf("okay are scribe", "okay our scribe", "okay r scribe"),
            listOf("okay are scribe", "okay our scribe", "okay r scribe", "okay ar scribe"),
        )
        private val THRESHOLDS = listOf(0.15f, 0.20f, 0.25f, 0.30f, 0.35f)

        private fun num(o: JsonObject, key: String) = (o[key] as JsonPrimitive).content.toDouble()
        private fun round3(x: Double) = (x * 1000).roundToLong() / 1000.0

        private fun rms(c: ShortArray, bounds: Pair<Int, Int> = 0 to c.size): Double {
            var sum = 0.0
            for (i in bounds.first until bounds.second) sum += c[i].toDouble() * c[i]
            return sqrt(sum / (bounds.second - bounds.first).coerceAtLeast(1))
        }

        private fun loop(src: ShortArray, n: Int) = ShortArray(n) { src[it % src.size] }

        private fun scaled(c: ShortArray, targetRms: Double): ShortArray {
            val k = targetRms / rms(c).coerceAtLeast(1e-9)
            return ShortArray(c.size) { (c[it] * k).roundToInt().coerceIn(-32_768, 32_767).toShort() }
        }

        /** A truck cab at a steady speed: engine firing and its harmonics (rpm wobbling), road rumble, hiss. */
        fun cabNoise(seconds: Double, rnd: java.util.Random): ShortArray {
            val n = (seconds * KWS_SAMPLE_RATE).toInt()
            val out = DoubleArray(n)
            var brown = 0.0
            var phase = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / KWS_SAMPLE_RATE
                val f0 = 30.0 * (1 + 0.04 * sin(2 * PI * 0.15 * t))
                phase += 2 * PI * f0 / KWS_SAMPLE_RATE
                var engine = 0.0
                for (h in 1..8) engine += sin(h * phase + h) / h
                brown = 0.995 * brown + rnd.nextGaussian() * 0.1
                out[i] = engine * 0.6 + brown * 1.0 + rnd.nextGaussian() * 0.05
            }
            val r = sqrt(out.sumOf { it * it } / n)
            return ShortArray(n) { (out[it] / r * 3_000).roundToInt().coerceIn(-32_768, 32_767).toShort() }
        }

        /** [c] as heard over a two-way radio: band-limited, clipped, hiss while keyed, a squelch tail. */
        fun radio(c: ShortArray, rnd: java.util.Random): ShortArray {
            val x = DoubleArray(c.size) { c[it].toDouble() }
            val band = lowpass(highpass(x, 300.0), 3_000.0)
            val peak = band.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1.0)
            val tail = KWS_SAMPLE_RATE * 15 / 100
            val out = ShortArray(c.size + tail)
            for (i in out.indices) {
                val v = if (i < band.size) (band[i] / peak * 2.5).coerceIn(-1.0, 1.0) * 9_000 + rnd.nextGaussian() * 400
                else rnd.nextGaussian() * 3_000
                out[i] = v.roundToInt().coerceIn(-32_768, 32_767).toShort()
            }
            return out
        }

        private fun highpass(x: DoubleArray, fc: Double): DoubleArray {
            val rc = 1 / (2 * PI * fc); val dt = 1.0 / KWS_SAMPLE_RATE; val a = rc / (rc + dt)
            val y = DoubleArray(x.size)
            for (i in 1 until x.size) y[i] = a * (y[i - 1] + x[i] - x[i - 1])
            return y
        }

        private fun lowpass(x: DoubleArray, fc: Double): DoubleArray {
            val rc = 1 / (2 * PI * fc); val dt = 1.0 / KWS_SAMPLE_RATE; val a = dt / (rc + dt)
            val y = DoubleArray(x.size)
            for (i in 1 until x.size) y[i] = y[i - 1] + a * (x[i] - y[i - 1])
            return lowpass1(y, a)
        }

        /** A second pole, for a steeper top edge. */
        private fun lowpass1(x: DoubleArray, a: Double): DoubleArray {
            val y = DoubleArray(x.size)
            for (i in 1 until x.size) y[i] = y[i - 1] + a * (x[i] - y[i - 1])
            return y
        }

    }
}
