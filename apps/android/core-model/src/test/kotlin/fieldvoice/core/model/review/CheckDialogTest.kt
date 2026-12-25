package fieldvoice.core.model.review

import fieldvoice.core.model.ReportId
import fieldvoice.core.model.review.DialogFixtures.at
import fieldvoice.core.model.review.DialogState.AwaitingCommand
import fieldvoice.core.model.review.DialogState.Idle
import fieldvoice.core.model.session.CommandRole
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The transcript check read out by the voice review (Rscribe T7.6). */
class CheckDialogTest {
    private val dialog = ReviewDialog(DialogParams(), DialogFixtures.FixedIds())
    private val check = ReviewSubject.check("01JSESSION", "broken cross arm on pole four seven one two")
    private fun awaiting(attempt: Int = 1) = AwaitingCommand(check, attempt, at(6_000))
    private fun cmd(role: CommandRole) = dialog.reduce(awaiting(), DialogEvent.Command(at(1_000), role, null))
    private fun spoken(t: DialogTransition) = t.effects.filterIsInstance<DialogEffect.Speak>().map { it.prompt.text() }

    @Test fun `the id carries the Session and reports are not checks`() {
        assertEquals(ReportId("check:01JSESSION"), check.id)
        assertEquals("01JSESSION", ReviewSubject.checkSession(check.id))
        assertNull(ReviewSubject.checkSession(ReportId("rpt_1")))
        assertTrue(check.transcriptCheck)
        assertTrue(check.slots.isEmpty())
    }

    @Test fun `it reads the words as heard and asks for a confirm or later`() {
        val t = dialog.reduce(Idle, DialogEvent.Present(at(0), check, 1))
        assertEquals(
            listOf("Here's what I heard: broken cross arm on pole four seven one two. Say yes confirm if that's right, or ask me later."),
            spoken(t),
        )
    }

    @Test fun `yes confirm sends it`() {
        val t = cmd(CommandRole.CONFIRM)
        val submit = t.effects.filterIsInstance<DialogEffect.Submit>().single().revision
        assertIs<Revision.Confirm>(submit)
        assertEquals(check.id, submit.reportId)
        assertEquals(listOf("Sent."), spoken(t))
    }

    @Test fun `change leaves it for the screen`() {
        val t = cmd(CommandRole.CHANGE)
        assertEquals(Idle, t.state)
        assertTrue(t.effects.none { it is DialogEffect.Submit })
        assertTrue(DialogEffect.MarkDeferred(check.id, voiceAgain = false) in t.effects)
        assertEquals(listOf("Saved. Change it on your phone."), spoken(t))
    }

    @Test fun `cancel recording discards nothing and leaves it for the screen`() {
        val t = cmd(CommandRole.CANCEL)
        assertTrue(t.effects.none { it is DialogEffect.Submit }, "${t.effects}")
        assertTrue(DialogEffect.MarkDeferred(check.id, voiceAgain = false) in t.effects)
    }

    @Test fun `later saves it for the screen`() {
        val t = cmd(CommandRole.LATER)
        assertTrue(DialogEffect.MarkDeferred(check.id, voiceAgain = false) in t.effects)
        assertTrue(DialogEffect.Notify(check.id) in t.effects)
    }

    @Test fun `silence re-prompts once in the check's words`() {
        val t = dialog.reduce(awaiting(), DialogEvent.Tick(at(6_000)))
        assertEquals(listOf("Say yes confirm, or ask me later."), spoken(t))
    }
}
