package fieldvoice.capture.sdk.feedback

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.HapticPattern
import fieldvoice.capture.sdk.state.NotifyKind
import org.junit.Test
import kotlin.test.assertEquals

class FeedbackGateTest {
    private val on = FeedbackContext(foreground = true, inCall = false, verbose = true, scoOutput = false)
    private val wake = Effect.Earcon(EarconKind.WAKE)
    private val saved = Effect.Speak("saved", verboseOnly = true)
    private val error = Effect.Speak("save_failed", mapOf("reason" to "disk"))

    @Test
    fun `plays earcons and speech while the service is in the foreground`() {
        assertEquals(Cue.Sound(EarconKind.WAKE, 0), FeedbackGate.decide(wake, on))
        assertEquals(Cue.Say("save_failed", mapOf("reason" to "disk")), FeedbackGate.decide(error, on))
    }

    @Test
    fun `no audio without the foreground service (F5)`() {
        val off = on.copy(foreground = false)
        assertEquals(Cue.Drop("not_foreground"), FeedbackGate.decide(wake, off))
        assertEquals(Cue.Drop("not_foreground"), FeedbackGate.decide(error, off))
    }

    @Test
    fun `no audio during a call, haptics still go`() {
        val call = on.copy(inCall = true)
        assertEquals(Cue.Drop("in_call"), FeedbackGate.decide(wake, call))
        assertEquals(Cue.Drop("in_call"), FeedbackGate.decide(error, call))
        assertEquals(Cue.Buzz(HapticPattern.ONE), FeedbackGate.decide(Effect.Haptic(HapticPattern.ONE), call))
    }

    @Test
    fun `private-only speech never goes to the loudspeaker (E3a)`() {
        val lost = Effect.Speak("earbud_lost", verboseOnly = true, privateOnly = true)
        assertEquals(Cue.Drop("not_private"), FeedbackGate.decide(lost, on.copy(speakerOutput = true)))
        assertEquals(Cue.Say("earbud_lost", emptyMap()), FeedbackGate.decide(lost, on))
        assertEquals(Cue.Say("save_failed", mapOf("reason" to "disk")), FeedbackGate.decide(error, on.copy(speakerOutput = true)))
    }

    @Test
    fun `quiet mode drops verbose speech but never an error's explanation`() {
        val quiet = on.copy(verbose = false)
        assertEquals(Cue.Drop("quiet_mode"), FeedbackGate.decide(saved, quiet))
        assertEquals(Cue.Say("saved", emptyMap()), FeedbackGate.decide(saved, on))
        assertEquals(Cue.Say("save_failed", mapOf("reason" to "disk")), FeedbackGate.decide(error, quiet))
    }

    @Test
    fun `earcons over SCO start after 300 ms of silence`() {
        assertEquals(Cue.Sound(EarconKind.WAKE, 300), FeedbackGate.decide(wake, on.copy(scoOutput = true)))
    }

    @Test
    fun `other effects are not cues`() {
        assertEquals(Cue.Drop("not_a_cue"), FeedbackGate.decide(Effect.Notify(NotifyKind.RECORDING), on))
    }
}
