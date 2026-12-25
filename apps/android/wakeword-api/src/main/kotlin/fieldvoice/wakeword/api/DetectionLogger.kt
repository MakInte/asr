package fieldvoice.wakeword.api

import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.WakeIgnored
import java.io.Flushable

/**
 * Measurement-build KWS log (T1.9): one `wake` event per detection, as JSONL in the
 * `events.jsonl` line shape (schemas/session-event.schema.json).
 *
 * It records **only** the time, keyword id, score, engine/model ids and frame positions. It
 * never sees audio: its only input is a [Detection], which holds no samples (checked by
 * `DetectionLoggerStructureTest`), and this module cannot depend on `core-audio`.
 *
 * A detection of the same keyword within [refractoryNs] of the last one that counted is logged
 * with `ignored: "refractory"` (one utterance often fires twice); `blocked` marks a detection the
 * caller suppressed (call in progress, mic blocked). Not thread-safe: call from the KWS thread.
 */
class DetectionLogger(
    private val sink: Appendable,
    private val clock: MonoClock,
    private val refractoryNs: Long = DEFAULT_REFRACTORY_MS * MonoNanos.PER_MS,
    firstSeq: Long = 1,
) {
    private var seq = firstSeq
    private val lastCounted = HashMap<String, Pair<Int, MonoNanos>>()

    /** Logs [d] at the current mono time and returns the line written. */
    fun log(d: Detection, blocked: Boolean = false): SessionEvent {
        val now = clock.mono()
        val ignored = when {
            blocked -> WakeIgnored.BLOCKED
            isRefractory(d, now) -> WakeIgnored.REFRACTORY
            else -> null
        }
        if (ignored == null) lastCounted[d.keyword.id] = d.epoch to now
        val event = SessionEvent(
            seq = seq++,
            tMonoNs = now.value,
            boot = clock.bootCount(),
            body = EventBody.Wake(
                engine = d.engineId,
                modelId = d.modelId,
                keywordId = d.keyword.id,
                epoch = d.epoch,
                startFrame = d.startFrame.value,
                endFrame = d.endFrame.value,
                score = d.score?.toDouble(),
                ignored = ignored,
            ),
        )
        sink.append(FieldVoiceJson.encodeToString(SessionEvent.serializer(), event)).append('\n')
        (sink as? Flushable)?.flush()
        return event
    }

    private fun isRefractory(d: Detection, now: MonoNanos): Boolean {
        val (epoch, at) = lastCounted[d.keyword.id] ?: return false
        return epoch == d.epoch && now - at < refractoryNs
    }

    companion object {
        const val DEFAULT_REFRACTORY_MS = 2_000L
    }
}
