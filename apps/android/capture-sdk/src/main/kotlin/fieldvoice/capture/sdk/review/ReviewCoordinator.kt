package fieldvoice.capture.sdk.review

import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.review.DialogEarcon
import fieldvoice.core.model.review.DialogEffect
import fieldvoice.core.model.review.DialogEvent
import fieldvoice.core.model.review.DialogKeywords
import fieldvoice.core.model.review.DialogState
import fieldvoice.core.model.review.InterruptReason
import fieldvoice.core.model.review.Prompt
import fieldvoice.core.model.review.ReviewDialog
import fieldvoice.core.model.review.ReviewSubject
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.session.CommandContext
import fieldvoice.core.model.session.CommandRole
import fieldvoice.core.model.session.EventBody
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.KeywordRole

/** A report waiting for voice review, as the host reads it from Room. */
data class ReviewCandidate(
    val subject: ReviewSubject,
    val urgent: Boolean,
    /** Arrival order (larger is newer): the fetch time. */
    val receivedUtcMs: Long,
    /** Voicings so far (Room `reviewAttempts`): a report interrupted in an earlier shift comes back as attempt n+1. */
    val attempts: Int = 0,
)

/** One line of speech for the TTS player. [id] comes back in [ReviewCoordinator.ttsDone]. */
data class Utterance(val id: Long, val text: String)

/** What the coordinator asks of the service (T4.4). Called on the capture thread. */
interface ReviewHost {
    /** Say [u] after any earcon already queued; report the end with [ReviewCoordinator.ttsDone] or [ReviewCoordinator.ttsFailed]. */
    fun speak(u: Utterance)
    /** Barge-in: cut the utterance being spoken. No `ttsDone` follows for it. */
    fun stopSpeech()
    fun earcon(kind: EarconKind)
    /** The dialog's outcome for a report: to the revision outbox (T4.5). */
    fun submit(revision: Revision)
    /** The report is being voiced (Room `ANNOUNCED`, one more attempt). */
    fun announced(report: ReportId)
    /** Left for the screen; [voiceAgain]: voice it again later (an interruption with attempts left). */
    fun deferred(report: ReportId, voiceAgain: Boolean)
    /** The "review needed" notification for [report]. */
    fun notifyReview(report: ReportId)
    /** A Q&A answer was read out: nothing to submit. */
    fun answered(report: ReportId)
    /** A shift log line (`command`). */
    fun log(body: EventBody)
    fun telemetry(name: String, fields: Map<String, Any?> = emptyMap()) {}
}

/** 08 §6.1 channel rules and the echo guard. */
data class ReviewParams(
    /** "Wait for Idle plus 2 s of no VAD speech" (08 §6.1): after the report, its earcons and the worker's voice. */
    val quietMs: Long = 2_000,
    /** "After 3 pending, say 'You have 3 reports…' and stop voicing until the queue shrinks." */
    val backlogAt: Int = 3,
    /**
     * A keyword whose phrase the phone is saying, heard while it says it or up to this long after the
     * line ends, is the phone's own voice: the spotter reports a phrase 68–507 ms after it ends (T3.3).
     * A worker answering after the read-back ends later than that: their reply takes ≥ 0.6 s to say.
     */
    val echoTailMs: Long = 600,
)

/**
 * Voice review in the capture service (08 §6.1 `ReviewCoordinator`): which report to voice, when, and
 * running the pure [ReviewDialog] (T4.3) against the TTS player, the keyword listener and Room.
 *
 * **When** (08 §6.1): only in Idle, 2 s after the last speech and the last state change, never in a
 * call. A recording, a wake (the review set has the wake phrase), a call or a lost audio focus
 * interrupts the dialog: it stops talking and the report comes back later (at most `maxAttempts` voicings).
 * Urgent reports first, then the newest. With [ReviewParams.backlogAt] or more waiting, the phone says
 * "You have N reports to review on your phone" once and voices only urgent ones until the queue shrinks.
 *
 * **Listening.** While a dialog runs, [keywordSet] puts the `review` set over the reducer's `idle`
 * one, and `review_tts` (thresholds +0.10) while a line plays. The phone's speaker reaches its own mic,
 * and its hints name the phrases ("say yes confirm…"), so a keyword whose phrase is in the line being
 * said is ignored while it plays and for [ReviewParams.echoTailMs] after, by audio frame ([ttsDone]
 * takes the ring position). Anything else heard during a line is barge-in.
 *
 * One thread (the capture state thread); no clocks of its own: time comes in with each call.
 */
class ReviewCoordinator(
    private val dialog: ReviewDialog,
    private val host: ReviewHost,
    private val params: ReviewParams = ReviewParams(),
    private val maxAttempts: Int = 3,
) {
    private var state: DialogState = DialogState.Idle
    private val pending = LinkedHashMap<ReportId, ReviewCandidate>()
    /** Done with this shift's voice review: submitted, deferred to the screen, answered. */
    private val finished = HashSet<ReportId>()
    /** Voicings, counted here so an interrupted report comes back as the next attempt. */
    private val attempts = HashMap<ReportId, Int>()

    private var nextUtterance = 1L
    /** The line playing (null when silent) and the last one that ended, with its end frame. */
    private var playing: Spoken? = null
    private var lastSpoken: Spoken? = null
    private var backlogSaid = false

    private data class Spoken(val u: Utterance, val startFrame: Long, var endFrame: Long? = null, val dialog: Boolean)

    val active: Boolean get() = state != DialogState.Idle

    /** The report being voiced, if any. */
    val current: ReportId? get() = (state as? DialogState.Active)?.report?.id

    /** The keyword set over the reducer's while a dialog runs (null: the reducer's). */
    val keywordSet: KeywordSetName?
        get() = when {
            !active -> null
            playing != null -> KeywordSetName.REVIEW_TTS
            else -> KeywordSetName.REVIEW
        }

    /** Reports waiting for review now (the whole list, each time it changes). */
    fun offer(now: MonoNanos, candidates: List<ReviewCandidate>) {
        val byId = candidates.associateBy { it.subject.id }
        pending.clear()
        candidates.filter { it.subject.id !in finished }.forEach { pending[it.subject.id] = it }
        // A newer version replaces what is being said (presented again on the next tick); a report gone
        // from the list was reviewed elsewhere (the screen).
        val cur = (state as? DialogState.Active)?.report ?: return
        val now2 = byId[cur.id]
        if (now2 == null || now2.subject.version != cur.version) reduce(DialogEvent.Withdrawn(now, cur.id))
        if (backlogSaid && pending.size < params.backlogAt) backlogSaid = false
    }

    /** The heartbeat: interruptions, dialog timeouts, then the next report if the channel is free. */
    fun tick(now: MonoNanos, model: CaptureModel) {
        if (active) {
            interruption(model)?.let { reduce(DialogEvent.Interrupted(now, it)); return }
            reduce(DialogEvent.Tick(now))
        }
        if (active || playing != null || !channelFree(now, model)) return
        val waiting = pending.values.filter { it.subject.id !in finished }
            .sortedWith(compareByDescending<ReviewCandidate> { it.urgent }.thenByDescending { it.receivedUtcMs })
        if (waiting.size < params.backlogAt) backlogSaid = false
        val next = if (waiting.size >= params.backlogAt) {
            if (!backlogSaid) {
                backlogSaid = true
                say(Utterance(nextUtterance++, backlogLine(waiting.size)), dialog = false)
                host.telemetry("review_backlog", mapOf("pending" to waiting.size))
                return
            }
            waiting.firstOrNull { it.urgent } ?: return
        } else waiting.firstOrNull() ?: return
        val attempt = maxOf(attempts[next.subject.id] ?: 0, next.attempts) + 1
        if (attempt > maxAttempts) {
            finished += next.subject.id
            host.deferred(next.subject.id, voiceAgain = false)
            host.notifyReview(next.subject.id)
            return
        }
        attempts[next.subject.id] = attempt
        host.announced(next.subject.id)
        reduce(DialogEvent.Present(now, next.subject, attempt))
    }

    /**
     * A keyword the listener heard while [active] (the controller sends START to the reducer instead).
     * Returns false when it isn't a review command, so the caller can hand it on.
     */
    fun heard(now: MonoNanos, det: Detection): Boolean {
        val role = commandRole(det.keyword.role) ?: return false
        if (!active) return false
        if (echo(det)) {
            host.telemetry("review_echo_ignored", mapOf("keyword" to det.keyword.id))
            return true
        }
        host.log(EventBody.Command(role, det.keyword.id, CommandContext.REVIEW, slot = det.keyword.slot, reportId = current?.value))
        reduce(DialogEvent.Command(now, role, det.keyword.slot))
        return true
    }

    fun vadSpeechStart(now: MonoNanos) {
        if (active) reduce(DialogEvent.VadSpeechStart(now))
    }

    /** The TTS player finished [utteranceId]; [frame] is the ring's write position then. */
    fun ttsDone(now: MonoNanos, utteranceId: Long, frame: FramePos) {
        val p = playing ?: return
        if (p.u.id != utteranceId) return
        p.endFrame = frame.value
        lastSpoken = p
        playing = null
        if (p.dialog) reduce(DialogEvent.TtsDone(now))
    }

    /** The line couldn't be said (no audio focus, no TTS engine): the dialog stops and the report comes back later. */
    fun ttsFailed(now: MonoNanos, utteranceId: Long, reason: String) {
        val p = playing ?: return
        if (p.u.id != utteranceId) return
        playing = null
        host.telemetry("review_tts_failed", mapOf("reason" to reason))
        if (p.dialog && active) reduce(DialogEvent.Interrupted(now, InterruptReason.FOCUS_LOST))
    }

    /** The shift ends: stop talking; whatever is mid-dialog is voiced again next time. */
    fun stop(now: MonoNanos) {
        if (active) reduce(DialogEvent.Interrupted(now, InterruptReason.RECORD))
        if (playing != null) {
            host.stopSpeech()
            playing = null
        }
    }

    // ---- internals -----------------------------------------------------------------------------

    private var frameNow: Long = 0

    /** The controller passes the ring head before each batch of calls, for the echo spans. */
    fun at(frame: FramePos) {
        frameNow = frame.value
    }

    private fun interruption(model: CaptureModel): InterruptReason? = when {
        model.env.inCall -> InterruptReason.CALL
        model.state !is CaptureState.Idle -> InterruptReason.RECORD // a wake or a button started a report, a pause, the shift's end
        else -> null
    }

    /** 08 §6.1: Idle for 2 s, 2 s since the worker last spoke, no call. */
    private fun channelFree(now: MonoNanos, model: CaptureModel): Boolean {
        val s = model.state as? CaptureState.Idle ?: return false
        val env = model.env
        if (env.inCall || env.speaking) return false
        if (s.refractoryUntil?.let { now < it } == true) return false
        val quietNs = params.quietMs * MonoNanos.PER_MS
        if (now - s.since < quietNs) return false
        return env.lastSpeechEndAt?.let { now - it >= quietNs } ?: true
    }

    private fun echo(det: Detection): Boolean {
        val phrase = normalize(det.keyword.phrase)
        val tail = params.echoTailMs * SAMPLE_RATE / 1_000
        playing?.let { if (normalize(it.u.text).contains(phrase)) return true }
        val last = lastSpoken ?: return false
        val end = last.endFrame ?: return false
        return det.endFrame.value in last.startFrame..(end + tail) && normalize(last.u.text).contains(phrase)
    }

    private var lastNow = MonoNanos(0)

    private fun reduce(e: DialogEvent) {
        lastNow = e.at
        val t = dialog.reduce(state, e)
        state = t.state
        t.effects.forEach(::run)
    }

    private fun run(e: DialogEffect) {
        when (e) {
            is DialogEffect.Speak -> say(Utterance(nextUtterance++, e.prompt.text()), dialog = true)
            DialogEffect.StopSpeech -> if (playing != null) {
                host.stopSpeech()
                playing?.let { it.endFrame = frameNow; lastSpoken = it }
                playing = null
            }
            is DialogEffect.Earcon -> host.earcon(earcon(e.earcon))
            is DialogEffect.KeywordSet -> Unit // [keywordSet] follows the state
            // Built with `slotAnswers = false` until the slot-answer recording exists: never asked for.
            is DialogEffect.StartSlotCapture -> reduce(DialogEvent.SlotAnswerFailed(lastNow, e.session))
            is DialogEffect.CancelSlotCapture -> Unit
            is DialogEffect.Submit -> {
                finished += e.revision.reportId
                host.submit(e.revision)
            }
            is DialogEffect.MarkDeferred -> {
                if (!e.voiceAgain) finished += e.report
                host.deferred(e.report, e.voiceAgain)
            }
            is DialogEffect.Notify -> host.notifyReview(e.report)
            is DialogEffect.Answered -> {
                finished += e.report
                host.answered(e.report)
            }
        }
        if (e is DialogEffect.KeywordSet && e.set == DialogKeywords.IDLE) pending.keys.removeAll(finished)
    }

    private fun say(u: Utterance, dialog: Boolean) {
        // Lines queue in the player; the echo span starts at the first and ends at the last one's end.
        val start = playing?.startFrame ?: frameNow
        val text = playing?.let { "${it.u.text} ${u.text}" } ?: u.text
        playing = Spoken(Utterance(u.id, text), start, dialog = dialog || playing?.dialog == true)
        host.speak(u)
    }

    companion object {
        private const val SAMPLE_RATE = 16_000L

        fun backlogLine(n: Int) = "You have $n reports to review on your phone."

        fun commandRole(r: KeywordRole): CommandRole? = when (r) {
            KeywordRole.CONFIRM -> CommandRole.CONFIRM
            KeywordRole.CHANGE -> CommandRole.CHANGE
            KeywordRole.CANCEL -> CommandRole.CANCEL
            KeywordRole.REPEAT -> CommandRole.REPEAT
            KeywordRole.LATER -> CommandRole.LATER
            KeywordRole.DETAILS -> CommandRole.DETAILS
            KeywordRole.START, KeywordRole.END, KeywordRole.CONTINUE, KeywordRole.URGENT_HINT, KeywordRole.PAUSE -> null
        }

        /** The earcons of 04 §1.2 the dialog's sounds map to. */
        fun earcon(e: DialogEarcon): EarconKind = when (e) {
            DialogEarcon.QUESTION -> EarconKind.QUESTION
            DialogEarcon.CONFIRMED_SOFT -> EarconKind.ACK
            DialogEarcon.CONFIRMED -> EarconKind.CONFIRMED
            DialogEarcon.DISCARDED -> EarconKind.DISCARDED
            DialogEarcon.SAVED_FOR_REVIEW -> EarconKind.SAVED
        }

        /** Lower case, letters and apostrophes, single spaces: "Say yes confirm," holds "yes confirm". */
        fun normalize(s: String): String =
            " " + s.lowercase().replace('’', '\'').replace(Regex("[^a-z' ]"), " ").replace(Regex(" +"), " ").trim() + " "
    }
}
