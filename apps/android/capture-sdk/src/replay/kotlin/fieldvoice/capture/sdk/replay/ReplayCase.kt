package fieldvoice.capture.sdk.replay

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File

/**
 * One 08 §9.2 fixture replay case, `evals/android-replay/<case>/`:
 *
 * - `script.yaml`: the voices to run it with, the audio (a field recording `audio.wav`, or composed from
 *   keyword and speech clips over a noise floor), and timed injections (call, route change, zero run,
 *   silenced client, read error, buttons).
 * - `expect.yaml`: the Sessions it must produce and what the shift must do.
 *
 * Times are seconds into the case audio, or a label's point plus an offset: `wake.onset+0.2`.
 * The same files run on the JVM and on a device (T3.7); see `evals/android-replay/README.md`.
 */
class ReplayCase(val name: String, val script: ReplayScript, val expect: ReplayExpect) {
    companion object {
        fun load(dir: File): ReplayCase {
            var script = ReplayScript.parse(yaml(File(dir, "script.yaml")))
            File(dir, "audio.wav").takeIf { it.isFile }?.let { script = script.copy(recording = it) }
            // The read-back lines rendered for every case (tools/make-kws-fixtures.sh reads the same file).
            if (script.tts != null) script = script.copy(ttsLines = File(dir.parentFile, TTS_LINES).readLines().filter { it.isNotBlank() && !it.startsWith("#") })
            return ReplayCase(dir.name, script, ReplayExpect.parse(yaml(File(dir, "expect.yaml"))))
        }

        const val TTS_LINES = "tts_lines.txt"

        /** Every case directory under [root] (one holding a `script.yaml`), by name. */
        fun all(root: File): List<ReplayCase> =
            root.listFiles { f -> File(f, "script.yaml").isFile }.orEmpty().sortedBy { it.name }.map(::load)

        @Suppress("UNCHECKED_CAST")
        private fun yaml(f: File): Map<String, Any?> {
            require(f.isFile) { "missing $f" }
            return Yaml(SafeConstructor(LoaderOptions())).load<Any?>(f.readText()) as? Map<String, Any?> ?: emptyMap()
        }
    }

    override fun toString() = name
}

/** A label's point: where the segment starts, its first and last voiced sample, where it ends. */
enum class Point { START, ONSET, OFFSET, END }

/** A time in the case audio: `label.point ± offset`, or plain seconds when [label] is null. */
data class TimeRef(val label: String?, val point: Point, val offsetS: Double) {
    override fun toString() = (label?.let { "$it.${point.name.lowercase()}" } ?: "") +
        if (label == null) "$offsetS" else if (offsetS != 0.0) "%+.3f".format(offsetS) else ""

    companion object {
        private val RE = Regex("""^\s*([a-z][a-z0-9_]*)(?:\.(start|onset|offset|end))?\s*(?:([+-])\s*([0-9]+(?:\.[0-9]+)?))?\s*$""")

        fun parse(v: Any?): TimeRef = when (v) {
            is Number -> TimeRef(null, Point.START, v.toDouble())
            is String -> v.trim().toDoubleOrNull()?.let { TimeRef(null, Point.START, it) } ?: run {
                val m = RE.matchEntire(v) ?: error("bad time '$v' (seconds, or label[.start|.onset|.offset|.end][+-seconds])")
                val (label, point, sign, n) = m.destructured
                TimeRef(label, if (point.isEmpty()) Point.START else Point.valueOf(point.uppercase()),
                    if (n.isEmpty()) 0.0 else n.toDouble() * (if (sign == "-") -1 else 1))
            }
            else -> error("bad time '$v'")
        }
    }
}

/** A closed window `from .. to` (or `{at: t, tol: s}`). */
data class Window(val from: TimeRef, val to: TimeRef) {
    override fun toString() = "$from .. $to"

    companion object {
        fun parse(v: Any?): Window = when (v) {
            is Map<*, *> -> {
                val at = TimeRef.parse(v["at"]); val tol = (v["tol"] as? Number)?.toDouble() ?: error("window $v needs tol")
                Window(at.copy(offsetS = at.offsetS - tol), at.copy(offsetS = at.offsetS + tol))
            }
            is String -> v.split("..").let { require(it.size == 2) { "bad window '$v' (a .. b)" }; Window(TimeRef.parse(it[0]), TimeRef.parse(it[1])) }
            else -> error("bad window '$v'")
        }
    }
}

sealed interface Segment {
    val label: String?

    /** Floor only (the noise floor and any cab noise still play). */
    data class Quiet(val seconds: Double, override val label: String?) : Segment

    /** A keyword clip: `evals/wakeword/audio/pos/<keywordId>__<voice>.wav`; [trim] cuts the TTS lead-in and tail. */
    data class Say(val keywordId: String, override val label: String?, val gainDb: Double, val trim: Boolean) : Segment

    /** Field speech with no keyword (`evals/wakeword/audio/neg/<NN>__<voice>.wav`). */
    data class Talk(val line: Int, override val label: String?, val gainDb: Double, val trim: Boolean) : Segment

    /** A zero-length label. */
    data class Mark(override val label: String) : Segment
}

sealed interface Inject {
    data class Call(val from: TimeRef, val to: TimeRef) : Inject
    data class ZeroRun(val from: TimeRef, val to: TimeRef) : Inject
    data class ClientSilenced(val from: TimeRef, val to: TimeRef, val otherApp: Boolean) : Inject
    data class Route(val at: TimeRef, val to: String, val reason: String) : Inject
    data class ReadError(val at: TimeRef, val lostMs: Int) : Inject
    /** `record`, `hazard`, `mark_urgent`, `stop` or `stop_shift`, as the app's buttons. */
    data class Button(val at: TimeRef, val action: String) : Inject
}

/** A fetched report reaching the review queue at [at] (T4.4): `schemas/fixtures/review-bundle/<fixture>.json`. */
data class ReviewInject(val at: TimeRef, val fixture: String, val urgent: Boolean = false)

/**
 * The phone's read-back voice (T4.4): each line it says is a clip `tts/<key>__<voice>.wav`
 * ([ClipSource.ttsKey]), mixed into the mic track at [gainDb] while it plays (the loudspeaker reaching the mic).
 */
data class TtsSpec(val voice: String, val gainDb: Double)

data class ReplayScript(
    val description: String,
    val voices: List<String>,
    val audio: List<Segment>,
    /** Gaussian floor under everything, in LSB (a quiet room's mic floor). */
    val floorSigma: Double,
    /** Synthetic truck-cab noise at this SNR against the voiced segments, if set. */
    val cabSnrDb: Double?,
    /** The mic route at the shift start: `builtin` or `bt_sco`. */
    val route: String,
    val inject: List<Inject>,
    /** A ticket this case waits for (e.g. TTS read-back, T4.4): defined, reported as skipped. */
    val pending: String?,
    /** A field recording to play instead of composing [audio]. */
    val recording: File? = null,
    val seed: Long,
    /** Reports queued for voice review, and the voice that reads them back (T4.4). */
    val review: List<ReviewInject> = emptyList(),
    val tts: TtsSpec? = null,
    /** Every line the read-back may say (`evals/android-replay/tts_lines.txt`), each a clip in the [tts] voice. */
    val ttsLines: List<String> = emptyList(),
) {
    companion object {
        fun parse(y: Map<String, Any?>): ReplayScript {
            val noise = y["noise"] as? Map<*, *> ?: emptyMap<String, Any?>()
            return ReplayScript(
                description = y["description"]?.toString().orEmpty(),
                voices = (y["voices"] as? List<*>)?.map { it.toString() } ?: error("script: voices missing"),
                audio = (y["audio"] as? List<*>).orEmpty().map { segment(it as Map<*, *>) },
                floorSigma = (noise["floor"] as? Number)?.toDouble() ?: 30.0,
                cabSnrDb = ((noise["cab"] as? Map<*, *>)?.get("snr_db") as? Number)?.toDouble(),
                route = y["route"]?.toString() ?: "builtin",
                inject = (y["inject"] as? List<*>).orEmpty().map { inject(it as Map<*, *>) },
                pending = y["pending"]?.toString(),
                seed = (y["seed"] as? Number)?.toLong() ?: 37,
                review = (y["review"] as? List<*>).orEmpty().map { r ->
                    val m = r as Map<*, *>
                    ReviewInject(TimeRef.parse(m["at"] ?: error("review needs at")), m["fixture"]?.toString() ?: error("review needs fixture"), m["urgent"] as? Boolean ?: false)
                },
                tts = (y["tts"] as? Map<*, *>)?.let { TtsSpec(it["voice"]?.toString() ?: error("tts needs voice"), (it["gain_db"] as? Number)?.toDouble() ?: 0.0) },
            ).also { require(it.review.isEmpty() || it.tts != null) { "review needs tts: {voice}" } }
        }

        private fun segment(m: Map<*, *>): Segment {
            val label = m["as"]?.toString()
            val gain = (m["gain_db"] as? Number)?.toDouble() ?: 0.0
            val trim = m["trim"] as? Boolean ?: false
            return when {
                "quiet" in m -> Segment.Quiet((m["quiet"] as Number).toDouble(), label)
                "say" in m -> Segment.Say(m["say"].toString(), label, gain, trim)
                "talk" in m -> Segment.Talk((m["talk"] as Number).toInt(), label, gain, trim)
                "mark" in m -> Segment.Mark(m["mark"].toString())
                else -> error("audio: unknown segment $m")
            }
        }

        private fun span(v: Any?): Pair<TimeRef, TimeRef> {
            val l = v as? List<*> ?: error("expected [from, to], got $v")
            require(l.size == 2) { "expected [from, to], got $v" }
            return TimeRef.parse(l[0]) to TimeRef.parse(l[1])
        }

        private fun inject(m: Map<*, *>): Inject = when {
            "call" in m -> span(m["call"]).let { (a, b) -> Inject.Call(a, b) }
            "zero_run" in m -> span(m["zero_run"]).let { (a, b) -> Inject.ZeroRun(a, b) }
            "client_silenced" in m -> span(m["client_silenced"]).let { (a, b) -> Inject.ClientSilenced(a, b, m["other_app"] as? Boolean ?: true) }
            "route" in m -> Inject.Route(TimeRef.parse(m["route"]), m["to"]?.toString() ?: "builtin", m["reason"]?.toString() ?: "routing_callback")
            "read_error" in m -> Inject.ReadError(TimeRef.parse(m["read_error"]), (m["lost_ms"] as? Number)?.toInt() ?: 0)
            "button" in m -> Inject.Button(TimeRef.parse(m["at"] ?: error("button needs at")), m["button"].toString())
            else -> error("inject: unknown $m")
        }
    }
}

/** What one Session must look like. Absent fields aren't checked. */
data class SessionExpect(
    val trigger: String?,
    val start: Window?,
    val endReason: String?,
    val end: Window?,
    val chunks: IntRange?,
    val epochs: Set<Int>?,
    /** Session log event counts by wire type (`end_rejected: 1`). */
    val events: Map<String, Int>,
    val urgent: Boolean?,
)

data class ReplayExpect(
    /** Exactly these Sessions, in start order. */
    val sessions: List<SessionExpect>,
    /** State when the audio has played: `idle`, `recording`, `closing`, `paused`, ... */
    val finalState: String?,
    /** Shift log `state` transitions' `to`, in order, up to the end of the audio (then the test stops the shift). */
    val states: List<String>?,
    /** Pause reasons entered, in order (`phone_call`, `mic_blocked`, `mic_in_use`). */
    val pauses: List<String>?,
    /** Wake events logged with `ignored` (refractory, blocked). */
    val wakesIgnored: Int?,
    /** Earcons by kind (`knock`): a count, or one window per earcon. */
    val earcons: Map<String, List<Window?>>,
    /** Speak keys that must be said / must not be. */
    val said: List<String>,
    val notSaid: List<String>,
    val review: ReviewExpect? = null,
) {
    companion object {
        fun parse(y: Map<String, Any?>): ReplayExpect {
            val shift = y["shift"] as? Map<*, *> ?: emptyMap<String, Any?>()
            return ReplayExpect(
                sessions = (y["sessions"] as? List<*>).orEmpty().map { session(it as Map<*, *>) },
                finalState = shift["final"]?.toString(),
                states = (shift["states"] as? List<*>)?.map { it.toString() },
                pauses = (shift["pauses"] as? List<*>)?.map { it.toString() },
                wakesIgnored = (shift["wakes_ignored"] as? Number)?.toInt(),
                earcons = (shift["earcons"] as? Map<*, *>).orEmpty().entries.associate { (k, v) ->
                    k.toString() to when (v) {
                        is Number -> List(v.toInt()) { null }
                        is List<*> -> v.map { Window.parse(it) }
                        else -> error("earcons.$k: a count or a list of windows")
                    }
                },
                said = (shift["said"] as? List<*>).orEmpty().map { it.toString() },
                notSaid = (shift["not_said"] as? List<*>).orEmpty().map { it.toString() },
                review = (y["review"] as? Map<*, *>)?.let { r ->
                    ReviewExpect(
                        revisions = (r["revisions"] as? List<*>)?.map { it.toString() },
                        deferred = (r["deferred"] as? List<*>)?.map { it.toString() },
                        cut = r["cut"]?.let { if (it == false) null else Window.parse(it) },
                        notCut = r["cut"] == false,
                        lines = (r["lines"] as? List<*>)?.map { it.toString() },
                        commands = (r["commands"] as? List<*>)?.map { it.toString() },
                    )
                },
            )
        }

        private fun session(m: Map<*, *>) = SessionExpect(
            trigger = m["trigger"]?.toString(),
            start = m["start"]?.let { Window.parse(it) },
            endReason = m["end_reason"]?.toString(),
            end = m["end"]?.let { Window.parse(it) },
            chunks = when (val c = m["chunks"]) {
                null -> null
                is Number -> c.toInt()..c.toInt()
                is Map<*, *> -> ((c["min"] as? Number)?.toInt() ?: 0)..((c["max"] as? Number)?.toInt() ?: Int.MAX_VALUE)
                else -> error("chunks: a number or {min, max}")
            },
            epochs = (m["epochs"] as? List<*>)?.map { (it as Number).toInt() }?.toSet(),
            events = (m["events"] as? Map<*, *>).orEmpty().entries.associate { (k, v) -> k.toString() to (v as Number).toInt() },
            urgent = m["urgent"] as? Boolean,
        )
    }
}

/**
 * What the voice review must do (T4.4). [revisions]: kinds submitted, in order (`confirm`,
 * `confirm+escalate`, `discard`, …). [deferred]: `screen` / `voice_again` per deferral, in order.
 * [cut]: the read-back was cut (barge-in) inside this window; `cut: false` means it never was.
 * [lines]: what the phone said, in order, each matched as a prefix. [commands]: review commands taken.
 */
data class ReviewExpect(
    val revisions: List<String>?,
    val deferred: List<String>?,
    val cut: Window?,
    val notCut: Boolean,
    val lines: List<String>?,
    val commands: List<String>?,
)
