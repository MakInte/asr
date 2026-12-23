package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.speech.SpeechMessage
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.AudioSignal
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.SessionManifest
import java.util.concurrent.ConcurrentLinkedQueue

/** The location trail as the effect runner drives it: `LocationTrailSource` on the phone, a fake in tests. */
interface TrailControl {
    val trail: LocationTrail

    /** `fine`, `coarse` or `none` (session-open `location.permission`). */
    val permission: String

    /** False when there is no location permission (the shift still runs, without a trail). */
    fun start(mode: LocationMode): Boolean
    fun setMode(mode: LocationMode)
    fun stop()
}

/** What only the service can do. */
interface CaptureHost {
    /** Show [model]: notification and UI. Called when the state changes and on `Notify`. */
    fun publish(model: CaptureModel)

    /** Partial wake lock; [timeoutMs] bounds a hold (the recording cap + 60 s). */
    fun wakeLock(on: Boolean, timeoutMs: Long)
    fun stopService()

    /**
     * Earcon, Speak, Haptic and Alert effects. Not built yet (earcons and alerts come with the review
     * and hands-free milestones), so the default drops them.
     */
    fun cue(effect: Effect) {}

    /**
     * The worker swiped the ongoing notification away (Android 14+, F6; reducer row 60 → `Notify(COMPACT)`).
     * The service re-posts a compact one once, then leaves it and shows the home banner (08 §2.5 E13).
     */
    fun notificationDismissed() {}
}

/** Plays the [fieldvoice.capture.sdk.speech.SpeechScheduler]'s lines (Rscribe T7.8). Called on the capture thread. */
interface SpeechOut {
    /** Say [message]; report its end to `CaptureController.speechDone` / `speechFailed` with [id]. */
    fun say(id: Long, message: SpeechMessage)
    /** An urgent line waits for the recording to end: tell the scouter without sound in the evidence. */
    fun tone(message: SpeechMessage)
    /** Not said, and why (`expired`, `quiet_mode`, …): for the log. */
    fun dropped(message: SpeechMessage, reason: String)

    object None : SpeechOut {
        override fun say(id: Long, message: SpeechMessage) {}
        override fun tone(message: SpeechMessage) {}
        override fun dropped(message: SpeechMessage, reason: String) {}
    }
}

/**
 * A dispatch message's steps on this phone (Rscribe T7.17): said in full, then acknowledged by voice in the
 * window after it. Called on the capture thread: hand the Room write to another one.
 */
interface DispatchAcks {
    fun spoken(messageId: String)
    fun acknowledged(messageId: String)

    object None : DispatchAcks {
        override fun spoken(messageId: String) {}
        override fun acknowledged(messageId: String) {}
    }
}

/**
 * A voice command the reducer took (Rscribe T8.5): the app carries it out (the job, an alert, the camera) and
 * says what it did. Called on the capture thread: hand the work to another one.
 */
fun interface VoiceCommandSink {
    fun heard(command: fieldvoice.core.voice.VoiceCommand, keywordId: String)

    companion object {
        val None = VoiceCommandSink { _, _ -> }
    }
}

/** Audio signals raised since the last call (the capture thread's tap must never block). */
fun interface SignalSource {
    fun drain(): List<AudioSignal>
}

/** Lock-free hand-off from `AndroidAudioCapture`'s `onSignal` tap (capture thread) to the state thread. */
class SignalQueue : SignalSource {
    private val q = ConcurrentLinkedQueue<AudioSignal>()

    fun offer(s: AudioSignal) {
        q.offer(s)
    }

    override fun drain(): List<AudioSignal> {
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<AudioSignal>()
        while (true) out += q.poll() ?: break
        return out
    }
}

/**
 * Who and what records: the start-time manifest fields that don't come from the capture itself.
 * [deviceId]/[userId] are placeholders until enrolment (T2.5).
 */
data class CaptureIdentity(
    val tool: SessionManifest.Tool,
    val app: SessionManifest.App,
    val device: SessionManifest.Device,
    val userId: String,
    val privacy: SessionManifest.Privacy,
    val engines: SessionManifest.Engines = SessionManifest.Engines(NO_ENGINE, NO_ENGINE),
    val locale: String? = null,
    val orgId: String? = null,
) {
    companion object {
        /** The wake word is off in T1.7 (button trigger only) and there is no VAD yet. */
        val NO_ENGINE = SessionManifest.EngineId("none", "none")
        const val UNENROLLED_DEVICE = "unenrolled"
        const val UNENROLLED_USER = "unenrolled"
    }
}
