package fieldvoice.capture.sdk.state

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.session.CommandContext
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.model.session.VoiceCommandName
import fieldvoice.core.voice.VoiceCommand
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.VoiceCommandKeywords
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Rscribe T8.5: voice commands heard in a report. */
class VoiceCommandReducerTest {
    private val r = CaptureReducer(ReducerFixtures.params, ReducerFixtures.FixedIds())

    private fun recording(trigger: Trigger): CaptureModel {
        val m = ReducerFixtures.model("rec")
        return m.copy(state = (m.state as CaptureState.Recording).copy(trigger = trigger))
    }

    private fun kw(id: String): Keyword =
        (VoiceCommandKeywords.ALL + listOfNotNull(VoiceCommandKeywords.asset("P4417", "pole"))).first { it.id == id }

    private fun heard(m: CaptureModel, id: String, afterMs: Long): Transition = r.reduce(m, CaptureEvent.KeywordDetected(
        ReducerFixtures.at(afterMs),
        Detection(kw(id), score = null, engineId = "sherpa-onnx", modelId = "kws-test", epoch = 0,
            startFrame = FramePos(150_000), endFrame = FramePos(158_000)),
        FramePos(ReducerFixtures.WRITE_POS),
    ))

    private fun Transition.rendered() = effects.mapNotNull(ReducerFixtures::render)

    @Test
    fun `a job command right after the wake phrase puts the report away and is carried out`() {
        val t = heard(recording(Trigger.WAKE_WORD), "command.mark_fixed", 2_000)
        assertIs<CaptureState.Idle>(t.model.state)
        val r = t.rendered()
        assertTrue(r.indexOf("Trash(S1)") in 0 until r.indexOf("Log(voice_command)"), r.toString())
        assertTrue("CloseSession(S1 cancelled end=head)" in r && "Earcon(ACK)" in r && "KeywordSet(idle)" in r, r.toString())
        assertEquals(VoiceCommand.MarkFixed, t.effects.filterIsInstance<Effect.VoiceCommand>().single().command)
        val log = t.effects.filterIsInstance<Effect.Log>().map { it.body }.filterIsInstance<EventBody.VoiceCommand>().single()
        assertEquals(EventBody.VoiceCommand(VoiceCommandName.MARK_FIXED, CommandContext.RECORDING, "command.mark_fixed", null), log)
    }

    @Test
    fun `an ETR carries its minutes`() {
        val t = heard(recording(Trigger.WAKE_WORD), "command.etr_120", 1_000)
        assertEquals(VoiceCommand.Etr(120), t.effects.filterIsInstance<Effect.VoiceCommand>().single().command)
        val log = t.effects.filterIsInstance<Effect.Log>().map { it.body }.filterIsInstance<EventBody.VoiceCommand>().single()
        assertEquals("120", log.value)
    }

    @Test
    fun `a job command later in the report or in one a button opened is the report's own words`() {
        val late = recording(Trigger.WAKE_WORD)
        val t1 = heard(late, "command.mark_in_progress", ReducerFixtures.params.commandWindowMs + 1)
        assertEquals(late, t1.model)
        assertTrue(t1.effects.isEmpty(), t1.effects.toString())
        val button = recording(Trigger.APP_BUTTON)
        val t2 = heard(button, "command.mark_fixed", 500)
        assertEquals(button, t2.model)
        assertTrue(t2.effects.isEmpty(), t2.effects.toString())
    }

    @Test
    fun `take photo and an asset keep the report going, anywhere in it`() {
        for ((id, cmd) in listOf("command.take_photo" to VoiceCommand.TakePhoto, "asset.p4417" to VoiceCommand.Asset("P4417"))) {
            for (trigger in listOf(Trigger.WAKE_WORD, Trigger.APP_BUTTON)) {
                val m = recording(trigger)
                val t = heard(m, id, 30_000)
                assertEquals(m, t.model, id)
                assertEquals(listOf("Log(voice_command)", "VoiceCommand(${cmd.wire})"), t.rendered(), id)
                assertEquals(cmd, t.effects.filterIsInstance<Effect.VoiceCommand>().single().command)
            }
        }
    }

    @Test
    fun `an alert right after the wake phrase is carried out and the report goes on, later it is the report's words`() {
        val m = recording(Trigger.WAKE_WORD)
        val t = heard(m, "command.road_blocked", 1_500)
        assertEquals(m, t.model)
        assertEquals(listOf("Log(voice_command)", "VoiceCommand(road_blocked)"), t.rendered())
        assertTrue(heard(m, "command.flooding", 20_000).effects.isEmpty())
        assertTrue(heard(recording(Trigger.APP_BUTTON), "command.flooding", 1_000).effects.isEmpty())
    }

    @Test
    fun `commands are not heard outside a report`() {
        val idle = ReducerFixtures.model("idle")
        val t = heard(idle, "command.mark_fixed", 100)
        assertTrue(t.effects.none { it is Effect.VoiceCommand }, t.effects.toString())
        assertIs<CaptureState.Idle>(t.model.state)
    }
}
