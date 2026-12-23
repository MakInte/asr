package fieldvoice.core.model.review

import fieldvoice.core.model.IdGenerator
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.review.DialogEffect.CancelSlotCapture
import fieldvoice.core.model.review.DialogEffect.Earcon
import fieldvoice.core.model.review.DialogEffect.KeywordSet
import fieldvoice.core.model.review.DialogEffect.MarkDeferred
import fieldvoice.core.model.review.DialogEffect.Notify
import fieldvoice.core.model.review.DialogEffect.Speak
import fieldvoice.core.model.review.DialogEffect.StopSpeech
import fieldvoice.core.model.review.DialogEffect.Submit
import fieldvoice.core.model.review.DialogState.Active
import fieldvoice.core.model.review.DialogState.Announcing
import fieldvoice.core.model.review.DialogState.Answering
import fieldvoice.core.model.review.DialogState.AwaitingCommand
import fieldvoice.core.model.review.DialogState.CapturingSlotAnswer
import fieldvoice.core.model.review.DialogState.Idle
import fieldvoice.core.model.review.DialogState.SlotQuestion
import fieldvoice.core.model.review.DialogState.UndoWindow
import fieldvoice.core.model.session.CommandRole

/**
 * The pure voice review dialog, `(DialogState, DialogEvent) → (DialogState, Effects)` (08 §6.2).
 * No clocks, timers or I/O: time arrives as `event.at`, [DialogEvent.Tick] drives every timeout, and
 * revision and slot-answer ids come from [ids].
 *
 * **Never confirm silence** (08 §9.1 invariant 5): a [Revision.Confirm] is emitted only for a
 * CONFIRM command, or when an [UndoWindow] (an Implicit policy the user heard) runs out. Silence
 * never discards either: it ends in [MarkDeferred], and the report waits on the screen.
 *
 * Applied to every transition ([finish]):
 * - leaving Idle starts with `KeywordSet(REVIEW)`; returning to Idle ends with `KeywordSet(IDLE)`;
 * - a command that interrupts a prompt being spoken starts with [StopSpeech] (barge-in).
 */
class ReviewDialog(private val params: DialogParams = DialogParams(), private val ids: IdGenerator) {

    private val commandNs = params.commandTimeoutMs * MonoNanos.PER_MS

    fun reduce(s: DialogState, e: DialogEvent): DialogTransition {
        val t = when {
            s is Active && e is DialogEvent.Interrupted -> interrupted(s)
            s is Active && e is DialogEvent.Withdrawn -> if (e.report == s.report.id) withdrawn(s) else s.stay()
            else -> when (s) {
                Idle -> idle(e)
                is Announcing -> announcing(s, e)
                is AwaitingCommand -> awaiting(s, e)
                is SlotQuestion -> slotQuestion(s, e)
                is CapturingSlotAnswer -> capturing(s, e)
                is UndoWindow -> undoWindow(s, e)
                is Answering -> answering(s, e)
            }
        }
        return finish(s, e, t)
    }

    // ---- Idle ----------------------------------------------------------------------------------------

    private fun idle(e: DialogEvent): DialogTransition {
        if (e !is DialogEvent.Present) return Idle.stay()
        val r = e.report
        val a = e.attempt
        return when (val p = r.policy) {
            is ReviewPolicy.Implicit -> DialogTransition(Announcing(r, a, AfterSpeech.UNDO), listOf(Earcon(DialogEarcon.CONFIRMED_SOFT), Speak(Prompt.Logged(r.summary))))
            is ReviewPolicy.Explicit -> if (p.offerEscalation == true) announce(r, a, AfterSpeech.ESCALATION) else announce(r, a, AfterSpeech.COMMAND)
            is ReviewPolicy.AskSlot -> announce(r, a, AfterSpeech.COMMAND)
            ReviewPolicy.ScreenOnly -> Idle.with(Speak(Prompt.NotClear), MarkDeferred(r.id, voiceAgain = false), Notify(r.id))
            is ReviewPolicy.AnswerPolicy -> DialogTransition(Answering(r, a, deadline = null), listOf(Speak(Prompt.Answer(r.summary))))
        }
    }

    private fun announce(r: ReviewSubject, attempt: Int, next: AfterSpeech) = DialogTransition(
        Announcing(r, attempt, next),
        listOf(
            Earcon(DialogEarcon.QUESTION),
            Speak(
                when {
                    r.transcriptCheck -> Prompt.Check(r.summary)
                    next == AfterSpeech.ESCALATION -> Prompt.Escalate(r.summary)
                    else -> Prompt.Review(r.summary)
                },
            ),
        ),
    )

    // ---- Announcing ----------------------------------------------------------------------------------

    private fun announcing(s: Announcing, e: DialogEvent): DialogTransition = when (e) {
        is DialogEvent.TtsDone -> afterAnnouncement(s, e.at).stay()
        // Barge-in: handle the command as the state the announcement leads to.
        // A command the target ignores ("details" mid-summary) doesn't cut the summary short.
        is DialogEvent.Command -> {
            val target = afterAnnouncement(s, e.at)
            val t = when (target) {
                is UndoWindow -> undoWindow(target, e)
                is AwaitingCommand -> awaiting(target, e)
                else -> error("unreachable: $target")
            }
            if (t.state == target && t.effects.isEmpty()) s.stay() else t
        }
        else -> s.stay()
    }

    private fun afterAnnouncement(s: Announcing, at: MonoNanos): Active = when (s.next) {
        AfterSpeech.COMMAND -> AwaitingCommand(s.report, s.attempt, at + commandNs)
        AfterSpeech.ESCALATION -> AwaitingCommand(s.report, s.attempt, at + commandNs, escalate = true)
        AfterSpeech.UNDO -> UndoWindow(s.report, s.attempt, at + undoSeconds(s.report) * MonoNanos.PER_SECOND)
    }

    private fun undoSeconds(r: ReviewSubject) =
        ((r.policy as? ReviewPolicy.Implicit)?.undoSeconds ?: params.defaultUndoSeconds).coerceAtLeast(1).toLong()

    // ---- AwaitingCommand (and Escalation) ------------------------------------------------------------

    private fun awaiting(s: AwaitingCommand, e: DialogEvent): DialogTransition = when (e) {
        is DialogEvent.TtsDone -> if (s.deadline == null) s.copy(deadline = e.at + commandNs).stay() else s.stay()
        is DialogEvent.Tick -> if (s.deadline != null && e.at >= s.deadline) timeout(s) else s.stay()
        is DialogEvent.Command -> when (e.role) {
            CommandRole.CONFIRM -> confirm(s.report, implicit = false, escalate = s.escalate)
            CommandRole.CHANGE -> change(s, e.slot)
            // A transcript check has nothing to discard: the screen offers to check or trash the recording.
            CommandRole.CANCEL -> if (s.report.transcriptCheck) deferred(s.report) else discard(s.report, spoken = true)
            CommandRole.REPEAT -> repeat(s)
            CommandRole.LATER -> deferred(s.report)
            CommandRole.DETAILS, CommandRole.CONTINUE, CommandRole.PAUSE -> s.stay()
        }
        else -> s.stay()
    }

    /** 04 §1.3: one shorter re-prompt, then "saved for review". Never confirm or discard on silence. */
    private fun timeout(s: AwaitingCommand): DialogTransition =
        if (s.attempt <= 1) DialogTransition(
            s.copy(attempt = 2, deadline = null),
            listOf(Speak(if (s.report.transcriptCheck) Prompt.CheckAgain else Prompt.ConfirmOrChange(s.escalate))),
        )
        else deferred(s.report)

    private fun repeat(s: AwaitingCommand): DialogTransition =
        if (s.attempt >= params.maxAttempts) deferred(s.report)
        else announce(s.report, s.attempt + 1, if (s.escalate) AfterSpeech.ESCALATION else AfterSpeech.COMMAND)

    private fun change(s: AwaitingCommand, named: String?): DialogTransition {
        val r = s.report
        val slot = pickSlot(r, named)
        return when {
            r.transcriptCheck -> deferred(r, Speak(Prompt.ChangeOnPhone))   // words are corrected on the screen
            !params.slotAnswers -> deferred(r, Speak(Prompt.ChangeOnPhone))
            slot != null -> DialogTransition(SlotQuestion(r, s.attempt, slot, deadline = null), listOf(Speak(Prompt.AskSlot(slot))))
            r.slots.isEmpty() -> deferred(r)                         // nothing to change by voice: the screen
            !s.askedWhichSlot -> DialogTransition(
                s.copy(deadline = null, askedWhichSlot = true), listOf(Speak(Prompt.WhichSlot(r.slots.map { it.label }))),
            )
            else -> deferred(r)                                      // asked once already
        }
    }

    /** "slot known, or only one editable slot" (08 §6.2); AskSlot's slot is what a bare "change" means. */
    private fun pickSlot(r: ReviewSubject, named: String?): SlotChoice? {
        named?.let { n -> r.slots.firstOrNull { it.key == n }?.let { return it } }
        (r.policy as? ReviewPolicy.AskSlot)?.let { p -> r.slots.firstOrNull { it.key == p.slot }?.let { return it } }
        return r.slots.singleOrNull()
    }

    // ---- Slot question and answer --------------------------------------------------------------------

    private fun slotQuestion(s: SlotQuestion, e: DialogEvent): DialogTransition = when (e) {
        is DialogEvent.TtsDone -> if (s.deadline == null) s.copy(deadline = e.at + commandNs).stay() else s.stay()
        is DialogEvent.VadSpeechStart -> if (s.deadline == null) s.stay() else {
            val session = ids.session()
            DialogTransition(
                CapturingSlotAnswer(s.report, s.attempt, s.slot, session, e.at + params.slotAnswerTimeoutMs * MonoNanos.PER_MS),
                listOf(DialogEffect.StartSlotCapture(s.report.id, s.slot.key, session)),
            )
        }
        is DialogEvent.Tick -> if (s.deadline != null && e.at >= s.deadline) deferred(s.report) else s.stay()
        // The answer is free speech: a keyword heard now is part of it, not a command.
        else -> s.stay()
    }

    private fun capturing(s: CapturingSlotAnswer, e: DialogEvent): DialogTransition = when (e) {
        is DialogEvent.SlotAnswerSealed -> if (e.session != s.session) s.stay() else Idle.with(
            Submit(Revision.SlotAudio(ids.revision(), s.report.id, s.report.version, s.slot.key, s.session)),
            Speak(Prompt.GotIt),
        )
        is DialogEvent.SlotAnswerFailed -> if (e.session != s.session) s.stay() else deferred(s.report)
        is DialogEvent.Tick -> if (e.at >= s.deadline) deferred(s.report, CancelSlotCapture(s.session)) else s.stay()
        else -> s.stay()
    }

    // ---- Implicit ------------------------------------------------------------------------------------

    private fun undoWindow(s: UndoWindow, e: DialogEvent): DialogTransition = when (e) {
        is DialogEvent.Tick -> if (e.at >= s.until) confirm(s.report, implicit = true, escalate = false, feedback = false) else s.stay()
        is DialogEvent.Command -> when (e.role) {
            CommandRole.CANCEL -> discard(s.report, spoken = false)
            CommandRole.CONFIRM -> confirm(s.report, implicit = false, escalate = false)
            // Anything else means the user wants a closer look: continue as an explicit review.
            CommandRole.CHANGE, CommandRole.REPEAT, CommandRole.LATER ->
                awaiting(AwaitingCommand(s.report, s.attempt, e.at + commandNs), e)
            CommandRole.DETAILS, CommandRole.CONTINUE, CommandRole.PAUSE -> s.stay()
        }
        else -> s.stay()
    }

    // ---- Answer --------------------------------------------------------------------------------------

    private fun answering(s: Answering, e: DialogEvent): DialogTransition = when (e) {
        is DialogEvent.TtsDone -> if (s.deadline == null) s.copy(deadline = e.at + commandNs).stay() else s.stay()
        is DialogEvent.Tick -> if (s.deadline != null && e.at >= s.deadline) Idle.with(DialogEffect.Answered(s.report.id)) else s.stay()
        is DialogEvent.Command -> when (e.role) {
            CommandRole.DETAILS -> Idle.with(MarkDeferred(s.report.id, voiceAgain = false), Notify(s.report.id), Speak(Prompt.SavedToPhone))
            CommandRole.REPEAT -> if (s.attempt >= params.maxAttempts) Idle.with(DialogEffect.Answered(s.report.id))
                else DialogTransition(s.copy(attempt = s.attempt + 1, deadline = null), listOf(Speak(Prompt.Answer(s.report.summary))))
            CommandRole.CANCEL, CommandRole.LATER -> Idle.with(DialogEffect.Answered(s.report.id))
            // A question is never confirmed as a report (04 §1.4), and has no slots to change.
            CommandRole.CONFIRM, CommandRole.CHANGE, CommandRole.CONTINUE, CommandRole.PAUSE -> s.stay()
        }
        else -> s.stay()
    }

    // ---- Any state -----------------------------------------------------------------------------------

    /** 08 §6.2 "Any | Interrupted": stop talking, leave it for later; it comes back while attempts remain. */
    private fun interrupted(s: Active): DialogTransition {
        val again = s.attempt < params.maxAttempts
        return Idle.with(*listOfNotNull(
            StopSpeech,
            (s as? CapturingSlotAnswer)?.let { CancelSlotCapture(it.session) },
            MarkDeferred(s.report.id, voiceAgain = again),
            if (again) null else Notify(s.report.id),
        ).toTypedArray())
    }

    private fun withdrawn(s: Active) = Idle.with(*listOfNotNull(StopSpeech, (s as? CapturingSlotAnswer)?.let { CancelSlotCapture(it.session) }).toTypedArray())

    // ---- Outcomes ------------------------------------------------------------------------------------

    private fun confirm(r: ReviewSubject, implicit: Boolean, escalate: Boolean, feedback: Boolean = true): DialogTransition {
        val submit = Submit(Revision.Confirm(ids.revision(), r.id, r.version, implicit, escalate, Revision.Via.VOICE))
        return if (feedback) Idle.with(submit, Earcon(DialogEarcon.CONFIRMED), Speak(Prompt.Sent)) else Idle.with(submit)
    }

    private fun discard(r: ReviewSubject, spoken: Boolean): DialogTransition {
        val submit = Submit(Revision.Discard(ids.revision(), r.id, r.version, Revision.Via.VOICE))
        return if (spoken) Idle.with(submit, Earcon(DialogEarcon.DISCARDED), Speak(Prompt.Deleted)) else Idle.with(submit, Earcon(DialogEarcon.DISCARDED))
    }

    /** "Later" and every silence: saved for review on the screen. */
    private fun deferred(r: ReviewSubject, vararg first: DialogEffect) =
        Idle.with(*first, MarkDeferred(r.id, voiceAgain = false), Earcon(DialogEarcon.SAVED_FOR_REVIEW), Notify(r.id))

    private fun finish(from: DialogState, e: DialogEvent, t: DialogTransition): DialogTransition {
        val changed = t.state != from || t.effects.isNotEmpty()
        val bargeIn = e is DialogEvent.Command && changed && from.speaking() && StopSpeech !in t.effects
        val effects = buildList {
            if (bargeIn) add(StopSpeech)
            if (from == Idle && t.state != Idle) add(KeywordSet(DialogKeywords.REVIEW))
            addAll(t.effects)
            if (from != Idle && t.state == Idle) add(KeywordSet(DialogKeywords.IDLE))
        }
        return t.copy(effects = effects)
    }

    private fun DialogState.speaking() = when (this) {
        is Announcing -> true
        is AwaitingCommand -> deadline == null
        is SlotQuestion -> deadline == null
        is Answering -> deadline == null
        else -> false
    }

    private fun DialogState.stay() = DialogTransition(this, emptyList())
    private fun DialogState.with(vararg effects: DialogEffect) = DialogTransition(this, effects.toList())
}
