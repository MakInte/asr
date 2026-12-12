package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.CONTINUE
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.END
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.WAKE
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.quiet
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.speech
import fieldvoice.capture.sdk.state.CaptureState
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
}
