package fieldvoice.core.model.review

import fieldvoice.core.model.IdGenerator
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId

/** Named subjects and canonical strings for states and effects, so a table row reads like 08 §6.2. */
object DialogFixtures {
    val T = MonoNanos(100 * MonoNanos.PER_SECOND)
    fun at(ms: Long) = T + ms * MonoNanos.PER_MS

    val R = ReportId("R1")
    val S1 = SessionId("01J00000000000000000000001")
    val REV = RevisionId("01J00000000000000000000REV")

    /** Every slot-answer session is S1, every revision REV: one of each per transition at most. */
    class FixedIds : IdGenerator {
        override fun session() = S1
        override fun shift() = ShiftId("01J000000000000000000000SH")
        override fun revision() = REV
    }

    private val LOCATION = SlotChoice("location", "Location", "Oak Avenue")
    private val SEVERITY = SlotChoice("severity", "Severity", "Medium")
    private val TYPE = SlotChoice("type", "Type", "Pole leaning")

    private fun subject(summary: String, policy: ReviewPolicy, slots: List<SlotChoice>) = ReviewSubject(R, 3, summary, policy, slots)

    val EXPLICIT = subject("Pole 1432 leaning. Oak Avenue. Medium severity.", ReviewPolicy.Explicit(), listOf(LOCATION, SEVERITY, TYPE))
    val ONE_SLOT = subject("Pole 1432 leaning. Oak Avenue.", ReviewPolicy.Explicit(), listOf(LOCATION))
    val NO_SLOTS = subject("Daily log saved.", ReviewPolicy.Explicit(), emptyList())
    val HAZARD = subject("Wire down on Elm Street. Critical severity.", ReviewPolicy.Explicit(offerEscalation = true), listOf(LOCATION, SEVERITY))
    val ASK = subject("Leak near the lake. Low severity.", ReviewPolicy.AskSlot("location", "near the lake"),
        listOf(SlotChoice("location", "Location", "near the lake"), SEVERITY))
    val IMPLICIT = subject("Streetlight out, Oak and Third. Saved", ReviewPolicy.Implicit(), listOf(LOCATION))
    val IMPLICIT_8 = subject("Streetlight out, Oak and Third. Saved", ReviewPolicy.Implicit(undoSeconds = 8), listOf(LOCATION))
    val SCREEN = subject("Something about a pole.", ReviewPolicy.ScreenOnly, listOf(LOCATION))
    val ANSWER = subject("Hold order tags are red. That's from the Switching Manual, section 4.3.", ReviewPolicy.AnswerPolicy("Switching Manual 4.3"), emptyList())

    fun slot(r: ReviewSubject, key: String) = r.slots.first { it.key == key }

    private fun rel(t: MonoNanos?) = if (t == null) "@speaking" else "@+${(t - T) / MonoNanos.PER_MS}"

    fun render(s: DialogState): String = when (s) {
        DialogState.Idle -> "Idle"
        is DialogState.Announcing -> "Announcing(a${s.attempt} ${s.next})"
        is DialogState.AwaitingCommand -> "AwaitingCommand(a${s.attempt} ${rel(s.deadline)}" +
            (if (s.escalate) " escalate" else "") + (if (s.askedWhichSlot) " askedWhichSlot" else "") + ")"
        is DialogState.SlotQuestion -> "SlotQuestion(${s.slot.key} a${s.attempt} ${rel(s.deadline)})"
        is DialogState.CapturingSlotAnswer -> "CapturingSlotAnswer(${s.slot.key} ${sid(s.session)} ${rel(s.deadline)})"
        is DialogState.UndoWindow -> "UndoWindow(a${s.attempt} ${rel(s.until)})"
        is DialogState.Answering -> "Answering(a${s.attempt} ${rel(s.deadline)})"
    }

    private fun sid(s: SessionId) = if (s == S1) "S1" else s.value

    fun render(e: DialogEffect): String = when (e) {
        is DialogEffect.Speak -> "Speak(\"${e.prompt.text()}\")"
        DialogEffect.StopSpeech -> "StopSpeech"
        is DialogEffect.Earcon -> "Earcon(${e.earcon})"
        is DialogEffect.KeywordSet -> "KeywordSet(${e.set})"
        is DialogEffect.StartSlotCapture -> "StartSlotCapture(${e.slot} ${sid(e.session)})"
        is DialogEffect.CancelSlotCapture -> "CancelSlotCapture(${sid(e.session)})"
        is DialogEffect.Submit -> "Submit(${render(e.revision)})"
        is DialogEffect.MarkDeferred -> if (e.voiceAgain) "MarkDeferred(voiceAgain)" else "MarkDeferred"
        is DialogEffect.Notify -> "Notify"
        is DialogEffect.Answered -> "Answered"
    }

    private fun render(r: Revision): String {
        check(r.id == REV && r.reportId == R) { "unexpected ids in $r" }
        return when (r) {
            is Revision.Confirm -> {
                check(r.via == Revision.Via.VOICE)
                "confirm v${r.baseVersion}" + (if (r.implicit) " implicit" else "") + (if (r.escalate) " escalate" else "")
            }
            is Revision.Discard -> "discard v${r.baseVersion}"
            is Revision.SlotAudio -> "slot_audio v${r.baseVersion} ${r.slot} ${sid(r.session)}"
            is Revision.FieldEdit, is Revision.PinMove, is Revision.WordFix -> error("the voice dialog made a screen edit: $r")
        }
    }
}
