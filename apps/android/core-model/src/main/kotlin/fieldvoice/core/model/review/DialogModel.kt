package fieldvoice.core.model.review

import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.CommandRole

/** Timings of the voice review dialog (08 §6.2, 04 §1.3). */
data class DialogParams(
    /** For an Implicit policy without its own `undoSeconds` (04 §1.4: 5 s). */
    val defaultUndoSeconds: Int = 5,
    /** Silence after a prompt before the re-prompt, then before "saved for review" (04 §1.3: 6 s). */
    val commandTimeoutMs: Long = 6_000,
    /** A slot answer is at most 10 s, ended by 700 ms of silence (08 §6.2); this is the backstop. */
    val slotAnswerTimeoutMs: Long = 15_000,
    /** Times one report is voiced, counting re-presentations after an interruption and "repeat". */
    val maxAttempts: Int = 3,
    /**
     * A spoken slot answer can be recorded (`purpose=slot_answer`). Off, "change" leaves the report for
     * the screen with [Prompt.ChangeOnPhone] instead of asking the slot question (T4.4 runs it off:
     * the slot-answer recording isn't built yet).
     */
    val slotAnswers: Boolean = true,
) {
    init {
        require(defaultUndoSeconds > 0 && commandTimeoutMs > 0 && slotAnswerTimeoutMs > 0 && maxAttempts >= 1)
    }
}

/** A slot the user can change by voice. [heard] is what the server understood, read back in the question. */
data class SlotChoice(val key: String, val label: String, val heard: String)

/**
 * What the dialog needs of one report: built from the stored [ReviewItem] with [from], so the reducer
 * never parses wire JSON.
 */
data class ReviewSubject(
    val id: ReportId,
    val version: Int,
    /** The server's `spokenSummary`, or the 08 §6.3 slot template when it is blank. */
    val summary: String,
    val policy: ReviewPolicy,
    /** Editable slots, in the server's order; the AskSlot slot is always among them. */
    val slots: List<SlotChoice>,
    /**
     * A transcript check (Rscribe T7.6), not a report: [summary] is the words as heard. "Yes confirm" sends
     * them as they are; "change" and "cancel recording" leave the check for the screen (nothing to discard
     * on the server, and words aren't corrected by voice).
     */
    val transcriptCheck: Boolean = false,
) {
    companion object {
        /** The id prefix of a transcript check's [ReviewSubject.id]: `check:<session id>`. */
        const val CHECK_PREFIX = "check:"

        /** The transcript check of Session [sessionId] as a voice-review subject. */
        fun check(sessionId: String, heard: String) =
            ReviewSubject(ReportId(CHECK_PREFIX + sessionId), 0, heard, ReviewPolicy.Explicit(), emptyList(), transcriptCheck = true)

        /** The Session of a transcript check's id, or null for a report. */
        fun checkSession(id: ReportId): String? = id.value.takeIf { it.startsWith(CHECK_PREFIX) }?.removePrefix(CHECK_PREFIX)

        fun from(item: ReviewItem): ReviewSubject {
            val r = item.report
            val editable = r.slots.filter { it.editable }.map { SlotChoice(it.key, it.label, it.display) }
            val policy = r.reviewPolicy
            val slots = if (policy is ReviewPolicy.AskSlot) {
                val label = r.slots.firstOrNull { it.key == policy.slot }?.label ?: policy.slot
                val asked = SlotChoice(policy.slot, label, policy.heard)
                if (editable.any { it.key == policy.slot }) editable.map { if (it.key == policy.slot) asked else it } else listOf(asked) + editable
            } else editable
            return ReviewSubject(ReportId(r.id), r.version, r.spokenSummary.trim().ifBlank { fallbackSummary(r, item.answer) }, policy, slots)
        }

        /**
         * When the server sent no sentence: 08 §6.3's "{type}. {location}. {severity}.", or for a Q&A
         * answer 04 §1.4's "Per {citation}: {answer}".
         */
        fun fallbackSummary(r: Report, answer: Answer? = null): String {
            val policy = r.reviewPolicy
            if (policy is ReviewPolicy.AnswerPolicy) {
                val text = answer?.takeIf { it.covered && !it.refused }?.answer?.takeIf { it.isNotBlank() }
                return if (text != null) "Per ${policy.citation}: ${Prompt.sentence(text)}" else "I couldn't find that in ${policy.citation}."
            }
            val type = r.title?.takeIf { it.isNotBlank() }
                ?: r.type.substringBefore('@').substringAfterLast('.').replace('_', ' ').replaceFirstChar { it.uppercase() }
            val location = r.slots.firstOrNull { it.key == "location" }?.display?.takeIf { it.isNotBlank() }
            val severity = "${r.severity.name.lowercase().replaceFirstChar { it.uppercase() }} severity"
            return listOfNotNull(type, location, severity).joinToString(". ", postfix = ".")
        }
    }
}

/** What the reducer does once TTS finishes the announcement. */
enum class AfterSpeech {
    /** Explicit / AskSlot: wait for confirm, change or cancel. */
    COMMAND,
    /** Explicit with `offerEscalation`: as [COMMAND], and confirm also alerts dispatch. */
    ESCALATION,
    /** Implicit: the undo window starts. */
    UNDO,
}

/**
 * 08 §6.2. Every non-idle state holds the report and its voicing [Active.attempt]. A `deadline` of
 * null means a prompt is still being spoken: timeouts start at `TtsDone`, so a long summary never
 * eats into the user's time to answer.
 */
sealed interface DialogState {
    data object Idle : DialogState

    sealed interface Active : DialogState {
        val report: ReviewSubject
        val attempt: Int
    }

    /** Earcon + summary; a command here is barge-in. */
    data class Announcing(override val report: ReviewSubject, override val attempt: Int, val next: AfterSpeech) : Active

    /**
     * Waiting for confirm / change / cancel / repeat / later. [escalate]: the 08 §6.2 `Escalation`
     * state ("Confirm and alert dispatch?"), kept here because it takes the same commands.
     * [askedWhichSlot]: the one "Change location, severity, or type?" re-prompt was spent.
     */
    data class AwaitingCommand(
        override val report: ReviewSubject, override val attempt: Int, val deadline: MonoNanos?,
        val escalate: Boolean = false, val askedWhichSlot: Boolean = false,
    ) : Active

    data class SlotQuestion(override val report: ReviewSubject, override val attempt: Int, val slot: SlotChoice, val deadline: MonoNanos?) : Active

    data class CapturingSlotAnswer(
        override val report: ReviewSubject, override val attempt: Int, val slot: SlotChoice, val session: SessionId, val deadline: MonoNanos,
    ) : Active

    /** Implicit confirmation: the report is confirmed at [until] unless the user says "cancel". */
    data class UndoWindow(override val report: ReviewSubject, override val attempt: Int, val until: MonoNanos) : Active

    /** A Q&A answer being read out, then a wait for "details". */
    data class Answering(override val report: ReviewSubject, override val attempt: Int, val deadline: MonoNanos?) : Active
}

enum class InterruptReason { WAKE, RECORD, CALL, FOCUS_LOST }

sealed interface DialogEvent {
    val at: MonoNanos

    /** Voice this report. [attempt] > 1 when it comes back after an interruption. Ignored unless Idle. */
    data class Present(override val at: MonoNanos, val report: ReviewSubject, val attempt: Int = 1) : DialogEvent
    /** TTS finished (or failed) the last [DialogEffect.Speak]. */
    data class TtsDone(override val at: MonoNanos) : DialogEvent
    /** A keyword from the `review` set (08 §6.2 grammar). [slot] for "change location". */
    data class Command(override val at: MonoNanos, val role: CommandRole, val slot: String? = null) : DialogEvent
    /** The coordinator's clock; drives every timeout. */
    data class Tick(override val at: MonoNanos) : DialogEvent
    /** VAD heard speech start. Only used to begin a slot answer. */
    data class VadSpeechStart(override val at: MonoNanos) : DialogEvent
    data class SlotAnswerSealed(override val at: MonoNanos, val session: SessionId) : DialogEvent
    data class SlotAnswerFailed(override val at: MonoNanos, val session: SessionId) : DialogEvent
    /** A wake, a new recording, a call or lost audio focus took over (08 §6.1: never talk over them). */
    data class Interrupted(override val at: MonoNanos, val reason: InterruptReason) : DialogEvent
    /**
     * The report no longer needs this dialog: reviewed on the screen, or a newer version arrived (which
     * the coordinator presents next). 08 §6.2 calls this `Cancelled`; renamed so it can't be read as
     * the "cancel" command. No revision, no deferral.
     */
    data class Withdrawn(override val at: MonoNanos, val report: ReportId) : DialogEvent
}

enum class DialogEarcon { QUESTION, CONFIRMED_SOFT, CONFIRMED, DISCARDED, SAVED_FOR_REVIEW }

enum class DialogKeywords { REVIEW, IDLE }

sealed interface DialogEffect {
    data class Speak(val prompt: Prompt) : DialogEffect
    /** Barge-in: cut the current utterance. */
    data object StopSpeech : DialogEffect
    data class Earcon(val earcon: DialogEarcon) : DialogEffect
    data class KeywordSet(val set: DialogKeywords) : DialogEffect
    /** A `purpose=slot_answer` mini-session on the same recorder (max 10 s, ended by 700 ms of silence). */
    data class StartSlotCapture(val report: ReportId, val slot: String, val session: SessionId) : DialogEffect
    data class CancelSlotCapture(val session: SessionId) : DialogEffect
    data class Submit(val revision: Revision) : DialogEffect
    /** Leave it for the screen. [voiceAgain]: re-present it later (an interruption with attempts left). */
    data class MarkDeferred(val report: ReportId, val voiceAgain: Boolean) : DialogEffect
    /** The "review needed" notification. */
    data class Notify(val report: ReportId) : DialogEffect
    /** A Q&A answer was read out: the voice dialog is done with it, with nothing to submit. */
    data class Answered(val report: ReportId) : DialogEffect
}

data class DialogTransition(val state: DialogState, val effects: List<DialogEffect>)

/**
 * The phone's own sentences (08 §6.3: the server writes the report summary, the phone only fills
 * templates for its prompts). Typed, so tests and T4.4's TTS layer see what is said, not just text.
 */
sealed interface Prompt {
    data class Review(val summary: String) : Prompt
    data class Logged(val summary: String) : Prompt
    data class Escalate(val summary: String) : Prompt
    data class Answer(val summary: String) : Prompt
    data object NotClear : Prompt
    data class ConfirmOrChange(val escalate: Boolean) : Prompt
    data class WhichSlot(val labels: List<String>) : Prompt
    data class AskSlot(val slot: SlotChoice) : Prompt
    data object Sent : Prompt
    data object Deleted : Prompt
    data object GotIt : Prompt
    data object SavedToPhone : Prompt
    data object ChangeOnPhone : Prompt
    /** A transcript check (Rscribe T7.6): the words as heard. */
    data class Check(val heard: String) : Prompt
    data object CheckAgain : Prompt

    /**
     * en-US text (US-only pilot). The hints name the `review` keyword set's phrases exactly ("yes
     * confirm", not "confirm": T3.1 found single words fire on ordinary speech), so what the phone
     * teaches is what it listens for; the coordinator ignores its own voice saying them (T4.4).
     */
    fun text(): String = when (this) {
        is Review -> "${sentence(summary)} Say yes confirm, change location, or cancel recording."
        is Logged -> "${sentence(summary)} Say cancel recording to undo."
        is Escalate -> "${sentence(summary)} Say yes confirm to alert dispatch, change location, or cancel recording."
        is Answer -> "${sentence(summary)} Say more details to save this."
        NotClear -> "I didn't catch that clearly. Saved for review on your phone."
        is ConfirmOrChange -> if (escalate) "Say yes confirm to alert dispatch, or change location." else "Say yes confirm, or change location."
        is WhichSlot -> "Change ${orList(labels.map { it.lowercase() })}?"
        is AskSlot -> if (slot.key == "location") "Where was that? I heard '${slot.heard}'." else "What's the ${slot.label.lowercase()}? I heard '${slot.heard}'."
        Sent -> "Sent."
        Deleted -> "Deleted. You can restore it on your phone for 24 hours."
        GotIt -> "Got it, updating."
        SavedToPhone -> "Saved to your phone."
        ChangeOnPhone -> "Saved. Change it on your phone."
        is Check -> "Here's what I heard: ${sentence(heard)} Say yes confirm if that's right, or ask me later."
        CheckAgain -> "Say yes confirm, or ask me later."
    }

    companion object {
        /** [s] ending in a full stop, unless it already ends a sentence. */
        fun sentence(s: String) = s.trim().let { if (it.isEmpty() || it.last() in ".?!") it else "$it." }
        private fun orList(xs: List<String>) = when (xs.size) {
            0 -> ""
            1 -> xs[0]
            2 -> "${xs[0]} or ${xs[1]}"
            else -> xs.dropLast(1).joinToString(", ") + ", or " + xs.last()
        }
    }
}
