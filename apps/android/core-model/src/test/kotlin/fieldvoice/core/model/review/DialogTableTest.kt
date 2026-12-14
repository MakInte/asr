package fieldvoice.core.model.review

import fieldvoice.core.model.review.DialogFixtures.ANSWER
import fieldvoice.core.model.review.DialogFixtures.ASK
import fieldvoice.core.model.review.DialogFixtures.EXPLICIT
import fieldvoice.core.model.review.DialogFixtures.HAZARD
import fieldvoice.core.model.review.DialogFixtures.IMPLICIT
import fieldvoice.core.model.review.DialogFixtures.IMPLICIT_8
import fieldvoice.core.model.review.DialogFixtures.NO_SLOTS
import fieldvoice.core.model.review.DialogFixtures.ONE_SLOT
import fieldvoice.core.model.review.DialogFixtures.R
import fieldvoice.core.model.review.DialogFixtures.S1
import fieldvoice.core.model.review.DialogFixtures.SCREEN
import fieldvoice.core.model.review.DialogFixtures.at
import fieldvoice.core.model.review.DialogFixtures.slot
import fieldvoice.core.model.review.DialogState.Announcing
import fieldvoice.core.model.review.DialogState.Answering
import fieldvoice.core.model.review.DialogState.AwaitingCommand
import fieldvoice.core.model.review.DialogState.CapturingSlotAnswer
import fieldvoice.core.model.review.DialogState.Idle
import fieldvoice.core.model.review.DialogState.SlotQuestion
import fieldvoice.core.model.review.DialogState.UndoWindow
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.CommandRole
import fieldvoice.core.model.session.CommandRole.CANCEL
import fieldvoice.core.model.session.CommandRole.CHANGE
import fieldvoice.core.model.session.CommandRole.CONFIRM
import fieldvoice.core.model.session.CommandRole.DETAILS
import fieldvoice.core.model.session.CommandRole.LATER
import fieldvoice.core.model.session.CommandRole.REPEAT
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 08 §6.2's transition table as data (08 §9.1). `row` is the table's row number, counted from the
 * top; `x…` rows are cases the table leaves open. Times are ms from [DialogFixtures.T].
 */
data class DialogCase(val row: String, val from: DialogState, val event: DialogEvent, val to: String, val effects: List<String>) {
    override fun toString() = "row $row: ${DialogFixtures.render(from)} + ${event::class.simpleName}${(event as? DialogEvent.Command)?.let { "(${it.role}${it.slot?.let { s -> " $s" } ?: ""})" } ?: ""}"
}

object DialogTable {
    private fun present(r: ReviewSubject, attempt: Int = 1) = DialogEvent.Present(at(0), r, attempt)
    private fun cmd(role: CommandRole, slot: String? = null, ms: Long = 1_000) = DialogEvent.Command(at(ms), role, slot)
    private fun tick(ms: Long) = DialogEvent.Tick(at(ms))
    private fun tts(ms: Long = 0) = DialogEvent.TtsDone(at(ms))
    private fun interrupted() = DialogEvent.Interrupted(at(1_000), InterruptReason.WAKE)

    private fun awaiting(r: ReviewSubject = EXPLICIT, attempt: Int = 1, escalate: Boolean = false, asked: Boolean = false, speaking: Boolean = false) =
        AwaitingCommand(r, attempt, if (speaking) null else at(6_000), escalate, asked)
    private fun slotQ(r: ReviewSubject = EXPLICIT, speaking: Boolean = false) = SlotQuestion(r, 1, slot(r, "location"), if (speaking) null else at(6_000))
    private fun capturing() = CapturingSlotAnswer(EXPLICIT, 1, slot(EXPLICIT, "location"), S1, at(15_000))
    private fun undo(r: ReviewSubject = IMPLICIT) = UndoWindow(r, 1, at(5_000))

    private const val REVIEW = "Pole 1432 leaning. Oak Avenue. Medium severity. Say yes confirm, change location, or cancel recording."
    private val ENTER = "KeywordSet(REVIEW)"
    private val LEAVE = "KeywordSet(IDLE)"
    private val SENT = listOf("Submit(confirm v3)", "Earcon(CONFIRMED)", "Speak(\"Sent.\")", LEAVE)
    private val DELETED = listOf("Submit(discard v3)", "Earcon(DISCARDED)", "Speak(\"Deleted. You can restore it on your phone for 24 hours.\")", LEAVE)
    private val DEFERRED = listOf("MarkDeferred", "Earcon(SAVED_FOR_REVIEW)", "Notify", LEAVE)
    private const val ANSWER_TEXT = "Hold order tags are red. That's from the Switching Manual, section 4.3. Say more details to save this."
    private const val WHERE = "Speak(\"Where was that? I heard 'Oak Avenue'.\")"

    private fun c(row: String, from: DialogState, e: DialogEvent, to: String, vararg effects: String) = DialogCase(row, from, e, to, effects.toList())
    private fun c(row: String, from: DialogState, e: DialogEvent, to: String, effects: List<String>) = DialogCase(row, from, e, to, effects)

    val cases: List<DialogCase> = listOf(
        // Idle | Present
        c("1", Idle, present(IMPLICIT), "Announcing(a1 UNDO)", ENTER, "Earcon(CONFIRMED_SOFT)", "Speak(\"Streetlight out, Oak and Third. Saved. Say cancel recording to undo.\")"),
        c("2", Idle, present(EXPLICIT), "Announcing(a1 COMMAND)", ENTER, "Earcon(QUESTION)", "Speak(\"$REVIEW\")"),
        c("2", Idle, present(ASK), "Announcing(a1 COMMAND)", ENTER, "Earcon(QUESTION)", "Speak(\"Leak near the lake. Low severity. Say yes confirm, change location, or cancel recording.\")"),
        c("x2", Idle, present(EXPLICIT, attempt = 2), "Announcing(a2 COMMAND)", ENTER, "Earcon(QUESTION)", "Speak(\"$REVIEW\")"),
        c("3", Idle, present(HAZARD), "Announcing(a1 ESCALATION)", ENTER, "Earcon(QUESTION)", "Speak(\"Wire down on Elm Street. Critical severity. Say yes confirm to alert dispatch, change location, or cancel recording.\")"),
        c("4", Idle, present(SCREEN), "Idle", "Speak(\"I didn't catch that clearly. Saved for review on your phone.\")", "MarkDeferred", "Notify"),
        c("5", Idle, present(ANSWER), "Answering(a1 @speaking)", ENTER, "Speak(\"$ANSWER_TEXT\")"),
        c("x0", Idle, tick(10_000), "Idle"),
        c("x0", Idle, interrupted(), "Idle"),

        // Announcing
        c("6", Announcing(EXPLICIT, 1, AfterSpeech.COMMAND), cmd(CONFIRM), "Idle", listOf("StopSpeech") + SENT),
        c("6", Announcing(HAZARD, 1, AfterSpeech.ESCALATION), cmd(CONFIRM), "Idle", "StopSpeech", "Submit(confirm v3 escalate)", "Earcon(CONFIRMED)", "Speak(\"Sent.\")", LEAVE),
        c("6", Announcing(IMPLICIT, 1, AfterSpeech.UNDO), cmd(CANCEL), "Idle", "StopSpeech", "Submit(discard v3)", "Earcon(DISCARDED)", LEAVE),
        c("6", Announcing(EXPLICIT, 1, AfterSpeech.COMMAND), cmd(CHANGE, "location"), "SlotQuestion(location a1 @speaking)", "StopSpeech", WHERE),
        c("x6", Announcing(EXPLICIT, 1, AfterSpeech.COMMAND), cmd(DETAILS), "Announcing(a1 COMMAND)"),
        c("x6", Announcing(EXPLICIT, 1, AfterSpeech.COMMAND), present(HAZARD), "Announcing(a1 COMMAND)"),
        c("7", Announcing(EXPLICIT, 1, AfterSpeech.COMMAND), tts(), "AwaitingCommand(a1 @+6000)"),
        c("7", Announcing(HAZARD, 1, AfterSpeech.ESCALATION), tts(), "AwaitingCommand(a1 @+6000 escalate)"),
        c("x7", Announcing(IMPLICIT, 1, AfterSpeech.UNDO), tts(), "UndoWindow(a1 @+5000)"),
        c("x7", Announcing(IMPLICIT_8, 1, AfterSpeech.UNDO), tts(), "UndoWindow(a1 @+8000)"),
        c("x7", Announcing(EXPLICIT, 1, AfterSpeech.COMMAND), tick(60_000), "Announcing(a1 COMMAND)"),

        // AwaitingCommand / Escalation
        c("8", awaiting(), cmd(CONFIRM), "Idle", SENT),
        c("8", awaiting(HAZARD, escalate = true), cmd(CONFIRM), "Idle", "Submit(confirm v3 escalate)", "Earcon(CONFIRMED)", "Speak(\"Sent.\")", LEAVE),
        c("9", awaiting(), cmd(CHANGE, "location"), "SlotQuestion(location a1 @speaking)", WHERE),
        c("9", awaiting(), cmd(CHANGE, "severity"), "SlotQuestion(severity a1 @speaking)", "Speak(\"What's the severity? I heard 'Medium'.\")"),
        c("9", awaiting(ONE_SLOT), cmd(CHANGE), "SlotQuestion(location a1 @speaking)", WHERE),
        c("9", awaiting(ASK), cmd(CHANGE), "SlotQuestion(location a1 @speaking)", "Speak(\"Where was that? I heard 'near the lake'.\")"),
        c("10", awaiting(), cmd(CHANGE), "AwaitingCommand(a1 @speaking askedWhichSlot)", "Speak(\"Change location, severity, or type?\")"),
        c("x10", awaiting(), cmd(CHANGE, "asset"), "AwaitingCommand(a1 @speaking askedWhichSlot)", "Speak(\"Change location, severity, or type?\")"),
        c("x10", awaiting(asked = true), cmd(CHANGE), "Idle", DEFERRED),
        c("x10", awaiting(NO_SLOTS), cmd(CHANGE), "Idle", DEFERRED),
        c("11", awaiting(), cmd(CANCEL), "Idle", DELETED),
        c("11", awaiting(HAZARD, escalate = true), cmd(CANCEL), "Idle", DELETED),
        c("12", awaiting(), cmd(REPEAT), "Announcing(a2 COMMAND)", "Earcon(QUESTION)", "Speak(\"$REVIEW\")"),
        c("12", awaiting(HAZARD, escalate = true, attempt = 2), cmd(REPEAT), "Announcing(a3 ESCALATION)", "Earcon(QUESTION)", "Speak(\"Wire down on Elm Street. Critical severity. Say yes confirm to alert dispatch, change location, or cancel recording.\")"),
        c("x12", awaiting(attempt = 3), cmd(REPEAT), "Idle", DEFERRED),
        c("13", awaiting(), cmd(LATER), "Idle", DEFERRED),
        c("x13", awaiting(), cmd(DETAILS), "AwaitingCommand(a1 @+6000)"),
        c("x13", awaiting(speaking = true), cmd(CONFIRM), "Idle", listOf("StopSpeech") + SENT),
        c("14", awaiting(), tick(6_000), "AwaitingCommand(a2 @speaking)", "Speak(\"Say yes confirm, or change location.\")"),
        c("14", awaiting(HAZARD, escalate = true), tick(6_000), "AwaitingCommand(a2 @speaking escalate)", "Speak(\"Say yes confirm to alert dispatch, or change location.\")"),
        c("x14", awaiting(), tick(5_999), "AwaitingCommand(a1 @+6000)"),
        c("x14", awaiting(attempt = 2, speaking = true), tts(2_000), "AwaitingCommand(a2 @+8000)"),
        c("x14", awaiting(attempt = 2, speaking = true), tick(60_000), "AwaitingCommand(a2 @speaking)"),
        c("x14", awaiting(), tts(2_000), "AwaitingCommand(a1 @+6000)"),
        c("15", awaiting(attempt = 2), tick(6_000), "Idle", DEFERRED),
        c("15", awaiting(HAZARD, attempt = 2, escalate = true), tick(6_000), "Idle", DEFERRED),

        // Slot question and answer
        c("16", slotQ(), DialogEvent.VadSpeechStart(at(500)), "CapturingSlotAnswer(location S1 @+15500)", "StartSlotCapture(location S1)"),
        c("x16", slotQ(speaking = true), DialogEvent.VadSpeechStart(at(500)), "SlotQuestion(location a1 @speaking)"),
        c("x16", slotQ(speaking = true), tts(1_000), "SlotQuestion(location a1 @+7000)"),
        c("x16", slotQ(), cmd(CANCEL), "SlotQuestion(location a1 @+6000)"),
        c("x16", slotQ(), cmd(CONFIRM), "SlotQuestion(location a1 @+6000)"),
        c("17", capturing(), DialogEvent.SlotAnswerSealed(at(3_000), S1), "Idle", "Submit(slot_audio v3 location S1)", "Speak(\"Got it, updating.\")", LEAVE),
        c("x17", capturing(), DialogEvent.SlotAnswerSealed(at(3_000), SessionId("01J00000000000000000000009")), "CapturingSlotAnswer(location S1 @+15000)"),
        c("x17", capturing(), DialogEvent.SlotAnswerFailed(at(3_000), S1), "Idle", DEFERRED),
        c("x17", capturing(), tick(15_000), "Idle", listOf("CancelSlotCapture(S1)") + DEFERRED),
        c("x17", capturing(), cmd(CANCEL), "CapturingSlotAnswer(location S1 @+15000)"),
        c("18", slotQ(), tick(6_000), "Idle", DEFERRED),
        c("x18", slotQ(speaking = true), tick(60_000), "SlotQuestion(location a1 @speaking)"),

        // Implicit undo window
        c("19", undo(), cmd(CANCEL, ms = 4_999), "Idle", "Submit(discard v3)", "Earcon(DISCARDED)", LEAVE),
        c("x19", undo(), cmd(CONFIRM), "Idle", SENT),
        c("x19", undo(), cmd(CHANGE), "SlotQuestion(location a1 @speaking)", WHERE),
        c("x19", undo(), cmd(REPEAT), "Announcing(a2 COMMAND)", "Earcon(QUESTION)", "Speak(\"Streetlight out, Oak and Third. Saved. Say yes confirm, change location, or cancel recording.\")"),
        c("x19", undo(), cmd(LATER), "Idle", DEFERRED),
        c("x19", undo(), cmd(DETAILS), "UndoWindow(a1 @+5000)"),
        c("20", undo(), tick(5_000), "Idle", "Submit(confirm v3 implicit)", LEAVE),
        c("x20", undo(), tick(4_999), "UndoWindow(a1 @+5000)"),
        c("x20", undo(), tts(), "UndoWindow(a1 @+5000)"),

        // Answer
        c("x5", Answering(ANSWER, 1, null), tts(3_000), "Answering(a1 @+9000)"),
        c("x5", Answering(ANSWER, 1, at(6_000)), tick(6_000), "Idle", "Answered", LEAVE),
        c("x5", Answering(ANSWER, 1, at(6_000)), cmd(DETAILS), "Idle", "MarkDeferred", "Notify", "Speak(\"Saved to your phone.\")", LEAVE),
        c("x5", Answering(ANSWER, 1, null), cmd(DETAILS), "Idle", "StopSpeech", "MarkDeferred", "Notify", "Speak(\"Saved to your phone.\")", LEAVE),
        c("x5", Answering(ANSWER, 1, at(6_000)), cmd(CONFIRM), "Answering(a1 @+6000)"),
        c("x5", Answering(ANSWER, 1, at(6_000)), cmd(CHANGE), "Answering(a1 @+6000)"),
        c("x5", Answering(ANSWER, 1, at(6_000)), cmd(LATER), "Idle", "Answered", LEAVE),
        c("x5", Answering(ANSWER, 1, at(6_000)), cmd(REPEAT), "Answering(a2 @speaking)", "Speak(\"$ANSWER_TEXT\")"),
        c("x5", Answering(ANSWER, 3, at(6_000)), cmd(REPEAT), "Idle", "Answered", LEAVE),

        // Any | Interrupted
        c("21", Announcing(EXPLICIT, 1, AfterSpeech.COMMAND), interrupted(), "Idle", "StopSpeech", "MarkDeferred(voiceAgain)", LEAVE),
        c("21", awaiting(attempt = 3), interrupted(), "Idle", "StopSpeech", "MarkDeferred", "Notify", LEAVE),
        c("21", capturing(), interrupted(), "Idle", "StopSpeech", "CancelSlotCapture(S1)", "MarkDeferred(voiceAgain)", LEAVE),
        c("21", undo(), interrupted(), "Idle", "StopSpeech", "MarkDeferred(voiceAgain)", LEAVE),
        c("21", Answering(ANSWER, 1, null), DialogEvent.Interrupted(at(1_000), InterruptReason.CALL), "Idle", "StopSpeech", "MarkDeferred(voiceAgain)", LEAVE),

        // Withdrawn (08 §6.2 `Cancelled`)
        c("x21", awaiting(), DialogEvent.Withdrawn(at(1_000), R), "Idle", "StopSpeech", LEAVE),
        c("x21", capturing(), DialogEvent.Withdrawn(at(1_000), R), "Idle", "StopSpeech", "CancelSlotCapture(S1)", LEAVE),
        c("x21", awaiting(), DialogEvent.Withdrawn(at(1_000), ReportId("R2")), "AwaitingCommand(a1 @+6000)"),
    )
}

@RunWith(Parameterized::class)
class DialogTableTest(private val c: DialogCase) {

    @Test fun transition() {
        val t = ReviewDialog(DialogParams(), DialogFixtures.FixedIds()).reduce(c.from, c.event)
        assertEquals(c.to, DialogFixtures.render(t.state), "$c: state")
        assertEquals(c.effects, t.effects.map(DialogFixtures::render), "$c: effects")
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<DialogCase> = DialogTable.cases
    }
}

class DialogTableCoverageTest {
    /** 08 §6.2's rows, numbered from the top, read from the doc so a row added there fails here. */
    private fun specRows(): Int {
        val schemas = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
        val doc = File(schemas.parentFile, "docs/android-research/08-android-app-model.md").readLines()
        val start = doc.indexOfFirst { it.startsWith("### 6.2 Voice dialog state machine") }
        val end = doc.withIndex().first { it.index > start && it.value.startsWith("The **grammar**") }.index
        return doc.subList(start, end).count { it.startsWith("| ") && !it.startsWith("| From ") }
    }

    @Test fun `every 08 §6-2 row has at least one case`() {
        val n = specRows()
        assertEquals(21, n, "08 §6.2 changed: update DialogTable and this check")
        val covered = DialogTable.cases.map { it.row }.toSet()
        assertEquals(emptySet(), (1..n).map { it.toString() }.toSet() - covered, "rows without a case")
        val extras = covered.filter { it.toIntOrNull() == null }
        assertTrue(extras.all { it.startsWith("x") }, "unknown row ids: $extras")
    }

    @Test fun `no two cases are the same`() {
        val dup = DialogTable.cases.groupBy { it.from to it.event }.filterValues { it.size > 1 }
        assertEquals(emptyMap(), dup.mapValues { (_, v) -> v.map { it.row } }, "duplicate cases")
    }
}

/** [DialogParams.slotAnswers] off (T4.4, until the slot-answer recording exists): "change" goes to the screen. */
class SlotAnswersOffTest {
    private val dialog = ReviewDialog(DialogParams(slotAnswers = false), DialogFixtures.FixedIds())
    private val deferred = listOf("Speak(\"Saved. Change it on your phone.\")", "MarkDeferred", "Earcon(SAVED_FOR_REVIEW)", "Notify", "KeywordSet(IDLE)")

    @Test fun `change location defers with the phone prompt`() {
        val t = dialog.reduce(AwaitingCommand(EXPLICIT, 1, at(6_000)), DialogEvent.Command(at(1_000), CHANGE, "location"))
        assertEquals("Idle", DialogFixtures.render(t.state))
        assertEquals(deferred, t.effects.map(DialogFixtures::render))
    }

    @Test fun `change during an undo window defers too, and never confirms`() {
        val t = dialog.reduce(UndoWindow(IMPLICIT, 1, at(5_000)), DialogEvent.Command(at(1_000), CHANGE, "location"))
        assertEquals(deferred, t.effects.map(DialogFixtures::render))
    }
}
