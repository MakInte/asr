package fieldvoice.capture.sdk.state

import fieldvoice.core.model.IdGenerator
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.ButtonAction
import fieldvoice.core.model.session.ButtonSource
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.Trigger

/**
 * The T1.7 capture state: Off / Idle (shift on, listening) / Recording. T2.1 replaces this with the
 * full `CaptureModel` reducer (08 §2) in core-model; the effect names follow 08 §2.3 so the effect
 * runner carries over.
 */
sealed interface ShiftState {
    val wire: String

    data object Off : ShiftState { override val wire get() = "off" }

    data class Idle(val shift: ShiftId, val since: MonoNanos) : ShiftState { override val wire get() = "idle" }

    data class Recording(
        val shift: ShiftId,
        val session: SessionId,
        val trigger: Trigger,
        val epoch: Int,
        val startFrame: Long,
        val startedAt: MonoNanos,
    ) : ShiftState { override val wire get() = "recording" }
}

/** Inputs. Time arrives only as [at]; the reducer reads no clock. */
sealed interface CaptureEvent {
    val at: MonoNanos

    /** "Start shift" from a visible Activity (or a notification action, F11). */
    data class StartShift(override val at: MonoNanos, val source: Trigger) : CaptureEvent

    /** Record button (app or notification). [epoch] = current audio epoch (null: no audio), [writePos] = ring write position. */
    data class RecordNow(override val at: MonoNanos, val source: Trigger, val epoch: Int?, val writePos: Long) : CaptureEvent

    data class StopRecording(override val at: MonoNanos, val source: Trigger) : CaptureEvent

    data class StopShift(override val at: MonoNanos, val source: Trigger) : CaptureEvent

    /** The recorder could not be opened at shift start. */
    data class AudioStartFailed(override val at: MonoNanos, val detail: String) : CaptureEvent

    /** Capture stopped for good during the shift (`CaptureFailed`). */
    data class MicLost(override val at: MonoNanos, val detail: String) : CaptureEvent

    /** The effect runner could not open the Session's package. */
    data class SessionFailed(override val at: MonoNanos, val session: SessionId, val detail: String) : CaptureEvent
}

sealed interface Effect {
    /** Open the shift log (`shifts/<id>.jsonl`) and route every event into it. */
    data class OpenShift(val shift: ShiftId) : Effect
    data object StartAudio : Effect
    data class StartTrail(val mode: LocationMode) : Effect
    data class SetTrailMode(val mode: LocationMode) : Effect

    /** Mint the `RecordingSession` capability and create the package (08 §2.3 `OpenSession`). */
    data class OpenSession(
        val session: SessionId, val shift: ShiftId, val trigger: Trigger, val epoch: Int,
        val startFrame: Long, val preRollMs: Int, val at: MonoNanos,
    ) : Effect

    /** Finish the audio, log `end`, revoke the capability and seal. */
    data class CloseSession(val session: SessionId, val reason: EndReason) : Effect
    data object StopTrail : Effect
    data object StopAudio : Effect
    data class CloseShift(val shift: ShiftId) : Effect

    /** Write an event (shift log, and the Session's log while one is open). */
    data class Log(val body: EventBody) : Effect
    data class WakeLock(val on: Boolean) : Effect
    data class Notify(val state: ShiftState) : Effect
    data object StopService : Effect
}

data class Transition(val state: ShiftState, val effects: List<Effect>)

/**
 * Pure `(ShiftState, CaptureEvent) → (ShiftState, Effects)`. No clocks, no I/O; ids come from [ids].
 * Button trigger only: the wake word stays off until T3.x.
 */
class SimpleCaptureReducer(
    private val ids: IdGenerator,
    private val preRollMs: Int = DEFAULT_BUTTON_PRE_ROLL_MS,
) {
    fun reduce(s: ShiftState, e: CaptureEvent): Transition = when (s) {
        ShiftState.Off -> off(e)
        is ShiftState.Idle -> idle(s, e)
        is ShiftState.Recording -> recording(s, e)
    }

    private fun off(e: CaptureEvent): Transition = when (e) {
        is CaptureEvent.StartShift -> {
            val shift = ids.shift()
            val idle = ShiftState.Idle(shift, e.at)
            Transition(
                idle,
                listOf(
                    Effect.OpenShift(shift),
                    Effect.Log(state(ShiftState.Off, idle, "start_shift", e.source)),
                    Effect.StartAudio,
                    Effect.StartTrail(LocationMode.IDLE),
                    Effect.Notify(idle),
                ),
            )
        }
        // A notification action can arrive after the shift ended: nothing to do, but the service must go.
        is CaptureEvent.RecordNow, is CaptureEvent.StopRecording, is CaptureEvent.StopShift ->
            Transition(ShiftState.Off, listOf(Effect.StopService))
        // Late reports from a shift that already ended.
        is CaptureEvent.AudioStartFailed, is CaptureEvent.MicLost, is CaptureEvent.SessionFailed -> stay(ShiftState.Off)
    }

    private fun idle(s: ShiftState.Idle, e: CaptureEvent): Transition = when (e) {
        is CaptureEvent.RecordNow -> {
            val epoch = e.epoch
            if (epoch == null) {
                stay(s, Effect.Log(EventBody.Error("record_without_audio", "no audio epoch")))
            } else {
                val id = ids.session()
                val rec = ShiftState.Recording(s.shift, id, e.source, epoch, e.writePos, e.at)
                Transition(
                    rec,
                    listOfNotNull(
                        Effect.WakeLock(true),
                        Effect.OpenSession(id, s.shift, e.source, epoch, e.writePos, preRollMs, e.at),
                        button(e.source, ButtonAction.RECORD),
                        Effect.Log(state(s, rec, "record", e.source)),
                        Effect.SetTrailMode(LocationMode.RECORDING),
                        Effect.Notify(rec),
                    ),
                )
            }
        }
        is CaptureEvent.StopShift -> stopShift(s, s.shift, e, "stop_shift", e.source.wire, closing = null)
        is CaptureEvent.AudioStartFailed -> stopShift(s, s.shift, e, "audio_start_failed", e.detail, closing = null)
        is CaptureEvent.MicLost -> stopShift(s, s.shift, e, "mic_lost", e.detail, closing = null)
        is CaptureEvent.StartShift, is CaptureEvent.StopRecording, is CaptureEvent.SessionFailed -> stay(s)
    }

    private fun recording(s: ShiftState.Recording, e: CaptureEvent): Transition = when (e) {
        is CaptureEvent.StopRecording -> {
            val idle = ShiftState.Idle(s.shift, e.at)
            Transition(
                idle,
                listOfNotNull(
                    button(e.source, ButtonAction.STOP),
                    Effect.CloseSession(s.session, EndReason.BUTTON),
                    Effect.WakeLock(false),
                    Effect.Log(state(s, idle, "stop", e.source)),
                    Effect.SetTrailMode(LocationMode.IDLE),
                    Effect.Notify(idle),
                ),
            )
        }
        is CaptureEvent.SessionFailed -> if (e.session != s.session) stay(s) else {
            val idle = ShiftState.Idle(s.shift, e.at)
            Transition(
                idle,
                listOf(
                    Effect.Log(EventBody.Error("session_open_failed", e.detail.take(500))),
                    Effect.WakeLock(false),
                    Effect.Log(state(s, idle, "session_failed", null)),
                    Effect.SetTrailMode(LocationMode.IDLE),
                    Effect.Notify(idle),
                ),
            )
        }
        is CaptureEvent.StopShift -> stopShift(s, s.shift, e, "stop_shift", e.source.wire, closing = s.session to EndReason.SHIFT_STOP)
        is CaptureEvent.MicLost -> stopShift(s, s.shift, e, "mic_lost", e.detail, closing = s.session to EndReason.MIC_LOST)
        is CaptureEvent.AudioStartFailed -> stopShift(s, s.shift, e, "audio_start_failed", e.detail, closing = s.session to EndReason.MIC_LOST)
        is CaptureEvent.StartShift, is CaptureEvent.RecordNow -> stay(s)
    }

    private fun stopShift(
        s: ShiftState, shift: ShiftId, e: CaptureEvent, event: String, reason: String,
        closing: Pair<SessionId, EndReason>?,
    ): Transition = Transition(
        ShiftState.Off,
        buildList {
            if (closing != null) {
                add(Effect.CloseSession(closing.first, closing.second))
                add(Effect.WakeLock(false))
            }
            if (e is CaptureEvent.AudioStartFailed || e is CaptureEvent.MicLost) add(Effect.Log(EventBody.Error(event, reason.take(500))))
            add(Effect.Log(EventBody.State(s.wire, ShiftState.Off.wire, event, reason)))
            add(Effect.StopTrail)
            add(Effect.StopAudio)
            add(Effect.CloseShift(shift))
            add(Effect.Notify(ShiftState.Off))
            add(Effect.StopService)
        },
    )

    private fun stay(s: ShiftState, vararg effects: Effect) = Transition(s, effects.toList())

    private fun state(from: ShiftState, to: ShiftState, event: String, source: Trigger?) =
        EventBody.State(from.wire, to.wire, event, source?.wire)

    private fun button(source: Trigger, action: ButtonAction): Effect.Log? = buttonSource(source)?.let { Effect.Log(EventBody.Button(it, action)) }

    companion object {
        /** 08 §2.2 `preRollButtonMs`. */
        const val DEFAULT_BUTTON_PRE_ROLL_MS = 500

        fun buttonSource(t: Trigger): ButtonSource? = when (t) {
            Trigger.APP_BUTTON -> ButtonSource.APP
            Trigger.NOTIFICATION -> ButtonSource.NOTIFICATION
            Trigger.WIDGET -> ButtonSource.WIDGET
            Trigger.TILE -> ButtonSource.TILE
            Trigger.MEDIA_BUTTON -> ButtonSource.MEDIA_BUTTON
            Trigger.WAKE_WORD, Trigger.VOICE_COMMAND, Trigger.SYSTEM -> null
        }
    }
}

/** Wire value of a trigger (`app_button`, `notification`, …). */
val Trigger.wire: String get() = name.lowercase()
