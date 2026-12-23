package fieldvoice.capture.sdk.feedback

import fieldvoice.wakeword.api.WordErrorRate
import fieldvoice.wakeword.sherpa.SherpaAsrModelFiles
import fieldvoice.wakeword.sherpa.SherpaDraftAsr
import fieldvoice.wakeword.sherpa.SherpaJvmAsrBackend
import fieldvoice.wakeword.sherpa.SherpaJvmKittenTts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToInt
import kotlin.test.assertTrue

/**
 * The bundled voice's eval (Rscribe T7.9), on the host CPU with sherpa-onnx's JVM natives.
 *
 * Every line the phone can say goes through [SpokenText] and the bundled voice ([BundledVoice.MODEL], speaker
 * [BundledVoice.SPEAKER]): the status lines (`fv_say_*`, with sample arguments), sample watcher lines (faults,
 * crew alerts, ETR), and the review fixtures' spoken summaries. For each:
 *
 * - no word may be missing from the lexicons (sherpa skips such a word without a sound): add it to
 *   tools/tts-lexicon-extra.txt;
 * - the audio is transcribed by the draft STT model and scored against the line as the voice was asked to say it
 *   (word error rate: a rough intelligibility check, synthetic on both ends);
 * - synthesis time and audio length give the real-time factor.
 *
 * Writes evals/tts/report.json. Phone latency is measured on the device (FeedbackOnDeviceTest); this ranks and
 * catches regressions. Skips with the reason if the voice, the STT model or the host natives are missing.
 */
class BundledVoiceEvalTest {
    private val models = File(System.getProperty("fieldvoice.replay.models") ?: "models")
    private val schemas = File(System.getProperty("fieldvoice.schemasDir") ?: "../../../schemas")
    private val report = System.getProperty("fieldvoice.tts.report")?.let(::File)

    @Test fun `every spoken line is in the lexicon and understood, faster than real time`() {
        val files = BundledVoice.files(models)
        assumeTrue("no bundled voice in ${BundledVoice.dir(models)}: run apps/android/tools/fetch-models.sh", files.missing().isEmpty())
        val stt = SherpaAsrModelFiles.pilot(File(models, "stt/${SherpaAsrModelFiles.PILOT}"))
        assumeTrue("no draft STT model: run apps/android/tools/fetch-models.sh", stt.missing().isEmpty())
        val tts = try {
            val t0 = System.nanoTime()
            SherpaJvmKittenTts(files.model, files.voices, files.tokens, files.lexicons, BundledVoice.THREADS)
                .to((System.nanoTime() - t0) / 1_000_000)
        } catch (e: Throwable) {
            assumeTrue("sherpa-onnx host natives did not load: $e", false); return
        }
        val (voice, loadMs) = tts
        val lexicon = listOf(files.lexicon, files.extraLexicon).flatMap { f ->
            f.useLines { lines -> lines.filter { !it.startsWith("#") && "||" in it }.map { it.substringBefore("||").trim().lowercase() }.filter { ' ' !in it }.toList() }
        }.toHashSet()

        val lines = statusLines() + WATCHER_LINES + reviewLines()
        val oov = sortedSetOf<String>()
        val rows = ArrayList<Row>()
        SherpaDraftAsr(SherpaJvmAsrBackend(stt), stt.modelId).use { asr ->
            voice.generate("Warm up.", BundledVoice.SPEAKER) // not counted
            for ((source, line) in lines) {
                val sentences = SpokenText.sentences(line)
                sentences.flatten().filter { it.text.first().isLetter() }.flatMap { it.text.lowercase().split(' ') }
                    .filter { it !in lexicon }.forEach { oov += "$it ($source)" }
                var synthMs = 0L
                var firstMs = 0L
                val audio = ArrayList<Float>()
                var rate = 0
                for ((i, s) in sentences.withIndex()) {
                    val t0 = System.nanoTime()
                    val (samples, sampleRate) = voice.generate(SpokenText.join(s), BundledVoice.SPEAKER)
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    if (i == 0) firstMs = ms
                    synthMs += ms
                    rate = sampleRate
                    audio += samples.toList()
                }
                val spoken = sentences.joinToString(" ") { SpokenText.join(it) }
                val heard = asr.transcribe(to16k(audio.toFloatArray(), rate)).text
                rows += Row(source, line, spoken, heard, WordErrorRate.counts(spoken, heard), firstMs, synthMs, audio.size * 1000L / rate.coerceAtLeast(1))
            }
        }
        voice.close()

        val total = rows.fold(WordErrorRate.Counts.ZERO) { a, r -> a + r.counts }
        val rtf = rows.sumOf { it.synthMs }.toDouble() / rows.sumOf { it.audioMs }.coerceAtLeast(1)
        val sizeBytes = files.all.sumOf { it.length() }
        report?.let { f ->
            f.parentFile.mkdirs()
            f.writeText(
                Json { prettyPrint = true }.encodeToString(
                    kotlinx.serialization.json.JsonObject.serializer(),
                    buildJsonObject {
                        put("description", "Bundled offline voice (T7.9) on every spoken line, host CPU (sherpa-onnx JVM natives). WER: the draft STT model on the synthesized audio, against the text the voice was given. Phone latency is measured on the device.")
                        put("model", BundledVoice.MODEL)
                        put("speaker", BundledVoice.SPEAKER)
                        put("threads", BundledVoice.THREADS)
                        put("stt_model", stt.modelId)
                        put("files_bytes", sizeBytes)
                        put("load_ms", loadMs)
                        put("lines", rows.size)
                        put("wer", round(total.wer))
                        put("rtf", round(rtf))
                        put("first_sentence_ms_p50", percentile(rows.map { it.firstMs }, 50))
                        put("first_sentence_ms_max", rows.maxOf { it.firstMs })
                        putJsonArray("oov") { oov.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
                        putJsonObject("wer_by_source") {
                            rows.groupBy { it.source.substringBefore(':') }.forEach { (k, v) ->
                                put(k, round(v.fold(WordErrorRate.Counts.ZERO) { a, r -> a + r.counts }.wer))
                            }
                        }
                        putJsonArray("worst") {
                            rows.sortedByDescending { it.counts.wer }.take(8).forEach { r ->
                                add(buildJsonObject { put("source", r.source); put("said", r.spoken); put("heard", r.heard); put("wer", round(r.counts.wer)) })
                            }
                        }
                    },
                ) + "\n",
            )
        }
        assertTrue(oov.isEmpty(), "words the lexicon lacks (they'd be skipped): $oov")
        assertTrue(total.wer <= WER_CEILING, "bundled voice WER ${total.wer} > $WER_CEILING: ${rows.sortedByDescending { it.counts.wer }.take(3).map { it.spoken + " → " + it.heard }}")
        assertTrue(rtf < 1.0, "bundled voice slower than real time on the host (RTF $rtf)")
    }

    private class Row(
        val source: String, val line: String, val spoken: String, val heard: String,
        val counts: WordErrorRate.Counts, val firstMs: Long, val synthMs: Long, val audioMs: Long,
    )

    /** The `fv_say_*` strings, with sample arguments for their placeholders. */
    private fun statusLines(): List<Pair<String, String>> {
        val xml = File("src/main/res/values/strings.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml)
        val out = ArrayList<Pair<String, String>>()
        val strings = doc.getElementsByTagName("string")
        for (i in 0 until strings.length) {
            val e = strings.item(i)
            val name = e.attributes.getNamedItem("name").nodeValue
            if (!name.startsWith("fv_say_")) continue
            val text = e.textContent.replace("\\'", "'").replace("\\\"", "\"")
                .replace(Regex("""%(\d\$)?s"""), SAMPLE_ARG[name] ?: "two minutes")
                .replace(Regex("""%(\d\$)?d"""), "3")
            out += "status:$name" to text
        }
        return out
    }

    /** The review fixtures' spoken summaries (what a read-back says). */
    private fun reviewLines(): List<Pair<String, String>> =
        File(schemas, "fixtures/review-bundle").listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }.flatMap { f ->
            Regex(""""spoken_summary"\s*:\s*"((?:[^"\\]|\\.)*)"""").findAll(f.readText()).map {
                "review:${f.nameWithoutExtension}" to Json.parseToJsonElement("\"${it.groupValues[1]}\"").jsonPrimitive.content
            }.toList()
        }

    private companion object {
        /** Intelligibility ceiling: synthetic speech scored by a small streaming STT model. */
        const val WER_CEILING = 0.2

        /** The watchers' lines (fault approach, crew alert, ETR), as their tests build them. */
        val WATCHER_LINES = listOf(
            "Downed wire, about 500 feet ahead",
            "Downed wire, about 100 feet away",
            "Crew alert: flooding, about 550 feet to the west",
            "Crew alert: road blocked, about 1.4 miles to the north",
            "Crew alert: road blocked, right here",
            "ETR in 15 minutes for Wire down, unguarded",
            "ETR reached for Wire down, unguarded. Update it if the work isn't done",
        ).map { "watcher:sample" to it }

        val SAMPLE_ARG = mapOf(
            "fv_say_fault_ahead" to "Leaning pole, about 300 feet ahead",
            "fv_say_crew_alert" to "Crew alert: tree on line, about 2 miles to the east",
            "fv_say_etr_reminder" to "ETR in 10 minutes for Pole fire",
            "fv_say_briefing" to "Two open faults on your route. Storm crews are on line 12.",
        )

        fun round(d: Double) = (d * 1000).roundToInt() / 1000.0

        fun percentile(v: List<Long>, p: Int): Long = v.sorted().let { it[((it.size - 1) * p / 100.0).roundToInt()] }

        /** Linear resample to the STT model's 16 kHz, as 16-bit PCM. */
        fun to16k(x: FloatArray, rate: Int): ShortArray {
            val n = (x.size.toLong() * 16_000 / rate).toInt()
            return ShortArray(n) { i ->
                val pos = i.toDouble() * rate / 16_000.0
                val j = pos.toInt()
                val f = pos - j
                val a = x[j.coerceAtMost(x.size - 1)]
                val b = x[(j + 1).coerceAtMost(x.size - 1)]
                ((a + (b - a) * f).coerceIn(-1.0, 1.0) * 32767).roundToInt().toShort()
            }
        }
    }
}
