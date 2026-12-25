package fieldvoice.capture.sdk.kws

import fieldvoice.capture.sdk.state.CaptureEvent
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.VadTransition

/**
 * What the KWS thread hands the reducer (08 §4.1 T2 → T5): a keyword hit becomes
 * [CaptureEvent.KeywordDetected], a VAD transition [CaptureEvent.VadSpeechStart]/[CaptureEvent.VadSpeechEnd]
 * (which drive the silence knock and stop, rows 21–26, once `CaptureParams.vad` is on).
 * [at] is the event's time on the state clock; [writePos] the capture write position when it was seen.
 */
fun ListenEvent.toCaptureEvent(at: MonoNanos, writePos: FramePos): CaptureEvent = when (this) {
    is ListenEvent.Keyword -> CaptureEvent.KeywordDetected(at, detection, writePos)
    is ListenEvent.Vad -> when (val t = transition) {
        is VadTransition.SpeechStart -> CaptureEvent.VadSpeechStart(at, t.frame)
        is VadTransition.SpeechEnd -> CaptureEvent.VadSpeechEnd(at, t.frame)
    }
}
