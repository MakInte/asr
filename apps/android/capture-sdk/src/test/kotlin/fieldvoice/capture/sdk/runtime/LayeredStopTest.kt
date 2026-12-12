package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.CONTINUE
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.END
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.WAKE
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.quiet
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.speech
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.RecPhase
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.Trigger
import fieldvoice.storage.SealResult
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * T3.3, the layered stop, through the real controller ([MarkerRig]): whichever comes first of the end
 * phrase plus 0.7 s of silence, the silence knock then auto-stop, the length cap, or a button; and
 * "continue" within 3 s reopens the same Session.
 */
class LayeredStopTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun MarkerRig.session(): SessionId = sealed.keys.single()

    /** Every chunk holds exactly the ring's audio at its frames. */
    private fun MarkerRig.assertChunksAreTheRings(id: SessionId) {
        val m = (sealed.getValue(id) as SealResult.Sealed).manifest
        val root = store.dir(id).root
        m.audio.chunks.forEach { c ->
            val pcm = FlacDecoder.decode(File(root, c.file).readBytes()).pcm16()
            assertContentEquals(audio.copyOfRange(c.startFrame.toInt(), (c.startFrame + c.frames).toInt()), pcm, "chunk ${c.seq}")
        }
        assertEquals((1..m.audio.chunks.size).toList(), m.audio.chunks.map { it.seq }, "seq carries on")
    }

    @Test fun `continue within 3 s reopens the same Session and the next end closes it`() {
        // 2 s quiet | wake | 3 s report | end phrase (ends 7 s) | 2 s quiet | "continue" (ends 9.5 s) | 3 s report | end phrase | 6 s quiet
        val audio = TestAudio.concat(
            quiet(2_000), speech(1_000, WAKE, 990), speech(3_000), speech(1_000, END, 990), quiet(2_000),
            speech(500, CONTINUE, 490), speech(3_000), speech(1_000, END, 990), quiet(6_000),
        )
        val rig = MarkerRig(tmp.root, audio)
        val c = rig.controller
        c.startShift(Trigger.APP_BUTTON)
        rig.play(8_000)
        val closing = assertIs<CaptureState.Closing>(c.model.value.state, "end phrase + 0.7 s quiet")
        assertEquals(EndReason.END_PHRASE, closing.reason)
        rig.play(1_800)
        val rec = assertIs<CaptureState.Recording>(c.model.value.state, "continue reopened it")
        assertEquals(closing.rec.session, rec.session)
        rig.play(10_400)
        assertIs<CaptureState.Idle>(c.model.value.state)

        val id = rig.session()
        val m = (rig.sealed.getValue(id) as SealResult.Sealed).manifest
        assertEquals(EndReason.END_PHRASE, m.end.reason)
        assertTrue(m.end.frame > TestAudio.frames(13_500), "the second end phrase closed it")
        rig.assertChunksAreTheRings(id)
        val events = rig.store.readEvents(id).map { it.body }
        assertEquals(2, events.count { it is EventBody.End })
        val cont = events.filterIsInstance<EventBody.Continue>().single()
        assertEquals("continue.continue", cont.keywordId)
    }

    private fun ms(frames: Long) = frames * 1_000 / 16_000

    @Test fun `an end phrase said mid-sentence does not stop the report, even at the next pause`() {
        // wake | 2 s report | "…stop recording the hours from yesterday…" (phrase ends 4.5 s, speech runs on to 7 s) |
        // 1.5 s pause | 2 s more | button
        val audio = TestAudio.concat(
            quiet(1_000), speech(1_000, WAKE, 990), speech(2_000), speech(3_000, END, 500), quiet(1_500), speech(2_000), quiet(1_000),
        )
        val rig = MarkerRig(tmp.root, audio)
        val c = rig.controller
        c.startShift(Trigger.APP_BUTTON)
        rig.play(8_400)
        val rec = assertIs<CaptureState.Recording>(c.model.value.state, "the pause after a mid-sentence end phrase is not an end")
        assertEquals(RecPhase.Active, rec.phase)
        rig.play(2_600)
        c.stopRecording(Trigger.APP_BUTTON)

        val id = rig.session()
        assertEquals(EndReason.BUTTON, (rig.sealed.getValue(id) as SealResult.Sealed).manifest.end.reason)
        val events = rig.store.readEvents(id).map { it.body }
        assertEquals(1, events.count { it is EventBody.EndCandidate })
        assertEquals(1, events.count { it is EventBody.EndRejected })
        rig.assertChunksAreTheRings(id)
    }

    @Test fun `an end phrase followed by a short breath and more speech does not stop the report`() {
        val audio = TestAudio.concat(
            quiet(1_000), speech(1_000, WAKE, 990), speech(2_000), speech(1_000, END, 990), quiet(400), speech(2_000), quiet(1_500),
        )
        val rig = MarkerRig(tmp.root, audio)
        rig.controller.startShift(Trigger.APP_BUTTON)
        rig.play(8_800)
        assertIs<CaptureState.Recording>(rig.controller.model.value.state)
        rig.controller.stopRecording(Trigger.APP_BUTTON)
        val events = rig.store.readEvents(rig.session()).map { it.body }
        assertEquals(1, events.count { it is EventBody.EndRejected })
    }

    @Test fun `a missed end word - knock 8 s after the speech, speech after it carries on, auto-stop 20 s after the next knock`() {
        // wake | 3 s report (speech ends 6 s) | 10 s quiet | 2 s more (16–18 s) | 34 s quiet (28 s, then the continue window)
        val audio = TestAudio.concat(
            quiet(2_000), speech(1_000, WAKE, 990), speech(3_000), quiet(10_000), speech(2_000), quiet(34_000),
        )
        val rig = MarkerRig(tmp.root, audio)
        val c = rig.controller
        c.startShift(Trigger.APP_BUTTON)
        rig.play(52_000)
        assertIs<CaptureState.Idle>(c.model.value.state)

        val knocks = rig.cues.filter { it.second == Effect.Earcon(EarconKind.KNOCK) }.map { ms(it.first) }
        assertEquals(2, knocks.size, "a knock after each quiet stretch: $knocks")
        assertTrue(knocks[0] - 6_000 in 8_000..8_800, "first knock ${knocks[0] - 6_000} ms after the speech")
        assertTrue(knocks[1] - 18_000 in 8_000..8_800, "second knock ${knocks[1] - 18_000} ms after the speech")
        val stop = ms(rig.cues.single { it.second == Effect.Earcon(EarconKind.STOP) }.first)
        assertTrue(stop - 18_000 in 28_000..28_800, "auto-stop ${stop - 18_000} ms after the speech")
        assertTrue(rig.cues.any { it.second == Effect.Speak("stopped_after_pause") })

        val id = rig.session()
        val m = (rig.sealed.getValue(id) as SealResult.Sealed).manifest
        assertEquals(EndReason.SILENCE_TIMEOUT, m.end.reason)
        assertTrue(m.end.frame >= TestAudio.frames(18_000), "the speech after the first knock is in the same report")
        rig.assertChunksAreTheRings(id)
    }

    @Test fun `the length cap stops a report that never goes quiet`() {
        val audio = TestAudio.concat(quiet(1_000), speech(1_000, WAKE, 990), speech(8_000))
        val rig = MarkerRig(tmp.root, audio, CaptureParams(vad = true, maxDurationMs = 5_000))
        rig.controller.startShift(Trigger.APP_BUTTON)
        rig.play(9_000)
        val m = (rig.sealed.getValue(rig.session()) as SealResult.Sealed).manifest
        assertEquals(EndReason.MAX_DURATION, m.end.reason)
        assertTrue(m.durationMs!! in 5_000L..5_250L, "capped at ${m.durationMs} ms")
    }
}
