package fieldvoice.wakeword.sherpa

import fieldvoice.core.voice.VoiceCommand
import fieldvoice.wakeword.api.GateConfig
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordRole
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.VoiceCommandKeywords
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
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json as KJson

/**
 * Rscribe T8.5: the voice commands on the real engines (sherpa KWS behind the Silero gate, the recording set as the app
 * runs it, with five register assets listening) at each candidate threshold. Writes evals/wakeword/commands-report.json.
 * Each group of keywords is measured for:
 *  - **hits**: 12 synthetic voices saying each command or asset, clean and under cab noise at 10 dB SNR;
 *  - **wrong fires**: another command or asset heard on a clip ("ETR two hours" heard as three, pole 4417 as 4471);
 *  - **false accepts**: report speech near the commands (evals/wakeword/neg_command_lines.txt, a near asset id among
 *    them), the general report speech, and cab noise alone.
 * Per group (job commands, alerts, take photo, assets) the pick is the fewest false accepts and wrong fires, then the
 * highest worst-keyword hit rate, then the mean, then the higher threshold; the test checks [VoiceCommandKeywords]
 * uses it. Take photo and assets are heard anywhere in a report, so every false accept counts. Job commands and alerts
 * count only right after the wake phrase ([VoiceCommand.needsWake], the reducer), and the near-command lines say
 * their words outright ("the road was blocked earlier", "some flooding near the creek"), which no threshold can tell
 * from the command: for those two groups a fire on the near-command lines ranks after the hit rates, and is reported.
 */
class CommandPhraseEvalTest {
    private val modelDir = File(System.getProperty("fieldvoice.kws.modelDir"))
    private val vadModel = File(System.getProperty("fieldvoice.vad.model"))
    private val audioDir = File(System.getProperty("fieldvoice.kws.audioDir"))
    private val reportFile = File(System.getProperty("fieldvoice.kws.report")).resolveSibling("commands-report.json")
    private val files = SherpaModelFiles.gigaspeech(modelDir)

    private enum class Group { JOB, ALERT, PHOTO, ASSET }

    private fun group(k: Keyword): Group? = when {
        k.role != KeywordRole.COMMAND -> null
        k.id.startsWith("${VoiceCommandKeywords.ASSET}.") -> Group.ASSET
        else -> when (val c = VoiceCommandKeywords.command(k)) {
            is VoiceCommand.Alert -> Group.ALERT
            VoiceCommand.TakePhoto -> Group.PHOTO
            else -> if (c?.endsReport == true) Group.JOB else null
        }
    }

    private data class Candidate(val threshold: Float, val boost: Float)

    /** The recording set with [c] on every command and asset keyword (the others as the app has them). */
    private fun set(c: Candidate) = KeywordSet(
        PilotKeywordSets.RECORDING.name,
        (PilotKeywordSets.RECORDING.keywords + ASSETS.map { (id, type) -> VoiceCommandKeywords.asset(id, type)!! })
            .map { if (it.role == KeywordRole.COMMAND) it.copy(threshold = c.threshold, boost = c.boost) else it },
    )

    @Test fun `measure the voice commands and write their report`() {
        assumeTrue("KWS model missing in $modelDir: run apps/android/tools/fetch-models.sh", files.missing().isEmpty())
        assumeTrue("VAD model missing at $vadModel: run apps/android/tools/fetch-models.sh", vadModel.isFile)
        fun clips(dir: String, filter: (File) -> Boolean = { true }) =
            audioDir.resolve(dir).listFiles { f -> f.name.endsWith(".wav") && filter(f) }.orEmpty().sortedBy { it.name }
        val commandClips = clips("pos") { it.name.startsWith("${VoiceCommandKeywords.COMMAND}.") }
        val assetClips = clips("asset")
        val near = clips("cmdneg")
        assumeTrue("no command clips in $audioDir: run apps/android/tools/make-kws-fixtures.sh --commands-only (macOS)",
            commandClips.isNotEmpty() && assetClips.isNotEmpty() && near.isNotEmpty())
        try {
            SherpaJvmBackend(files).close()
        } catch (e: Throwable) {
            assumeTrue("sherpa-onnx host natives did not load: $e", false); return
        }
        // Keyword id -> its clips, and for assets the form too ("4417__pairs" -> asset.4417).
        val said = commandClips.groupBy { it.name.substringBefore("__") }.mapValues { (_, fs) -> fs.map { HostAudio.readWav(it) } } +
            assetClips.groupBy { "${VoiceCommandKeywords.ASSET}.${it.name.substringBefore("__").lowercase()}|${it.name.split("__")[1]}" }
                .mapValues { (_, fs) -> fs.map { HostAudio.readWav(it) } }
        set(Candidate(0.25f, 1.5f)).keywords.filter { it.role == KeywordRole.COMMAND }.forEach { k ->
            assertTrue(said.keys.any { it.substringBefore('|') == k.id }, "no clips for ${k.id}: re-run tools/make-kws-fixtures.sh --commands-only")
        }
        val speech = clips("neg").map { HostAudio.readWav(it) }
        val nearSpeech = near.map { HostAudio.readWav(it) }
        val cabRef = WakePhraseEvalTest.cabNoise(30.0, java.util.Random(85))
        val cabAlone = scaled(loop(cabRef, (CAB_SECONDS * KWS_SAMPLE_RATE).toInt()), 3_000.0)

        val candidates = THRESHOLDS.flatMap { t -> BOOSTS.map { b -> Candidate(t, b) } }
        val pool = Executors.newFixedThreadPool(minOf(6, Runtime.getRuntime().availableProcessors()))
        val results = try {
            candidates.map { c -> pool.submit<JsonObject> { measure(c, said, speech, nearSpeech, cabRef, cabAlone) } }.map { it.get() }
        } finally { pool.shutdown() }

        val picks = Group.entries.associateWith { g ->
            val rows = results.map { it to (it["groups"] as JsonObject)[g.name.lowercase()] as JsonObject }
            val gated = g == Group.JOB || g == Group.ALERT
            fun near(r: JsonObject) = if (gated) num(r, "near_command_false_accepts") else 0.0
            rows.maxWith(
                compareBy<Pair<JsonObject, JsonObject>> { -(num(it.second, "false_accepts") - near(it.second) + num(it.second, "wrong_fires")) }
                    .thenBy { num(it.second, "worst_hit_rate") }
                    .thenBy { num(it.second, "mean_hit_rate") }.thenBy { -near(it.second) }
                    .thenBy { num(it.first, "threshold") }.thenBy { -num(it.first, "boost") },
            ).let { (all, _) -> Candidate(num(all, "threshold").toFloat(), num(all, "boost").toFloat()) }
        }
        val report = buildJsonObject {
            put("ticket", "T8.5")
            put("engine", SherpaKwsEngine.ENGINE_ID)
            put("model_id", files.modelId)
            put("gate", "Silero VAD gate, GatedSpotter defaults (what the app runs)")
            putJsonObject("audio") {
                put("source", "macOS `say` (12 voices) via apps/android/tools/make-kws-fixtures.sh --commands-only: synthetic, not scouters")
                put("command_clips", commandClips.size)
                put("asset_clips", assetClips.size)
                put("assets_listening", JsonArray(ASSETS.map { (id, type) -> JsonPrimitive("$type $id") }))
                put("near_command_clips", nearSpeech.size)
                put("near_command_lines", "evals/wakeword/neg_command_lines.txt")
                put("speech_clips", speech.size)
                put("cab_noise", "WakePhraseEvalTest.cabNoise under every clip and gap at 10 dB SNR against the clips' speech; ${CAB_SECONDS.toInt()} s alone for false accepts")
            }
            put("pick_rule", "per group: the fewest false accepts and wrong fires, then the highest worst-keyword hit rate (clean and cab), then the mean, then the higher threshold, then the lower boost; for job commands and alerts, which act only right after the wake phrase, fires on the near-command lines (which say the alert words outright) rank after the hit rates instead")
            put("notes", JsonArray(listOf(
                "Commands are said alone here; in the app they follow \"okay Rscribe\" and the recording set is activated from the end of the wake phrase (GatedSpotter.activate rehear).",
                "ETR clips say \"E T R ...\"; \"E T A\" spellings listen too but are not measured.",
                "Assets listen only for the register assets near the scouter (CaptureSdk), so five near-alike ids is a hard case, not the usual one.",
            ).map(::JsonPrimitive)))
            putJsonObject("pick") {
                picks.forEach { (g, c) -> putJsonObject(g.name.lowercase()) { put("threshold", round3(c.threshold.toDouble())); put("boost", round3(c.boost.toDouble())) } }
            }
            put("candidates", JsonArray(results))
        }
        reportFile.parentFile.mkdirs()
        reportFile.writeText(KJson { prettyPrint = true }.encodeToString(JsonObject.serializer(), report) + "\n")

        fun app(threshold: Float, boost: Float) = Candidate(round3(threshold.toDouble()).toFloat(), round3(boost.toDouble()).toFloat())
        assertEquals(picks.getValue(Group.JOB), app(VoiceCommandKeywords.JOB_THRESHOLD, VoiceCommandKeywords.JOB_BOOST), "job commands are not the report's pick")
        assertEquals(picks.getValue(Group.ALERT), app(VoiceCommandKeywords.ALERT_THRESHOLD, VoiceCommandKeywords.ALERT_BOOST), "alerts are not the report's pick")
        assertEquals(picks.getValue(Group.PHOTO), app(VoiceCommandKeywords.THRESHOLD, VoiceCommandKeywords.BOOST), "take photo is not the report's pick")
        assertEquals(picks.getValue(Group.ASSET), app(VoiceCommandKeywords.ASSET_THRESHOLD, VoiceCommandKeywords.ASSET_BOOST), "assets are not the report's pick")
    }

    private fun measure(
        c: Candidate, said: Map<String, List<ShortArray>>, speech: List<ShortArray>, near: List<ShortArray>,
        cabRef: ShortArray, cabAlone: ShortArray,
    ): JsonObject {
        val set = set(c)
        val spotter = GatedSpotter(
            SherpaKwsEngine(SherpaJvmBackend(files), files.modelId).also { it.prepare(listOf(set)) },
            SileroVad(SherpaJvmVadBackend(vadModel)),
            GateConfig(),
        )
        val byId = set.keywords.associateBy { it.id }
        val hitRates = HashMap<Group, MutableList<Double>>()
        val wrong = HashMap<Group, Int>()
        val fa = HashMap<Group, Int>()
        val faNear = HashMap<Group, Int>()
        try {
            val keywords = buildJsonArray {
                said.toSortedMap().forEach { (key, clips) ->
                    val id = key.substringBefore('|')
                    val g = group(byId.getValue(id))!!
                    val speechRms = clips.map { rms(it, HostAudio.speechBounds(it)) }.average()
                    val rates = linkedMapOf<String, Double>()
                    val wrongIds = sortedSetOf<String>()
                    for ((cond, snr) in listOf("clean" to null, "cab_10db" to 10.0)) {
                        val bed: ((Int) -> ShortArray)? = snr?.let { db -> { n: Int -> scaled(loop(cabRef, n), speechRms / 10.0.pow(db / 20)) } }
                        val run = Replay.run(spotter, set, clips, java.util.Random(key.hashCode().toLong()), 0.6, 4.0, bed)
                        rates[cond] = run.utterances.count { u ->
                            run.detections.any { d -> d.keyword.id == id && d.endFrame.value in u.speechStart..(u.speechEnd + KWS_SAMPLE_RATE) }
                        }.toDouble() / clips.size
                        // A wrong fire counts against the group of the keyword that fired.
                        run.detections.filter { it.keyword.id != id && it.keyword.role == KeywordRole.COMMAND }.forEach { d ->
                            wrongIds += d.keyword.id
                            wrong.merge(group(d.keyword)!!, 1, Int::plus)
                        }
                    }
                    hitRates.getOrPut(g) { ArrayList() } += rates.values.min()
                    add(buildJsonObject {
                        put("keyword_id", id)
                        key.substringAfter('|', "").takeIf { it.isNotEmpty() }?.let { put("form", it) }
                        put("group", g.name.lowercase())
                        put("utterances", clips.size)
                        putJsonObject("hit_rate") { rates.forEach { (c, r) -> put(c, round3(r)) } }
                        put("heard_instead", JsonArray(wrongIds.map(::JsonPrimitive)))
                    })
                }
            }
            val falseAccepts = buildJsonObject {
                for ((name, clips, lo, hi) in listOf(
                    Quad("near_command", near, 0.3, 3.0), Quad("speech", speech, 0.3, 3.0), Quad("cab_noise", listOf(cabAlone), 0.0, 0.0),
                )) {
                    val run = Replay.run(spotter, set, clips, java.util.Random(name.hashCode().toLong()), lo, hi)
                    val heard = run.detections.filter { it.keyword.role == KeywordRole.COMMAND }
                    heard.forEach { d ->
                        fa.merge(group(d.keyword)!!, 1, Int::plus)
                        if (name == "near_command") faNear.merge(group(d.keyword)!!, 1, Int::plus)
                    }
                    putJsonObject(name) {
                        put("seconds", round3(run.frames.toDouble() / KWS_SAMPLE_RATE))
                        put("false_accepts", heard.size)
                        put("heard", JsonArray(heard.map { JsonPrimitive(it.keyword.id) }))
                    }
                }
            }
            return buildJsonObject {
                put("threshold", round3(c.threshold.toDouble()))
                put("boost", round3(c.boost.toDouble()))
                putJsonObject("groups") {
                    Group.entries.forEach { g ->
                        val rates = hitRates[g].orEmpty()
                        putJsonObject(g.name.lowercase()) {
                            put("worst_hit_rate", round3(rates.minOrNull() ?: 0.0))
                            put("mean_hit_rate", round3(if (rates.isEmpty()) 0.0 else rates.average()))
                            put("wrong_fires", wrong[g] ?: 0)
                            put("false_accepts", fa[g] ?: 0)
                            put("near_command_false_accepts", faNear[g] ?: 0)
                        }
                    }
                }
                put("false_accepts", falseAccepts)
                put("keywords", keywords)
            }
        } finally {
            spotter.close()
        }
    }

    private data class Quad(val name: String, val clips: List<ShortArray>, val lo: Double, val hi: Double)

    companion object {
        private const val CAB_SECONDS = 180.0
        private val THRESHOLDS = listOf(0.15f, 0.2f, 0.25f, 0.3f, 0.35f)
        /** sherpa's keywordsScore: how much the phrase's path is favoured in the decoder (its default is 1.5). */
        private val BOOSTS = listOf(1.5f, 2.0f, 2.5f, 3.0f, 4.0f)

        /** The register assets listening during the run: three near-alike poles, a prefixed pole, a transformer. */
        private val ASSETS = listOf("4417" to "pole", "4418" to "pole", "4471" to "pole", "P1001" to "pole", "TX404" to "transformer")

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
    }
}
