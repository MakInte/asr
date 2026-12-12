package fieldvoice.wakeword.sherpa

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.VirtualClock
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.DetectionLogger
import fieldvoice.wakeword.api.FalseAcceptRates
import fieldvoice.wakeword.api.GateConfig
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordRole
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.VadConfig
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
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json as KJson

/**
 * 08 §9.2 host replay with the real engines: the same sherpa KWS and Silero VAD files as the APK,
 * on the JVM, over synthesized speech fed in the capture's 640-frame blocks. Writes
 * evals/wakeword/report.json with three profiles over the **same audio**, so T3.1's changes can be
 * read before/after: T1.9's phrases ungated (before), the T3.1 phrases ungated, and the T3.1
 * phrases behind the VAD gate (after, what the app runs). Skips with the reason if the models, the
 * audio or the host native library are missing; it never writes a report it didn't measure.
 */
class HostReplayTest {
    private val modelDir = File(System.getProperty("fieldvoice.kws.modelDir"))
    private val vadModel = File(System.getProperty("fieldvoice.vad.model"))
    private val audioDir = File(System.getProperty("fieldvoice.kws.audioDir"))
    private val reportFile = File(System.getProperty("fieldvoice.kws.report"))
    private val files = SherpaModelFiles.gigaspeech(modelDir)

    /** Every token the table uses exists in the model's tokens.txt. */
    @Test fun `token table matches the model vocabulary`() {
        assumeTrue("KWS model missing in $modelDir: run apps/android/tools/fetch-models.sh", files.missing().isEmpty())
        val vocab = files.tokens.readLines().map { it.substringBeforeLast(' ') }.toSet()
        (GigaspeechKwsTokens.TABLE.values + T19_SETS.flatMap { s -> s.keywords.mapNotNull { it.tokens } }).forEach { tokens ->
            tokens.split(' ').forEach { assertTrue(it in vocab, "'$it' of '$tokens' not in tokens.txt") }
        }
        assertTrue(PilotKeywordSets.keywords.all { it.phrase in GigaspeechKwsTokens.TABLE }, "kws-tokens.py PHRASES out of sync")
    }

    private class Profile(val name: String, val description: String, val sets: List<KeywordSet>, val gate: GateConfig)

    private val profiles = listOf(
        Profile("before", "T1.9 phrases and thresholds, every frame to the spotter (T1.9 feeding)", T19_SETS, GateConfig(enabled = false)),
        Profile("phrases_only", "T3.1 phrases and thresholds, every frame to the spotter", PilotKeywordSets.ALL, GateConfig(enabled = false)),
        Profile("after", "T3.1 phrases and thresholds behind the Silero VAD gate (GatedSpotter defaults): what the app runs", PilotKeywordSets.ALL, GateConfig()),
    )

    @Test fun `replay synthesized speech and write the wake-word report`() {
        assumeTrue("KWS model missing in $modelDir: run apps/android/tools/fetch-models.sh", files.missing().isEmpty())
        assumeTrue("VAD model missing at $vadModel: run apps/android/tools/fetch-models.sh", vadModel.isFile)
        val pos = audioDir.resolve("pos").listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        val neg = audioDir.resolve("neg").listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        assumeTrue("no replay audio in $audioDir: run apps/android/tools/make-kws-fixtures.sh (macOS)", pos.isNotEmpty() && neg.isNotEmpty())
        try {
            SherpaJvmBackend(files).close()
        } catch (e: Throwable) { // UnsatisfiedLinkError, missing host natives for this OS/arch
            assumeTrue("sherpa-onnx host natives did not load on ${hostId()}: $e", false); return
        }
        val clipsById = pos.groupBy { it.name.substringBefore("__") }.mapValues { (_, fs) -> fs.map { HostAudio.readWav(it) } }
        profiles.flatMap { p -> p.sets.flatMap { it.keywords } }.distinctBy { it.id }.forEach { k ->
            assertTrue(clipsById[k.id].orEmpty().isNotEmpty(), "no clips for ${k.id}: re-run tools/make-kws-fixtures.sh")
        }
        val speech = neg.map { HostAudio.readWav(it) }

        val pool = Executors.newFixedThreadPool(profiles.size)
        val results = try {
            profiles.map { p -> pool.submit<JsonObject> { measure(p, clipsById, speech) } }.map { it.get() }
        } finally { pool.shutdown() }

        val report = buildJsonObject {
            put("ticket", "T3.1")
            put("engine", SherpaKwsEngine.ENGINE_ID)
            put("model_id", files.modelId)
            put("vad", "${SileroVad.ENGINE_ID} ${SileroVad.SILERO_V4} via sherpa-onnx Vad.compute")
            put("sherpa_onnx", "v2.0.4 (sherpa-onnx-jvm + native-lib, same release as the Android AAR)")
            put("host", hostId())
            putJsonObject("config") {
                val c = SherpaKwsConfig()
                put("num_threads", c.numThreads); put("max_active_paths", c.maxActivePaths)
                put("num_trailing_blanks", c.numTrailingBlanks); put("feed_block_frames", 640)
                put("start_margin_frames", SherpaKwsEngine.DEFAULT_START_MARGIN_FRAMES)
                val g = GateConfig(); val v = VadConfig()
                put("gate_hangover_ms", g.hangoverMs); put("gate_backfill_ms", g.backfillMs)
                put("vad_threshold", v.threshold.toDouble()); put("vad_min_speech_ms", v.minSpeechMs); put("vad_min_silence_ms", v.minSilenceMs)
            }
            putJsonObject("audio") {
                put("source", "macOS `say` TTS via apps/android/tools/make-kws-fixtures.sh; synthetic, NOT the 03 §2.2 field set")
                put("voices", pos.map { it.name.substringAfter("__").removeSuffix(".wav") }.distinct().size)
                put("keyword_clips", pos.size); put("speech_clips", neg.size)
                put("keyword_gaps", "seeded uniform ${GAP_MIN_S}–${GAP_MAX_S} s of floor between clips (random phase against sherpa's own reset)")
                put("background", "gaussian floor sigma 30 LSB under all audio; noise runs: white noise sigma 1000 LSB")
            }
            put("notes", JsonArray(listOf(
                "before/after on the same audio and harness; T1.9's own run (fixed 1.5 s gaps, fewer speech clips) is in report-t1.9.json.",
                "sherpa-onnx KWS resets its decoder after ~1.5 s of trailing silence; with a fixed 1.5 s gap every clip started on that reset, which is most of T1.9's misses. The VAD gate (hangover 1 s, backfill 300 ms) gives every utterance a fresh stream instead.",
                "end_latency_ms = endFrame - end of speech in the clip (energy threshold); start_error_ms = startFrame - start of speech (negative = early).",
                "spotter_duty = frames fed to the keyword spotter / frames of audio (the gate's CPU saving; 1.0 = ungated).",
                "score is absent: sherpa-onnx KWS exposes no confidence.",
                "False accepts per hour from a few minutes of TTS and white noise are not field rates; M1 uses shift logs.",
            ).map(::JsonPrimitive)))
            put("profiles", JsonArray(results))
        }
        reportFile.parentFile.mkdirs()
        reportFile.writeText(KJson { prettyPrint = true }.encodeToString(JsonObject.serializer(), report) + "\n")

        val after = results.single { (it["name"] as JsonPrimitive).content == "after" }
        val detected = ((after["summary"] as JsonObject)["detected"] as JsonPrimitive).content.toInt()
        assertTrue(detected > 0, "the real engines detected nothing: plumbing is broken")
    }

    private fun measure(p: Profile, clipsById: Map<String, List<ShortArray>>, speech: List<ShortArray>): JsonObject {
        val spotter = GatedSpotter(
            SherpaKwsEngine(SherpaJvmBackend(files), files.modelId).also { it.prepare(p.sets) },
            SileroVad(SherpaJvmVadBackend(vadModel)),
            p.gate,
        )
        var totalUtt = 0; var totalHit = 0; var totalCross = 0
        val positives = buildJsonArray {
            p.sets.flatMap { it.keywords }.distinctBy { it.id }.forEach { k ->
                val set = p.sets.first { s -> s.keywords.any { it.id == k.id } }
                val clips = clipsById.getValue(k.id)
                val run = replay(spotter, set, clips, java.util.Random(k.id.hashCode().toLong()), GAP_MIN_S, GAP_MAX_S)
                val hits = run.utterances.mapNotNull { u ->
                    run.detections.firstOrNull { d -> d.keyword.id == k.id && d.endFrame.value in u.speechStart..(u.speechEnd + KWS_SAMPLE_RATE) }?.let { u to it }
                }
                val cross = run.detections.count { it.keyword.id != k.id }
                totalUtt += clips.size; totalHit += hits.size; totalCross += cross
                add(buildJsonObject {
                    put("keyword_id", k.id); put("phrase", k.phrase); put("set", set.name)
                    put("threshold", round3(k.threshold.toDouble())); put("boost", round3(k.boost.toDouble()))
                    put("utterances", clips.size); put("detected", hits.size)
                    put("miss_rate", round3(1 - hits.size.toDouble() / clips.size))
                    put("other_detections", run.detections.size - hits.size)
                    put("end_latency_ms", stats(hits.map { (u, d) -> ms(d.endFrame.value - u.speechEnd) }))
                    put("start_error_ms", stats(hits.map { (u, d) -> ms(d.startFrame.value - u.speechStart) }))
                })
            }
        }

        val noise = List(10) { HostAudio.whiteNoise(30.0, 1_000.0, java.util.Random(1_000L + it)) }
        var faSpeech = 0; var speechSeconds = 0.0
        val duty = HashMap<String, MutableList<Double>>()
        val falseAccepts = buildJsonArray {
            p.sets.forEach { set ->
                listOf("speech" to speech, "noise" to noise).forEach { (kind, clips) ->
                    val (lo, hi) = if (kind == "speech") 0.3 to 3.0 else 0.0 to 0.0
                    val run = replay(spotter, set, clips, java.util.Random(set.name.hashCode().toLong()), lo, hi)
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
                    if (kind == "speech") { faSpeech += rates.values.sumOf { it.falseAccepts }; speechSeconds = run.frames / 16_000.0 }
                    duty.getOrPut(kind) { ArrayList() } += run.spotterFrames.toDouble() / run.frames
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
                        put("spotter_duty", round3(run.spotterFrames.toDouble() / run.frames))
                    })
                }
            }
        }
        spotter.close()
        return buildJsonObject {
            put("name", p.name); put("description", p.description); put("gated", p.gate.enabled)
            putJsonObject("summary") {
                put("utterances", totalUtt); put("detected", totalHit); put("recall", round3(totalHit.toDouble() / totalUtt))
                put("cross_fires_on_keyword_clips", totalCross)
                put("false_accepts_on_speech_all_sets", faSpeech); put("speech_seconds_per_set", round3(speechSeconds))
                put("spotter_duty_speech", round3(duty["speech"].orEmpty().average()))
                put("spotter_duty_noise", round3(duty["noise"].orEmpty().average()))
            }
            put("positives", positives)
            put("false_accepts", falseAccepts)
        }
    }

    // ---- replay plumbing ----

    private class Utterance(val speechStart: Long, val speechEnd: Long)
    private class Run(val detections: List<Detection>, val utterances: List<Utterance>, val frames: Long, val spotterFrames: Long)

    /** Concatenates [clips] with random floor gaps in [lo, hi] s and feeds 640-frame blocks, as capture would. */
    private fun replay(spotter: GatedSpotter, set: KeywordSet, clips: List<ShortArray>, rnd: java.util.Random, lo: Double, hi: Double): Run {
        val gaps = IntArray(clips.size + 1) { ((lo + rnd.nextDouble() * (hi - lo)) * KWS_SAMPLE_RATE).toInt() }
        gaps[clips.size] = maxOf(gaps[clips.size], KWS_SAMPLE_RATE) // let the last clip finish decoding
        val total = clips.sumOf { it.size } + gaps.sum()
        val audio = ShortArray(total)
        val utterances = ArrayList<Utterance>()
        var at = gaps[0]
        clips.forEachIndexed { i, c ->
            c.copyInto(audio, at)
            val (s, e) = HostAudio.speechBounds(c)
            utterances += Utterance(at + s.toLong(), at + e.toLong())
            at += c.size + gaps[i + 1]
        }
        val floor = HostAudio.whiteNoise(total / KWS_SAMPLE_RATE.toDouble() + 1, 30.0, rnd)
        for (i in audio.indices) audio[i] = (audio[i] + floor[i]).coerceIn(-32_768, 32_767).toShort()

        val frames0 = spotter.spotterFrames
        spotter.reset(FramePos(0))
        spotter.activate(set.name, FramePos(0), epoch = 0)
        val out = ArrayList<Detection>()
        var f = 0
        while (f < total) {
            val n = minOf(640, total - f)
            spotter.accept(audio, f, n, FramePos(f.toLong())).forEach { if (it is ListenEvent.Keyword) out += it.detection }
            f += n
        }
        return Run(out, utterances, total.toLong(), spotter.spotterFrames - frames0)
    }

    private fun stats(xs: List<Long>): JsonObject = buildJsonObject {
        if (xs.isEmpty()) return@buildJsonObject
        val s = xs.sorted()
        put("min", s.first()); put("p50", s[s.size / 2]); put("p95", s[((s.size - 1) * 0.95).roundToInt()]); put("max", s.last())
    }

    private fun ms(frames: Long) = (frames * 1000.0 / KWS_SAMPLE_RATE).roundToLong()
    private fun round3(x: Double) = (x * 1000).roundToLong() / 1000.0
    private fun hostId() = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"

    companion object {
        const val GAP_MIN_S = 0.6
        const val GAP_MAX_S = 4.0

        private fun k(id: String, role: KeywordRole, phrase: String, tokens: String, threshold: Float = 0.25f, slot: String? = null) =
            Keyword(id, role, phrase, tokens = tokens, threshold = threshold, slot = slot)

        private val T19_START = k("start.hey_fieldnote", KeywordRole.START, "hey field note", "▁HE Y ▁FI EL D ▁NOT E")
        private val T19_CANCEL = k("cancel.cancel_report", KeywordRole.CANCEL, "cancel report", "▁CAN CE L ▁RE PORT", threshold = 0.35f)

        /** T1.9's sets as committed in 1e9058c (tokens inline: the generated table now holds T3.1's phrases). */
        val T19_SETS = listOf(
            KeywordSet("idle", listOf(T19_START)),
            KeywordSet("recording", listOf(
                k("end.end_report", KeywordRole.END, "end report", "▁EN D ▁RE PORT"),
                k("end.over_and_out", KeywordRole.END, "over and out", "▁OVER ▁AND ▁OUT"),
                T19_CANCEL,
                k("urgent.urgent", KeywordRole.URGENT_HINT, "urgent", "▁ UR G ENT"),
            )),
            KeywordSet("closing", listOf(k("continue.continue", KeywordRole.CONTINUE, "continue", "▁CON T IN U E"), T19_START, T19_CANCEL)),
            KeywordSet("review", listOf(
                k("confirm.confirm", KeywordRole.CONFIRM, "confirm", "▁CON F IR M"),
                k("change.location", KeywordRole.CHANGE, "change location", "▁CHANGE ▁LO C ATION", slot = "location"),
                T19_CANCEL,
                k("repeat.repeat", KeywordRole.REPEAT, "repeat", "▁RE PE AT"),
                k("later.later", KeywordRole.LATER, "later", "▁LA TER"),
                k("details.details", KeywordRole.DETAILS, "details", "▁DE TA IL S"),
            )),
        )
    }
}
