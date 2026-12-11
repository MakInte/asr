package fieldvoice.wakeword.sherpa

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.VirtualClock
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.DetectionLogger
import fieldvoice.wakeword.api.FalseAcceptRates
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.PilotKeywordSets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json as KJson

/**
 * 08 §9.2 host replay with the real engine: the same sherpa model files as the APK, run on the
 * JVM over synthesized speech, fed in the capture's 640-frame blocks. Writes
 * evals/wakeword/report.json. Skips with the reason if the model, the audio or the host native
 * library is missing; it never writes a report it didn't measure.
 */
class HostReplayTest {
    private val modelDir = File(System.getProperty("fieldvoice.kws.modelDir"))
    private val audioDir = File(System.getProperty("fieldvoice.kws.audioDir"))
    private val reportFile = File(System.getProperty("fieldvoice.kws.report"))
    private val files = SherpaModelFiles.gigaspeech(modelDir)
    private val rnd = Random(20261210)

    /** Every token the table uses exists in the model's tokens.txt. */
    @Test fun `token table matches the model vocabulary`() {
        assumeTrue("KWS model missing in $modelDir: run apps/android/tools/fetch-models.sh", files.missing().isEmpty())
        val vocab = files.tokens.readLines().map { it.substringBeforeLast(' ') }.toSet()
        GigaspeechKwsTokens.TABLE.forEach { (phrase, tokens) ->
            tokens.split(' ').forEach { assertTrue(it in vocab, "'$it' of '$phrase' not in tokens.txt") }
        }
        assertTrue(PilotKeywordSets.keywords.all { it.phrase in GigaspeechKwsTokens.TABLE }, "kws-tokens.py PHRASES out of sync")
    }

    @Test fun `replay synthesized speech and write the wake-word report`() {
        assumeTrue("KWS model missing in $modelDir: run apps/android/tools/fetch-models.sh", files.missing().isEmpty())
        val pos = audioDir.resolve("pos").listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        val neg = audioDir.resolve("neg").listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        assumeTrue("no replay audio in $audioDir: run apps/android/tools/make-kws-fixtures.sh (macOS)", pos.isNotEmpty() && neg.isNotEmpty())
        val backend = try {
            SherpaJvmBackend(files)
        } catch (e: Throwable) { // UnsatisfiedLinkError, missing host natives for this OS/arch
            assumeTrue("sherpa-onnx host natives did not load on ${hostId()}: $e", false); return
        }
        val engine = SherpaKwsEngine(backend, files.modelId)
        engine.prepare(PilotKeywordSets.ALL)
        val byId = PilotKeywordSets.keywords.associateBy { it.id }
        pos.forEach { assertTrue(it.name.substringBefore("__") in byId, "unknown keyword id in ${it.name}") }

        // ---- Keyword utterances: each keyword in the first set that has it. ----
        val positives = buildJsonArray {
            var totalHits = 0
            PilotKeywordSets.keywords.forEach { k ->
                val set = PilotKeywordSets.ALL.first { s -> s.keywords.any { it.id == k.id } }
                val clips = pos.filter { it.name.substringBefore("__") == k.id }.map { readWav(it) }
                val run = replay(engine, set, clips, gapS = 1.5)
                val matched = run.utterances.map { u ->
                    run.detections.firstOrNull { d -> d.keyword.id == k.id && d.endFrame.value in u.speechStart..(u.speechEnd + KWS_SAMPLE_RATE) }
                        ?.let { u to it }
                }
                val hits = matched.filterNotNull()
                totalHits += hits.size
                val endMs = hits.map { (u, d) -> ms(d.endFrame.value - u.speechEnd) }
                val startMs = hits.map { (u, d) -> ms(d.startFrame.value - u.speechStart) }
                add(buildJsonObject {
                    put("keyword_id", k.id); put("phrase", k.phrase); put("set", set.name)
                    put("threshold", k.threshold.toDouble()); put("boost", k.boost.toDouble())
                    put("utterances", clips.size); put("detected", hits.size)
                    put("miss_rate", round3(1 - hits.size.toDouble() / clips.size))
                    put("other_detections", run.detections.size - hits.size)
                    put("end_latency_ms", stats(endMs))
                    put("start_error_ms", stats(startMs))
                })
            }
            assertTrue(totalHits > 0, "the real engine detected nothing: plumbing is broken")
        }

        // ---- False accepts: non-keyword speech and noise, per set, through the DetectionLogger. ----
        val speech = neg.map { readWav(it) }
        val noise = List(10) { whiteNoise(30.0, sigma = 1_000.0) }
        val falseAccepts = buildJsonArray {
            PilotKeywordSets.ALL.forEach { set ->
                listOf("speech" to speech, "noise" to noise).forEach { (kind, clips) ->
                    val run = replay(engine, set, clips, gapS = 0.5)
                    val log = StringBuilder()
                    val clock = VirtualClock()
                    val logger = DetectionLogger(log, clock)
                    var fed = 0L
                    run.detections.forEach { d ->
                        clock.advance((d.endFrame.value - fed) * MonoNanos.PER_SECOND / KWS_SAMPLE_RATE); fed = d.endFrame.value
                        logger.log(d)
                    }
                    val listenedNs = run.frames * MonoNanos.PER_SECOND / KWS_SAMPLE_RATE
                    val rates = FalseAcceptRates.fromJsonl(log.lineSequence(), listenedNs).byKeyword.associateBy { it.keywordId }
                    add(buildJsonObject {
                        put("set", set.name); put("audio", kind); put("seconds", round3(run.frames / 16_000.0))
                        putJsonObject("by_keyword") {
                            set.keywords.forEach { k ->
                                putJsonObject(k.id) {
                                    put("false_accepts", rates[k.id]?.falseAccepts ?: 0)
                                    put("per_hour", round3(rates[k.id]?.perHour ?: 0.0))
                                }
                            }
                        }
                        put("wake_lines_logged", log.lines().count { it.isNotBlank() })
                    })
                }
            }
        }
        engine.close()

        val report = buildJsonObject {
            put("ticket", "T1.9")
            put("engine", SherpaKwsEngine.ENGINE_ID)
            put("model_id", files.modelId)
            put("sherpa_onnx", "v2.0.4 (sherpa-onnx-jvm + native-lib, same release as the Android AAR)")
            put("host", hostId())
            putJsonObject("config") {
                val c = SherpaKwsConfig()
                put("num_threads", c.numThreads); put("max_active_paths", c.maxActivePaths)
                put("num_trailing_blanks", c.numTrailingBlanks); put("feed_block_frames", engine.preferredChunkFrames)
                put("start_margin_frames", SherpaKwsEngine.DEFAULT_START_MARGIN_FRAMES)
            }
            putJsonObject("audio") {
                put("source", "macOS `say` TTS via apps/android/tools/make-kws-fixtures.sh; synthetic, NOT the 03 §2.2 field set")
                put("voices", pos.map { it.name.substringAfter("__").removeSuffix(".wav") }.distinct().size)
                put("keyword_clips", pos.size); put("speech_clips", neg.size)
                put("background", "gaussian floor sigma 30 LSB under all audio; noise runs: white noise sigma 1000 LSB")
            }
            put("notes", JsonArray(listOf(
                "end_latency_ms = endFrame - end of speech in the clip (energy threshold); start_error_ms = startFrame - start of speech (negative = early).",
                "score is absent: sherpa-onnx KWS exposes no confidence.",
                "False accepts per hour from a few minutes of TTS and white noise are not field rates; M1 uses shift logs.",
            ).map(::JsonPrimitive)))
            put("positives", positives)
            put("false_accepts", falseAccepts)
        }
        reportFile.parentFile.mkdirs()
        reportFile.writeText(KJson { prettyPrint = true }.encodeToString(JsonObject.serializer(), report) + "\n")
    }

    // ---- replay plumbing ----

    private class Utterance(val speechStart: Long, val speechEnd: Long)
    private class Run(val detections: List<Detection>, val utterances: List<Utterance>, val frames: Long)

    /** Concatenates [clips] with [gapS] of floor between them and feeds 640-frame blocks, as capture would. */
    private fun replay(engine: SherpaKwsEngine, set: KeywordSet, clips: List<ShortArray>, gapS: Double): Run {
        val gap = (gapS * KWS_SAMPLE_RATE).toInt()
        val total = clips.sumOf { it.size + gap } + gap
        val audio = ShortArray(total)
        val utterances = ArrayList<Utterance>()
        var at = gap
        clips.forEach { c ->
            c.copyInto(audio, at)
            val (s, e) = speechBounds(c)
            utterances += Utterance(at + s.toLong(), at + e.toLong())
            at += c.size + gap
        }
        val floor = whiteNoise(total / KWS_SAMPLE_RATE.toDouble() + 1, sigma = 30.0)
        for (i in audio.indices) audio[i] = (audio[i] + floor[i]).coerceIn(-32_768, 32_767).toShort()

        engine.activate(set.name, FramePos(0), epoch = 0)
        val out = ArrayList<Detection>()
        val block = engine.preferredChunkFrames
        var f = 0
        while (f < total) {
            val n = minOf(block, total - f)
            out += engine.accept(audio, f, n, FramePos(f.toLong()))
            f += n
        }
        return Run(out, utterances, total.toLong())
    }

    private fun speechBounds(c: ShortArray): Pair<Int, Int> {
        val first = c.indexOfFirst { abs(it.toInt()) > 300 }.coerceAtLeast(0)
        val last = c.indexOfLast { abs(it.toInt()) > 300 }.let { if (it < 0) c.size else it + 1 }
        return first to last
    }

    private fun whiteNoise(seconds: Double, sigma: Double): ShortArray {
        val j = java.util.Random(rnd.nextLong())
        return ShortArray((seconds * KWS_SAMPLE_RATE).toInt()) { (j.nextGaussian() * sigma).roundToInt().coerceIn(-32_768, 32_767).toShort() }
    }

    /** 16-bit PCM mono 16 kHz WAV (as `say --data-format=LEI16@16000` writes it). */
    private fun readWav(f: File): ShortArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157) { "${f.name}: not RIFF/WAVE" }
        b.position(12)
        while (b.remaining() >= 8) {
            val id = b.int; val len = b.int
            if (id == 0x20746d66) { // "fmt "
                val p = b.position()
                require(b.getShort(p).toInt() == 1 && b.getShort(p + 2).toInt() == 1 && b.getInt(p + 4) == KWS_SAMPLE_RATE && b.getShort(p + 14).toInt() == 16) {
                    "${f.name}: need PCM16 mono 16 kHz"
                }
            }
            if (id == 0x61746164) return ShortArray(len / 2).also { b.asShortBuffer().get(it) } // "data"
            b.position(b.position() + len + (len and 1))
        }
        error("${f.name}: no data chunk")
    }

    private fun stats(xs: List<Long>): JsonObject = buildJsonObject {
        if (xs.isEmpty()) return@buildJsonObject
        val s = xs.sorted()
        put("min", s.first()); put("p50", s[s.size / 2]); put("p95", s[((s.size - 1) * 0.95).roundToInt()]); put("max", s.last())
    }

    private fun ms(frames: Long) = (frames * 1000.0 / KWS_SAMPLE_RATE).roundToLong()
    private fun round3(x: Double) = (x * 1000).roundToLong() / 1000.0
    private fun hostId() = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"
}
