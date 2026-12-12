package fieldvoice.capture.sdk.replay

import fieldvoice.capture.sdk.kws.KeywordListener
import fieldvoice.capture.sdk.runtime.CaptureController
import fieldvoice.capture.sdk.runtime.CaptureHost
import fieldvoice.capture.sdk.runtime.CaptureIdentity
import fieldvoice.capture.sdk.runtime.SignalSource
import fieldvoice.capture.sdk.runtime.TrailControl
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.MicRoute
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.Injection
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.RouteReason
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.SessionFileStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.random.Random

/** What happened to one Session, with frames mapped back to case-audio time (epoch frames restart at 0). */
data class SessionOutcome(
    val id: String,
    val trigger: String,
    val startFrame: Long,
    val endReason: String?,
    val endFrame: Long?,
    val chunks: Int,
    val epochs: Set<Int>,
    val events: Map<String, Int>,
    val urgent: Boolean,
    val sealed: String,
)

/** A keyword the listener heard, in case-audio frames. */
data class WakeOutcome(val keywordId: String, val endFrame: Long, val ignored: String?)

data class ReplayOutcome(
    val case: String,
    val voice: String,
    val audio: ComposedAudio,
    val sessions: List<SessionOutcome>,
    val finalState: String,
    val states: List<String>,
    val pauses: List<String>,
    val wakes: List<WakeOutcome>,
    /** Earcon kind → case-audio frames where each played. */
    val earcons: Map<String, List<Long>>,
    val said: List<String>,
)

/**
 * Plays one [ReplayCase] for one voice through the real capture pipeline: [FixtureAudioCapture] into
 * the real ring, the given [KeywordListener] (the real sherpa-onnx KWS and Silero VAD: host natives on
 * the JVM, the AAR on a device), [CaptureController], [CaptureReducer], chunk writer and sealer. Time
 * is virtual: 200 ms of audio, then a heartbeat, as `MarkerRig` does. When the audio has played, the
 * state is recorded and the shift is stopped (which seals an open Session with `shift_stop`).
 */
class ReplayRunner(
    private val root: File,
    private val listener: () -> KeywordListener,
    private val engines: SessionManifest.Engines,
    private val params: CaptureParams = CaptureParams(vad = true),
) {
    fun run(case: ReplayCase, voice: String, clips: ClipSource): ReplayOutcome {
        val audio = ReplayAudio.compose(case.script, voice, clips)
        val clock = VirtualClock(monoNs = 9_000_000_000_000, boot = 1)
        val script = case.script.inject.mapNotNull { injection(it, audio) }
        val fixture = FixtureAudioCapture(clock, audio.pcm, script, route = route(case.script.route))
        val dir = File(root, "${case.name}/$voice").also { it.deleteRecursively(); it.mkdirs() }
        val store = SessionFileStore(dir, PlaintextFileCipher)
        val sealed = LinkedHashMap<SessionId, SealResult>()
        val earcons = LinkedHashMap<String, MutableList<Long>>()
        val said = ArrayList<String>()

        fun now(): Long = fixture.position.toLong()
        val host = object : CaptureHost {
            override fun publish(model: CaptureModel) {}
            override fun wakeLock(on: Boolean, timeoutMs: Long) {}
            override fun stopService() {}
            override fun cue(effect: Effect) {
                when (effect) {
                    is Effect.Earcon -> earcons.getOrPut(effect.kind.name.lowercase()) { ArrayList() } += now()
                    is Effect.Speak -> said += effect.key
                    else -> {}
                }
            }
        }
        var drained = 0
        val c = CaptureController(
            capture = fixture,
            signals = SignalSource { fixture.signalLog.let { l -> l.subList(drained, l.size).toList().also { drained = l.size } } },
            clock = clock,
            reducer = CaptureReducer(params, UlidGenerator(clock, Random(case.script.seed))),
            store = store, cipher = PlaintextFileCipher, trail = NoTrail, host = host,
            identity = identity(engines),
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Denver" },
            onSealed = { id, r -> sealed[id] = r },
            listener = listener(),
        )

        val buttons = case.script.inject.filterIsInstance<Inject.Button>().map { audio.frame(it.at) to it.action }.sortedBy { it.first }
        var nextButton = 0
        val seen = LinkedHashSet<SessionId>()
        val pauses = ArrayList<String>()
        var lastState: CaptureState? = null
        fun sample() {
            val s = c.model.value.state
            if (s is CaptureState.Recording) seen += s.session
            if (s is CaptureState.Paused && lastState !is CaptureState.Paused) pauses += s.reason.wire
            lastState = s
        }

        c.startShift(Trigger.APP_BUTTON)
        sample()
        var idle = 0
        while (!fixture.isAtEnd && idle < MAX_IDLE_STEPS) {
            while (nextButton < buttons.size && buttons[nextButton].first <= now()) press(c, buttons[nextButton++].second)
            val before = now()
            fixture.runFor(STEP_MS)
            if (now() == before) { clock.advance(STEP_MS * 1_000_000L); idle++ } // the recorder is stopped (a user pause)
            c.tick()
            sample()
        }
        val finalState = stateName(c.model.value.state)
        val statesBeforeStop = shiftStates(store)
        c.stopShift(Trigger.APP_BUTTON)
        sample()

        val sessions = (seen + sealed.keys).distinct().map { id -> session(id, store, sealed[id], fixture) }.sortedBy { it.startFrame }
        val wakes = shiftLines(store).filter { it["type"]?.jsonPrimitive?.content == "wake" }.map { w ->
            val epoch = w["epoch"]!!.jsonPrimitive.content.toInt()
            WakeOutcome(
                w["keyword_id"]!!.jsonPrimitive.content,
                (fixture.epochStarts[epoch] ?: 0) + w["end_frame"]!!.jsonPrimitive.content.toLong(),
                w["ignored"]?.jsonPrimitive?.content,
            )
        }
        return ReplayOutcome(case.name, voice, audio, sessions, finalState, statesBeforeStop, pauses, wakes, earcons, said)
    }

    private fun press(c: CaptureController, action: String) = when (action) {
        "record" -> c.recordNow(Trigger.APP_BUTTON)
        "hazard" -> c.recordNow(Trigger.APP_BUTTON, urgent = true)
        "mark_urgent" -> c.markUrgent()
        "stop" -> c.stopRecording(Trigger.APP_BUTTON)
        "stop_shift" -> c.stopShift(Trigger.APP_BUTTON)
        else -> error("unknown button '$action'")
    }

    private fun session(id: SessionId, store: SessionFileStore, result: SealResult?, fixture: FixtureAudioCapture): SessionOutcome {
        val events = runCatching { store.readEvents(id).map { it.body } }.getOrDefault(emptyList())
        fun media(epoch: Int, frame: Long) = (fixture.epochStarts[epoch] ?: 0) + frame
        val start = events.filterIsInstance<EventBody.SessionStart>().firstOrNull()
        val end = events.filterIsInstance<EventBody.End>().lastOrNull()
        val m = (result as? SealResult.Sealed)?.manifest
        return SessionOutcome(
            id = id.value,
            trigger = (m?.start?.trigger ?: start?.trigger)?.name?.lowercase() ?: "?",
            startFrame = m?.start?.let { media(it.epoch, it.frame) } ?: start?.let { media(it.epoch, it.startFrame) } ?: -1,
            endReason = (m?.end?.reason ?: end?.reason)?.name?.lowercase(),
            endFrame = m?.end?.let { media(it.epoch, it.frame) } ?: end?.let { media(it.epoch, it.endFrame) },
            chunks = m?.audio?.chunks?.size ?: 0,
            epochs = m?.audio?.chunks?.map { it.epoch }?.toSet().orEmpty(),
            events = events.groupingBy { it.wireType }.eachCount(),
            urgent = m?.urgentHint == true,
            sealed = when (result) {
                is SealResult.Sealed -> "sealed"
                SealResult.Cancelled -> "cancelled"
                SealResult.NoAudio -> "no_audio"
                is SealResult.Unrecoverable -> "unrecoverable: ${result.reason}"
                null -> "not sealed"
            },
        )
    }

    private fun shiftLines(store: SessionFileStore): List<JsonObject> =
        store.shiftsDir.listFiles().orEmpty().sortedBy { it.name }.flatMap { it.readLines() }.filter { it.isNotBlank() }
            .map { JSON.parseToJsonElement(it).jsonObject }

    private fun shiftStates(store: SessionFileStore): List<String> =
        shiftLines(store).filter { it["type"]?.jsonPrimitive?.content == "state" }.map { it["to"]!!.jsonPrimitive.content }

    private fun injection(i: Inject, a: ComposedAudio): Injection? = when (i) {
        is Inject.Call -> Injection.Call(a.ms(i.from), a.ms(i.to))
        is Inject.ZeroRun -> Injection.ZeroRun(a.ms(i.from), a.ms(i.to))
        is Inject.ClientSilenced -> Injection.ClientSilenced(a.ms(i.from), a.ms(i.to), i.otherApp)
        is Inject.Route -> Injection.RouteChanged(a.ms(i.at), route(i.to), RouteReason.valueOf(i.reason.uppercase()))
        is Inject.ReadError -> Injection.ReadError(a.ms(i.at), lostMs = i.lostMs)
        is Inject.Button -> null
    }

    private fun route(name: String): MicRoute = when (name) {
        "builtin" -> MicRoute.BuiltIn
        "bt_sco" -> MicRoute.BluetoothSco(null, "replay earbuds")
        else -> error("unknown route '$name' (builtin, bt_sco)")
    }

    private object NoTrail : TrailControl {
        override val trail = LocationTrail()
        override val permission = "none"
        override fun start(mode: LocationMode) = false
        override fun setMode(mode: LocationMode) {}
        override fun stop() {}
    }

    companion object {
        const val STEP_MS = 200
        private const val MAX_IDLE_STEPS = 3_000
        private val JSON = Json { ignoreUnknownKeys = true }

        fun stateName(s: CaptureState): String = s::class.simpleName!!.lowercase()

        fun identity(engines: SessionManifest.Engines) = CaptureIdentity(
            tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
            app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
            device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "replay", "replay", 36, 4096),
            userId = CaptureIdentity.UNENROLLED_USER,
            privacy = PrivacyDefaults.placeholder(),
            locale = "en-US",
            engines = engines,
        )
    }
}
