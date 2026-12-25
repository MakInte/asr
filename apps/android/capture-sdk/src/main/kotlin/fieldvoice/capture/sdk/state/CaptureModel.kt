package fieldvoice.capture.sdk.state

import fieldvoice.core.audio.PreRoll
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.ClockChangeKind
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.ThermalStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.wakeword.api.Detection

/*
 * The capture state machine's data (08 §2.1), T2.1 edition. The reducer is [CaptureReducer]; the
 * transition table (08 §2.4) is kept as data in the tests (`transitions.csv`).
 *
 * Differences from 08 §2.1, all deliberate:
 * - It lives in capture-sdk, not core-model: it needs `wakeword-api`'s `Detection` and core-audio's
 *   `PreRoll` cap, and core-model depends on neither (08 §1.1).
 * - `OpenShift`/`CloseShift` effects open and close the shift log (T1.6/T1.7); 08 left that implicit.
 * - `CloseSession` writes the `end` event itself (the runner knows the last durable frame), so the
 *   reducer emits no `Log(end)`.
 * - `ShiftCtx` tracks the audio epoch and whether the recorder is on; `Env.zeroSince` replaces 08's
 *   `zeroRunMs` (ZeroRun is reported at its start and end only, so the run length is `now − zeroSince`).
 */

data class CaptureModel(
    val state: CaptureState = CaptureState.Off,
    val env: Env = Env(),
    val shift: ShiftCtx? = null,
)

/**
 * [epoch]: the audio epoch the recorder is in (from `AudioStarted`); [audioOn]: the recorder should be
 * running (the last StartAudio/StopAudio emitted). [hoursEnded]: shift hours ended while a report was
 * open; the shift stops on the next return to Idle (row 42).
 */
data class ShiftCtx(
    val id: ShiftId,
    val startedAt: MonoNanos,
    val epoch: Int? = null,
    val audioOn: Boolean = false,
    val hoursEnded: Boolean = false,
)

/** The latest environment facts; updated by environment events in **any** state. Guards read them. */
data class Env(
    val inCall: Boolean = false,
    val clientSilenced: Boolean = false,
    val silencedSince: MonoNanos? = null,
    /** The silencing began while no other app recorded: the system mic toggle (E2), not another app. */
    val silencedBySystem: Boolean = false,
    /** Start of the current exact-zero run, if one is going on. */
    val zeroSince: MonoNanos? = null,
    val speaking: Boolean = false,
    val lastSpeechEndAt: MonoNanos? = null,
    val batteryPct: Int = 100,
    val charging: Boolean = false,
    val powerSave: Boolean = false,
    val freeBytes: Long = Long.MAX_VALUE,
    val thermal: ThermalStatus = ThermalStatus.NONE,
    val online: Boolean = true,
    val airplane: Boolean = false,
    val micGranted: Boolean = true,
    val locationGranted: Boolean = true,
    val route: String = "builtin",
    val ttsBusy: Boolean = false,
    val audioErrors: Int = 0,
    /**
     * Rscribe T7.7: when the scouter opened the camera during a report; null when it is closed. Looking
     * through the camera is quiet, so it holds the silence timeout (for at most `cameraHoldMaxMs`).
     */
    val cameraSince: MonoNanos? = null,
) {
    /** Environment facts first, in any state (08 §2.3). */
    fun apply(e: CaptureEvent): Env = when (e) {
        is CaptureEvent.CallState -> copy(inCall = e.inCall)
        is CaptureEvent.ClientSilenced -> copy(
            clientSilenced = e.silenced,
            silencedSince = if (e.silenced) silencedSince ?: e.at else null,
            silencedBySystem = e.silenced && (if (silencedSince != null) silencedBySystem else !e.otherApp),
        )
        is CaptureEvent.ZeroRun ->
            copy(zeroSince = if (e.ended) null else zeroSince ?: (e.at - e.ms * MonoNanos.PER_MS))
        is CaptureEvent.VadSpeechStart -> copy(speaking = true)
        is CaptureEvent.VadSpeechEnd -> copy(speaking = false, lastSpeechEndAt = e.at)
        is CaptureEvent.Battery -> copy(batteryPct = e.pct, charging = e.charging, powerSave = e.powerSave)
        is CaptureEvent.Storage -> copy(freeBytes = e.freeBytes)
        is CaptureEvent.ThermalChanged -> copy(thermal = e.status)
        is CaptureEvent.Connectivity -> copy(online = e.online, airplane = e.airplane)
        is CaptureEvent.PermissionChanged -> when (e.perm) {
            Permissions.RECORD_AUDIO -> copy(micGranted = e.granted)
            Permissions.FINE_LOCATION, Permissions.COARSE_LOCATION -> copy(locationGranted = e.granted)
            else -> this
        }
        is CaptureEvent.RouteChanged -> copy(route = e.to)
        is CaptureEvent.RouteReady -> copy(route = e.route)
        is CaptureEvent.TtsState -> copy(ttsBusy = e.busy)
        is CaptureEvent.CameraOpened -> copy(cameraSince = e.at)
        is CaptureEvent.CameraClosed -> copy(cameraSince = null)
        is CaptureEvent.AudioReadError -> copy(audioErrors = audioErrors + 1)
        else -> this
    }
}

object Permissions {
    const val RECORD_AUDIO = "android.permission.RECORD_AUDIO"
    const val FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
    const val COARSE_LOCATION = "android.permission.ACCESS_COARSE_LOCATION"
}

sealed interface CaptureState {
    /** Wire name in `state` events. */
    val wire: String

    data object Off : CaptureState { override val wire get() = "off" }

    /** Shift started; waiting for the foreground service and the recorder (5 s watchdog, row 6). */
    data class Starting(val source: Trigger, val since: MonoNanos) : CaptureState { override val wire get() = "starting" }

    /** "IdleListening": shift on, recorder running into the RAM ring only, nothing kept. */
    data class Idle(val since: MonoNanos, val refractoryUntil: MonoNanos? = null) : CaptureState {
        override val wire get() = "idle"
    }

    /**
     * A Session is open. [startFrame] is the trigger frame in the shift's current epoch; the runner
     * keeps [preRollMs] before it (clamped to `PreRoll.MAX_PRE_ROLL_MS`).
     */
    data class Recording(
        val session: SessionId,
        val trigger: Trigger,
        val startFrame: FramePos,
        val preRollMs: Int,
        val startedAt: MonoNanos,
        /** Starts at [startedAt]: the grace before the first speech. */
        val lastSpeechAt: MonoNanos,
        val maxDurationMs: Long,
        val phase: RecPhase = RecPhase.Active,
        val capWarned: Boolean = false,
        val urgentHint: Boolean = false,
        val routing: Routing = Routing.None,
    ) : CaptureState { override val wire get() = "recording" }

    /**
     * The "continue" window after an end phrase or a silence stop (08 §2.3 `close`). [endFrame] is in
     * epoch [endEpoch] (null: unknown, so frames can't be compared with a later detection's).
     */
    data class Closing(
        val rec: Recording,
        val reason: EndReason,
        val endFrame: FramePos,
        val continueUntil: MonoNanos,
        val endEpoch: Int? = null,
    ) : CaptureState { override val wire get() = "closing" }

    /** The Session is closed and sealing; back to Idle on `FinalizeDone` (rows 47–49). */
    data class Finalizing(
        val session: SessionId,
        val reason: EndReason,
        val refractoryUntil: MonoNanos,
    ) : CaptureState { override val wire get() = "finalizing" }

    /** [cut]: the report this pause sealed (a call, a pause while recording), told on resume after a call. */
    data class Paused(
        val reason: PauseReason,
        val since: MonoNanos,
        val resumeAt: MonoNanos? = null,
        val autoResume: Boolean,
        val cut: CutReport? = null,
    ) : CaptureState { override val wire get() = "paused" }

    /** Stop shift: waiting for [pendingSeals] (10 s watchdog, row 52). */
    data class Stopping(val reason: StopReason, val since: MonoNanos, val pendingSeals: Set<SessionId>) : CaptureState {
        override val wire get() = "stopping"
    }
}

/**
 * A report sealed because of the interruption. [saved] is the seal's outcome once `FinalizeDone`
 * arrives. During a call nothing can be said (invariant 4), so the outcome is said when it ends.
 */
data class CutReport(val session: SessionId, val saved: Boolean? = null)

sealed interface RecPhase {
    data object Active : RecPhase
    data class SilenceWarned(val at: MonoNanos) : RecPhase
    data class EndCandidate(val detectedAt: MonoNanos, val det: Detection) : RecPhase
}

sealed interface Routing {
    data object None : Routing
    data class Pending(val since: MonoNanos) : Routing
    data class Ready(val route: String) : Routing
    data object Failed : Routing
}

enum class StopReason(val wire: String) {
    USER("user"), SHIFT_HOURS("shift_hours"), PERMISSION_LOST("permission_lost"), FATAL("fatal"),
}

sealed interface PauseReason {
    val wire: String

    /** [resumeAt] null: until the user resumes. */
    data class User(val resumeAt: MonoNanos?) : PauseReason { override val wire get() = "user" }
    data object PhoneCall : PauseReason { override val wire get() = "phone_call" }
    /** `isClientSilenced` while not in a call. */
    data object MicInUseByOtherApp : PauseReason { override val wire get() = "mic_in_use" }
    /** Zero-run heuristic: likely the system mic toggle. */
    data object MicBlocked : PauseReason { override val wire get() = "mic_blocked" }
    data class PermissionMissing(val perm: String) : PauseReason { override val wire get() = "permission_missing" }
    data object LowBattery : PauseReason { override val wire get() = "low_battery" }
    data object StorageFull : PauseReason { override val wire get() = "storage_full" }
    data object Thermal : PauseReason { override val wire get() = "thermal" }
    data class AudioFault(val code: Int) : PauseReason { override val wire get() = "audio_fault" }
}

/** Inputs. Time arrives only as [at]; the reducer reads no clock. Frames are in the current epoch. */
sealed interface CaptureEvent {
    val at: MonoNanos

    // user / triggers
    data class StartShift(override val at: MonoNanos, val source: Trigger, val fromVisibleUi: Boolean) : CaptureEvent
    data class StopShift(override val at: MonoNanos, val source: Trigger) : CaptureEvent
    /** [urgent]: the Hazard button (T3.6, 12 R7): the report starts urgent, or one recording now turns urgent. */
    data class RecordNow(override val at: MonoNanos, val source: Trigger, val writePos: FramePos, val urgent: Boolean = false) : CaptureEvent
    data class StopRecording(override val at: MonoNanos, val source: Trigger, val writePos: FramePos) : CaptureEvent
    data class Discard(override val at: MonoNanos, val source: Trigger) : CaptureEvent
    /** [resumeAt] null: pause until the user resumes. */
    data class Pause(override val at: MonoNanos, val resumeAt: MonoNanos?) : CaptureEvent
    data class Resume(override val at: MonoNanos, val source: Trigger) : CaptureEvent
    data class MarkUrgent(override val at: MonoNanos) : CaptureEvent

    // service / audio lifecycle
    data class ServiceStarted(override val at: MonoNanos, val mic: Boolean, val location: Boolean) : CaptureEvent
    data class ServiceStartFailed(override val at: MonoNanos, val error: String) : CaptureEvent
    data class AudioStarted(override val at: MonoNanos, val epoch: Int) : CaptureEvent
    /** The recorder could not be (re)opened; capture has stopped. */
    data class AudioFailed(override val at: MonoNanos, val code: Int, val detail: String) : CaptureEvent
    data class AudioReadError(override val at: MonoNanos, val code: Int) : CaptureEvent
    /** The runner could not create the Session's package. */
    data class SessionOpenFailed(override val at: MonoNanos, val session: SessionId, val detail: String) : CaptureEvent

    // speech
    data class KeywordDetected(override val at: MonoNanos, val det: Detection, val writePos: FramePos) : CaptureEvent
    data class VadSpeechStart(override val at: MonoNanos, val frame: FramePos) : CaptureEvent
    data class VadSpeechEnd(override val at: MonoNanos, val frame: FramePos) : CaptureEvent
    /** The 250 ms heartbeat; drives every timeout. */
    data class Tick(override val at: MonoNanos, val writePos: FramePos) : CaptureEvent

    // routing / mic health
    data class RouteChanged(override val at: MonoNanos, val from: String, val to: String) : CaptureEvent
    data class RouteReady(override val at: MonoNanos, val route: String) : CaptureEvent
    data class RouteFailed(override val at: MonoNanos, val reason: String) : CaptureEvent
    /** [otherApp] false: nobody else records, so the system silenced us (the mic toggle, E2). */
    data class ClientSilenced(override val at: MonoNanos, val silenced: Boolean, val otherApp: Boolean = true) : CaptureEvent
    /** A zero run of [ms] so far ([ended] = false, reported once it reaches the threshold) or its end. */
    data class ZeroRun(override val at: MonoNanos, val ms: Long, val ended: Boolean) : CaptureEvent
    data class CallState(override val at: MonoNanos, val inCall: Boolean) : CaptureEvent

    // persistence
    data class FinalizeDone(override val at: MonoNanos, val session: SessionId, val ok: Boolean, val error: String?) : CaptureEvent

    // environment
    data class Storage(override val at: MonoNanos, val freeBytes: Long) : CaptureEvent
    data class Battery(override val at: MonoNanos, val pct: Int, val charging: Boolean, val powerSave: Boolean = false) : CaptureEvent
    data class ThermalChanged(override val at: MonoNanos, val status: ThermalStatus) : CaptureEvent
    data class ClockChanged(override val at: MonoNanos, val kind: ClockChangeKind) : CaptureEvent
    data class Connectivity(override val at: MonoNanos, val online: Boolean, val airplane: Boolean) : CaptureEvent
    data class PermissionChanged(override val at: MonoNanos, val perm: String, val granted: Boolean) : CaptureEvent
    data class ShiftHoursEnded(override val at: MonoNanos) : CaptureEvent
    data class NotificationDismissed(override val at: MonoNanos) : CaptureEvent
    data class TtsState(override val at: MonoNanos, val busy: Boolean) : CaptureEvent

    // camera (Rscribe T7.7): a photo taken during a report
    data class CameraOpened(override val at: MonoNanos) : CaptureEvent
    data class CameraClosed(override val at: MonoNanos) : CaptureEvent
}

/** What the runner does. Executed in list order; each is idempotent. */
sealed interface Effect {
    /** Open the shift log (`shifts/<id>.jsonl`) and route every event into it. */
    data class OpenShift(val shift: ShiftId) : Effect
    data class CloseShift(val shift: ShiftId) : Effect
    data class StartForeground(val mic: Boolean, val location: Boolean) : Effect
    data object StopForeground : Effect
    /** Opens a recorder in a new epoch ⇒ `AudioStarted` or `AudioFailed`. */
    data class StartAudio(val reason: EpochReason) : Effect
    data object StopAudio : Effect
    data class KeywordSet(val set: KeywordSetName) : Effect
    /** Location trail (and later the other context sensors). */
    data class Sensing(val mode: SensingMode) : Effect

    /**
     * Create the package and mint the `RecordingSession` (Room RECORDING in T2.3). [epoch] null: the
     * recorder is (re)starting, so start at the new epoch's head with no pre-roll.
     */
    data class OpenSession(
        val id: SessionId, val shift: ShiftId, val trigger: Trigger, val epoch: Int?,
        val startFrame: FramePos, val preRollMs: Int, val at: MonoNanos, val urgentHint: Boolean,
    ) : Effect

    /**
     * Stop keeping audio, write the `end` event and revoke the capability. [endFrame] null: the ring
     * head. [phrase]: the end phrase span the server trims.
     */
    data class CloseSession(
        val id: SessionId, val reason: EndReason, val endFrame: FramePos?, val phrase: EventBody.PhraseSpan? = null,
    ) : Effect

    /** "continue" (row 43). */
    data class ReopenSession(val id: SessionId, val atFrame: FramePos) : Effect
    /** Async ⇒ `FinalizeDone`. */
    data class Seal(val id: SessionId, val reason: EndReason) : Effect
    /** Discarded Session (24 h undo). Replaces Seal: no `FinalizeDone` follows. */
    data class Trash(val id: SessionId) : Effect
    /** Shift log, plus the Session's log while one is open. */
    data class Log(val body: EventBody) : Effect
    data class ForceClockAnchor(val reason: AnchorReason) : Effect
    data class Earcon(val kind: EarconKind) : Effect
    /**
     * [privateOnly]: only through earbuds or a headset, never the loudspeaker (08 §2.5 E3a, "earbud
     * lost"): a haptic carries it otherwise.
     */
    data class Speak(
        val key: String, val args: Map<String, String> = emptyMap(), val verboseOnly: Boolean = false,
        val privateOnly: Boolean = false,
    ) : Effect
    data class Haptic(val pattern: HapticPattern) : Effect
    /** The ongoing FGS notification and the in-app shift state. */
    data class Notify(val kind: NotifyKind) : Effect
    /** A separate high-importance notification; [cancel] takes it down. */
    data class Alert(val kind: AlertKind, val cancel: Boolean = false) : Effect
    data class RouteMic(val toEarbud: Boolean) : Effect
    data object ClearRoute : Effect
    data class WakeLock(val hold: Boolean, val timeoutMs: Long = 0) : Effect
    data class KickUpload(val id: SessionId?, val urgent: Boolean) : Effect
    /** For recovery (08 §2.6); emitted on every change of state class. */
    data class PersistSnapshot(val model: CaptureModel) : Effect
    /** Rscribe T8.5: a voice command to carry out (the job, the camera, a crew alert, an asset hint). */
    data class VoiceCommand(val command: fieldvoice.core.voice.VoiceCommand, val keywordId: String) : Effect
    data object StopSelf : Effect
}

/**
 * The keyword set the listener runs. The reducer asks for IDLE, RECORDING, CLOSING or NONE; the review
 * coordinator (T4.4) puts REVIEW over IDLE while a review dialog runs, and REVIEW_TTS while its read-back plays.
 * ACK goes over IDLE for the 10 s after the phone said a dispatch message (Rscribe T7.17).
 */
enum class KeywordSetName { IDLE, RECORDING, CLOSING, REVIEW, REVIEW_TTS, ACK, NONE }
enum class SensingMode { OFF, IDLE, RECORDING, PAUSED }
enum class NotifyKind { STARTING, LISTENING, RECORDING, PAUSED, STOPPING, COMPACT }
enum class EarconKind {
    ARMED, WAKE, KNOCK, CAP_WARN, STOP, SAVED, QUEUED_OFFLINE, ERROR, PAUSED, RESUMED,
    DISCARDED, QUESTION, CONFIRMED, ACK, OFF,
}
/**
 * The phone's twin of an earcon (04 §1.2: earbuds can't vibrate). ONE_FIRM wake, TWO the silence
 * knock, TWO_SHORT stop: sent explicitly by the reducer. The rest come from [HapticPattern.twinOf].
 */
enum class HapticPattern {
    ONE_FIRM, TWO, TWO_SHORT,
    /** Listening armed or resumed: a short tick. */
    TICK,
    /** Listening paused or off: one pulse. */
    ONE,
    /** Error / not saved: three pulses. */
    THREE,
    ;

    companion object {
        /**
         * The twin the reducer adds after an earcon that doesn't carry its own (04 §1.2 table). WAKE,
         * KNOCK and STOP have explicit haptics (the earbud WAKE earcon comes later than its haptic);
         * SAVED, QUEUED_OFFLINE and DISCARDED have none.
         */
        fun twinOf(kind: EarconKind): HapticPattern? = when (kind) {
            EarconKind.ARMED, EarconKind.RESUMED -> TICK
            EarconKind.PAUSED, EarconKind.OFF -> ONE
            EarconKind.ERROR -> THREE
            EarconKind.CAP_WARN -> TWO
            else -> null
        }
    }
}
enum class AlertKind {
    TAP_TO_RESUME, MIC_BLOCKED, MIC_IN_USE, PERMISSION_LOST, STORAGE_FULL, LOW_BATTERY,
    START_FAILED, SAVE_FAILED, RECORDING_INTERRUPTED,
}

data class Transition(val model: CaptureModel, val effects: List<Effect>) {
    fun then(next: (CaptureModel) -> Transition): Transition = next(model).let { Transition(it.model, effects + it.effects) }
}

/**
 * 08 §2.2 timers and thresholds. Defaults; a tool or report type can override them, within the
 * compiled caps: [maxDurationMs] is clamped to [MAX_DURATION_CAP_MS] (12 R2: organisations can lower
 * the length cap, never raise it) and the pre-rolls to `PreRoll.MAX_PRE_ROLL_MS`.
 *
 * Pre-roll: the plan's T1.2 default (0.5 s for a button) wins over 08's 1 s.
 */
data class CaptureParams(
    val preRollWakeMs: Int = 250,
    val preRollButtonMs: Int = PreRoll.DEFAULT_PRE_ROLL_MS,
    val endConfirmSilenceMs: Long = 700,
    /**
     * An end phrase must end the utterance (04 §1.5.7, 01 §1.4): if the VAD's speech end comes more
     * than this after the phrase's end ("…stop recording the hours from yesterday…"), it was said
     * mid-sentence and is rejected. Covers the engine's late end estimate and a short trailing word.
     */
    val endRunOnMs: Long = 700,
    val silenceWarnMs: Long = 8_000,
    val silenceStopAfterWarnMs: Long = 20_000,
    /**
     * Rscribe T7.7: an open camera holds the silence timeout for at most this long, so a camera that never
     * reports closing (the app died behind it) can't keep a report open; the length cap applies throughout.
     */
    val cameraHoldMaxMs: Long = 120_000,
    val maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    val capWarnBeforeMs: Long = 30_000,
    val continueWindowMs: Long = 3_000,
    /**
     * Rscribe T8.5: a job command (mark in progress, mark fixed, an ETR) is taken only this soon after the wake
     * phrase that opened the report, when it is plainly said to the phone ("okay Rscribe, mark fixed"): the phrase
     * (~1 s), the spotter's latency and a pause. Later in a report the words are the report's own.
     */
    val commandWindowMs: Long = 5_000,
    /**
     * A "continue" that **started** inside the window is still taken when the spotter reports it up to
     * this late, so the seal waits this long past the window: the phrase (~0.6 s), the spotter's end
     * latency (p95 694 ms for "continue" in `evals/wakeword/report.json`) and a tick.
     */
    val continueGraceMs: Long = 1_500,
    val wakeRefractoryMs: Long = 1_500,
    val micLostGraceMs: Long = 5_000,
    val zeroRunBlockedMs: Long = 3_000,
    val minFreeToStartBytes: Long = 200 * MB,
    val minFreeToRecordBytes: Long = 100 * MB,
    val criticalFreeBytes: Long = 30 * MB,
    val lowBatteryPausePct: Int = 10,
    val criticalBatteryPct: Int = 3,
    val resumeBatteryPct: Int = 15,
    val pauseOnLowBattery: Boolean = true,
    val tickMs: Long = 250,
    val startingTimeoutMs: Long = 5_000,
    val stoppingTimeoutMs: Long = 10_000,
    /** Wait after a call before re-arming the wake word (08 §2.5 E1). */
    val callResumeDelayMs: Long = 1_000,
    val finalizeWakeLockMs: Long = 30_000,
    val recordViaEarbud: Boolean = false,
    /**
     * A VAD feeds VadSpeechStart/End. Without one, "quiet" can't be measured, so the silence warn and
     * stop (rows 25–26) are off; the length cap still applies. T3.1's `GatedSpotter` over `SileroVad`
     * produces those events (`ListenEvent.toCaptureEvent`); the runner turns this on when it runs the
     * KWS thread (T3.2).
     */
    val vad: Boolean = false,
    /**
     * The tool's report type is urgent by default (08 §7 `ReportTypeConfig.urgentByDefault`, T3.6): every
     * Session starts with the urgent hint, `via = report_type`.
     */
    val urgentByDefault: Boolean = false,
) {
    /** The length cap in force: [maxDurationMs] clamped to 1 s .. [MAX_DURATION_CAP_MS]. */
    val effectiveMaxDurationMs: Long get() = maxDurationMs.coerceIn(1_000, MAX_DURATION_CAP_MS)
    val effectivePreRollWakeMs: Int get() = PreRoll.clampMs(preRollWakeMs)
    val effectivePreRollButtonMs: Int get() = PreRoll.clampMs(preRollButtonMs)

    companion object {
        const val MB = 1024L * 1024
        /** Capture frames per ms (16 kHz mono, 08 §4.2). */
        const val FRAMES_PER_MS = fieldvoice.core.model.FrameTimeline.SAMPLE_RATE_HZ / 1_000L
        /** Compiled recording cap (12 R2). Raising it is a privacy review item. */
        const val MAX_DURATION_CAP_MS = 15 * 60_000L
        /** Default per tool (12 R2); the construction daily log uses the cap. */
        const val DEFAULT_MAX_DURATION_MS = 5 * 60_000L
        const val DAILY_LOG_MAX_DURATION_MS = MAX_DURATION_CAP_MS
        /** Wake lock while recording: the length cap + 60 s. */
        const val WAKE_LOCK_SLACK_MS = 60_000L
    }
}
