package fieldvoice.wakeword.api

import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionEvent

/**
 * False accepts per hour per keyword from a shift log (T1.9 "done when").
 *
 * Counted: `wake` events without `ignored` (refractory repeats and blocked hits are not new
 * accepts). In a measurement shift nobody is asked to say keywords, so every counted wake is a
 * false accept unless [intended] says otherwise (e.g. wakes that started a kept Session).
 *
 * Listening time: from each `audio_epoch` to the next one (or the last event of that boot),
 * minus closed `gap`s. A log without `audio_epoch` events (a bare [DetectionLogger] file) needs
 * [listenedNs] from the caller.
 */
object FalseAcceptRates {
    data class KeywordRate(val keywordId: String, val falseAccepts: Int, val perHour: Double)
    data class Result(val listenedHours: Double, val byKeyword: List<KeywordRate>)

    fun fromJsonl(lines: Sequence<String>, listenedNs: Long? = null, intended: (SessionEvent) -> Boolean = { false }): Result =
        compute(lines.filter { it.isNotBlank() }.map { FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it) }.toList(), listenedNs, intended)

    fun compute(events: List<SessionEvent>, listenedNs: Long? = null, intended: (SessionEvent) -> Boolean = { false }): Result {
        val ns = listenedNs ?: listenedFromEpochs(events)
        require(ns > 0) { "no listening time: pass listenedNs or include audio_epoch events" }
        val hours = ns.toDouble() / (3_600 * MonoNanos.PER_SECOND)
        val counts = events
            .filter { (it.body as? EventBody.Wake)?.ignored == null && it.body is EventBody.Wake && !intended(it) }
            .groupingBy { (it.body as EventBody.Wake).keywordId }
            .eachCount()
        return Result(hours, counts.toSortedMap().map { (id, n) -> KeywordRate(id, n, n / hours) })
    }

    /** Sum of epoch spans minus closed gaps. Epochs are bounded per boot by the boot's last event. */
    fun listenedFromEpochs(events: List<SessionEvent>): Long {
        var total = 0L
        events.groupBy { it.boot }.values.forEach { boot ->
            val sorted = boot.sortedBy { it.tMonoNs }
            val starts = sorted.filter { it.body is EventBody.AudioEpochStart }
            val end = sorted.last().tMonoNs
            starts.forEachIndexed { i, s -> total += (starts.getOrNull(i + 1)?.tMonoNs ?: end) - s.tMonoNs }
            sorted.mapNotNull { it.body as? EventBody.Gap }
                .filter { it.endFrame != null }
                .distinctBy { it.epoch to it.startFrame }
                .forEach { total -= (it.endFrame!! - it.startFrame) * MonoNanos.PER_SECOND / KWS_SAMPLE_RATE }
        }
        return total
    }
}
