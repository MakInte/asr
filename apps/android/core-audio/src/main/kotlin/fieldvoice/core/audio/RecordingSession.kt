package fieldvoice.core.audio

import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.SessionId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Marks the code allowed to decide that audio is kept: the capture state machine acting on the
 * reducer's "open session" effect (T2.1). Opting in anywhere else is a review finding, and the root
 * `checkModuleGraph` task fails if a module other than `core-audio` or `capture-sdk` opts in.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Only the capture state machine may mint or revoke a RecordingSession (ADR-0002, 10 §0.1).",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
annotation class RecordingAuthority

/**
 * Capability to keep audio from the [PcmRing]. Without one, ring audio can only be read by analysis
 * cursors (KWS, VAD), whose buffers stay in RAM. With one, [PcmRing.openKeepCursor] reads from
 * [keepFrom] = [startFrame] − pre-roll (capped at [PreRoll.MAX_PRE_ROLL_MS]) onward, until [revoke].
 *
 * Deliberately not serialisable and not `Parcelable`: the capability can't be persisted or passed to
 * another process.
 */
class RecordingSession private constructor(
    val sessionId: SessionId,
    val epoch: AudioEpoch,
    val startFrame: FramePos,
    val preRollFrames: Int,
) {
    private val revoked = AtomicBoolean(false)

    /** First frame that may be kept. */
    val keepFrom: FramePos get() = FramePos(maxOf(0L, startFrame.value - preRollFrames))

    val isRevoked: Boolean get() = revoked.get()

    /** Ends the capability; keep cursors opened from it return [PcmRing.REVOKED] from then on. */
    @RecordingAuthority
    fun revoke() = revoked.set(true)

    override fun toString() =
        "RecordingSession(${sessionId.value}, epoch=${epoch.index}, start=${startFrame.value}, preRoll=$preRollFrames, revoked=$isRevoked)"

    companion object {
        /** Mints the capability. [preRollMs] above [PreRoll.MAX_PRE_ROLL_MS] is clamped to it. */
        @RecordingAuthority
        fun open(
            sessionId: SessionId,
            epoch: AudioEpoch,
            startFrame: FramePos,
            preRollMs: Int = PreRoll.DEFAULT_PRE_ROLL_MS,
        ): RecordingSession {
            require(startFrame.value >= 0) { "startFrame must be >= 0" }
            return RecordingSession(sessionId, epoch, startFrame, PreRoll.frames(preRollMs))
        }
    }
}
