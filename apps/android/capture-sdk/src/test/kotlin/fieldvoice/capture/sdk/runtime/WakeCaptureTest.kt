package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.kws.KeywordListener
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.END
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.WAKE
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.quiet
import fieldvoice.capture.sdk.runtime.MarkerRig.Companion.speech
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.Trigger
import fieldvoice.storage.SealResult
import fieldvoice.wakeword.api.ListenEvent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * T3.2 on the JVM: the wake word starts a Session with its pre-roll, through the real ring, controller,
 * reducer, chunk writer and sealer ([MarkerRig]). The real engines are checked on the emulator (`WakeOnDeviceTest`).
 */
class WakeCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `the wake phrase opens a Session within 150 ms of its onset, keeps 250 ms before it, and the end phrase closes it`() {
        // 4 s quiet | 1 s wake phrase (fires at its end) | 4 s report | 1 s end phrase | 6 s quiet (0.7 s to close + the 3 s continue window)
        val wakeOnset = TestAudio.frames(4_000).toLong()
        val endOnset = TestAudio.frames(9_000).toLong()
        val audio = TestAudio.concat(
            quiet(4_000), speech(1_000, WAKE, 990), speech(4_000), speech(1_000, END, 990), quiet(6_000),
        )
        // The engine errs 1 s early, like sherpa's estimate; the VAD's speech start corrects it.
        val rig = MarkerRig(tmp.root, audio)
        val c = rig.controller

        c.startShift(Trigger.APP_BUTTON)
        rig.play(4_800)
        assertIs<CaptureState.Idle>(c.model.value.state, "no wake on quiet")
        rig.play(400)
        val rec = assertIs<CaptureState.Recording>(c.model.value.state)
        assertEquals(Trigger.WAKE_WORD, rec.trigger)
        // 13 T3.2: the start is within ±150 ms of the phrase onset, and the pre-roll keeps the onset.
        val startErrMs = (rec.startFrame.value - wakeOnset) * 1_000 / 16_000
        assertTrue(startErrMs in -150..150, "start error $startErrMs ms")
        assertEquals(250, rec.preRollMs)

        rig.play(10_800)
        assertIs<CaptureState.Idle>(c.model.value.state, "end phrase + quiet closed it, continue window over")

        val r = assertIs<SealResult.Sealed>(rig.sealed[rec.session])
        val m = r.manifest
        assertEquals(Trigger.WAKE_WORD, m.start.trigger)
        assertEquals(EndReason.END_PHRASE, m.end.reason)
        val keepFrom = rec.startFrame.value - 4_000
        assertEquals(keepFrom, m.audio.chunks.first().startFrame, "pre-roll: start − 250 ms")
        assertTrue(keepFrom < wakeOnset, "the phrase onset is kept")
        val pcm = rig.keptPcm(rec.session)
        assertContentEquals(audio.copyOfRange(keepFrom.toInt(), keepFrom.toInt() + pcm.size), pcm, "the kept audio is the ring's")
        assertTrue(m.end.frame > endOnset, "end after the end phrase")

        val events = rig.store.readEvents(rec.session).map { it.body }
        val wake = events.filterIsInstance<EventBody.Wake>().single()
        assertEquals("marker", wake.engine)
        assertTrue(events.any { it is EventBody.SessionStart })
    }

    @Test fun `a listener that throws turns the wake word off once and buttons still record`() {
        var pumps = 0
        val broken = object : KeywordListener {
            override val engineId = "broken"; override val modelId = "broken"
            override fun pump(ring: PcmRing, set: KeywordSetName) =
                if (++pumps == 3) throw UnsatisfiedLinkError("dlopen failed: libsherpa-onnx-jni.so") else emptyList<ListenEvent>()
            override fun close() {}
        }
        val rig = MarkerRig(tmp.root, TestAudio.concat(quiet(2_000), speech(3_000)), seed = 4, listener = broken)
        val c = rig.controller
        c.startShift(Trigger.APP_BUTTON)
        rig.play(2_000)
        assertEquals(3, pumps, "not pumped again after it threw")
        c.recordNow(Trigger.APP_BUTTON)
        rig.play(1_000)
        c.stopRecording(Trigger.APP_BUTTON)
        assertIs<SealResult.Sealed>(rig.sealed.values.single())
        val errors = rig.store.shiftsDir.listFiles()!!.single().readLines().filter { "kws_failed" in it }
        assertEquals(1, errors.size)
    }
}
