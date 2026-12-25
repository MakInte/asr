package fieldvoice.wakeword.sherpa

import fieldvoice.wakeword.api.DraftTranscript
import fieldvoice.wakeword.api.WordErrorRate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.Random
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json as KJson

/**
 * Draft STT eval (T5.16): every candidate model in `models/stt` (tools/fetch-models.sh) on the replay's
 * speech clips (tools/make-kws-fixtures.sh: 15 field-report lines × the installed `say` voices), clean
 * and with white noise at 10 dB SNR. Writes evals/draft-stt/report.json with WER, real-time factor and
 * model size per model and condition. Synthetic TTS on a laptop CPU: the numbers rank the models and
 * catch regressions; field WER and phone RTF are [HW] (13 T5.16).
 *
 * Skips with the reason if no model, no clips or no host natives; never writes a report it didn't measure.
 */
class DraftSttReplayTest {
    private val modelsDir = File(System.getProperty("fieldvoice.stt.modelsDir"))
    private val audioDir = File(System.getProperty("fieldvoice.kws.audioDir"))
    private val linesFile = File(System.getProperty("fieldvoice.stt.references"))
    private val reportFile = File(System.getProperty("fieldvoice.stt.report"))

    private class Condition(val name: String, val snrDb: Double?)
    private val conditions = listOf(Condition("clean", null), Condition("white_noise_10db", 10.0))

    @Test fun `transcribe the replay clips with each candidate model and write the draft STT report`() {
        val present = SherpaAsrModelFiles.CANDIDATES.mapValues { (name, f) -> f(File(modelsDir, name)) }.filterValues { it.missing().isEmpty() }
        assumeTrue("no STT model in $modelsDir: run apps/android/tools/fetch-models.sh", present.isNotEmpty())
        val refs = linesFile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        val clips = audioDir.resolve("neg").listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        assumeTrue("no speech clips in $audioDir/neg: run apps/android/tools/make-kws-fixtures.sh (macOS)", clips.isNotEmpty())
        try {
            SherpaJvmAsrBackend(present.values.first()).close()
        } catch (e: Throwable) {
            assumeTrue("sherpa-onnx host natives did not load: $e", false); return
        }
        val audio = clips.map { f ->
            val n = f.name.substringBefore("__").toInt()
            Triple(f.name.substringAfter("__").removeSuffix(".wav"), refs[n - 1], HostAudio.readWav(f))
        }

        val models = present.map { (name, files) ->
            SherpaDraftAsr(SherpaJvmAsrBackend(files, CONFIG), files.modelId).use { asr ->
                asr.transcribe(audio.first().third) // warm-up, not counted
                val byCondition = conditions.map { c ->
                    val rnd = Random(5_16)
                    var total = WordErrorRate.Counts.ZERO
                    val perVoice = sortedMapOf<String, WordErrorRate.Counts>()
                    var audioMs = 0L; var computeMs = 0L
                    val worst = ArrayList<Pair<Double, String>>()
                    for ((voice, ref, pcm) in audio) {
                        val t: DraftTranscript = asr.transcribe(c.snrDb?.let { withNoise(pcm, it, rnd) } ?: pcm)
                        val counts = WordErrorRate.counts(ref, t.text)
                        total += counts
                        perVoice[voice] = (perVoice[voice] ?: WordErrorRate.Counts.ZERO) + counts
                        audioMs += t.audioMs; computeMs += t.computeMs
                        worst += counts.wer to "$voice: \"${t.text}\""
                        assertTrue(t.words.zipWithNext().all { (a, b) -> a.startMs <= b.startMs }, "word times go backwards: ${t.words}")
                    }
                    c to Measured(total, perVoice, audioMs, computeMs, worst.sortedByDescending { it.first }.take(3).map { it.second })
                }
                Triple(name, files, byCondition)
            }
        }

        val pilot = models.firstOrNull { it.first == SherpaAsrModelFiles.PILOT }
        val report = buildJsonObject {
            put("ticket", "T5.16")
            put("description", "On-device draft STT candidates on synthetic TTS (macOS say), host CPU (sherpa-onnx JVM natives). Ranks models; phone RTF and field WER are [HW].")
            put("pilot_model", SherpaAsrModelFiles.PILOT)
            put("clips", audio.size)
            put("voices", audio.map { it.first }.distinct().size)
            put("host", "${System.getProperty("os.name")} ${System.getProperty("os.arch")}, ${Runtime.getRuntime().availableProcessors()} cores")
            put("num_threads", CONFIG.numThreads)
            put("decoding", CONFIG.decodingMethod)
            putJsonArray("models") {
                for ((name, files, byCondition) in models) add(buildJsonObject {
                    put("name", name)
                    put("model_id", files.modelId)
                    put("bytes", files.all.sumOf { it.length() })
                    putJsonObject("conditions") {
                        for ((c, m) in byCondition) put(c.name, m.json())
                    }
                })
            }
        }
        reportFile.parentFile.mkdirs()
        reportFile.writeText(KJson { prettyPrint = true }.encodeToString(JsonObject.serializer(), report) + "\n")

        // Regression gates for the shipped model only; the others are measured for the record.
        pilot?.third?.forEach { (c, m) ->
            val ceiling = if (c.snrDb == null) CLEAN_WER_CEILING else NOISY_WER_CEILING
            assertTrue(m.total.wer <= ceiling, "${pilot.first} ${c.name}: WER ${m.total.wer} > $ceiling")
            assertTrue(m.rtf < 1.0, "${pilot.first} ${c.name}: slower than real time on the host (RTF ${m.rtf})")
        }
    }

    private class Measured(
        val total: WordErrorRate.Counts,
        val perVoice: Map<String, WordErrorRate.Counts>,
        val audioMs: Long,
        val computeMs: Long,
        val worst: List<String>,
    ) {
        val rtf: Double get() = computeMs.toDouble() / audioMs
        fun json() = buildJsonObject {
            put("wer", round(total.wer))
            put("reference_words", total.referenceWords)
            put("substitutions", total.substitutions)
            put("deletions", total.deletions)
            put("insertions", total.insertions)
            put("audio_s", round(audioMs / 1000.0))
            put("compute_s", round(computeMs / 1000.0))
            put("rtf", round(rtf))
            putJsonObject("wer_by_voice") { perVoice.forEach { (v, c) -> put(v, round(c.wer)) } }
            put("worst", buildJsonArray { worst.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }
    }

    companion object {
        val CONFIG = SherpaAsrConfig(numThreads = 2)
        // The pilot model measured 0.27 and 0.64 when it was picked (T5.16); these catch a regression.
        const val CLEAN_WER_CEILING = 0.35
        const val NOISY_WER_CEILING = 0.75

        private fun round(x: Double) = (x * 10_000).roundToInt() / 10_000.0

        /** White noise at [snrDb] below the clip's voiced RMS (samples above ±300, as [HostAudio.speechBounds]). */
        fun withNoise(pcm: ShortArray, snrDb: Double, rnd: Random): ShortArray {
            val voiced = pcm.filter { kotlin.math.abs(it.toInt()) > 300 }
            val rms = sqrt(voiced.sumOf { it.toDouble() * it } / voiced.size.coerceAtLeast(1))
            val sigma = rms / 10.0.pow(snrDb / 20)
            return ShortArray(pcm.size) { i -> (pcm[i] + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-32_768, 32_767).toShort() }
        }
    }
}
