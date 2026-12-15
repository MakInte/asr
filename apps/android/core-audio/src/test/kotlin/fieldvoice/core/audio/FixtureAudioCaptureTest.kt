package fieldvoice.core.audio

import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.Injection
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.fixture.Wav
import fieldvoice.core.model.FrameTimeline
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.GapCause
import fieldvoice.core.model.session.MicCause
import fieldvoice.core.model.session.RouteReason
import fieldvoice.core.model.session.SessionEvent
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BLOCK_NS = 40 * MonoNanos.PER_MS // 640 frames

class FixtureAudioCaptureTest {
    private val clock = VirtualClock()
    private val t0 = clock.mono()

    private inline fun <reified T : AudioSignal> FixtureAudioCapture.log(): List<T> = signalLog.filterIsInstance<T>()

    // ---- epochs -------------------------------------------------------------------------------

    @Test fun `start opens epoch 0, restart opens a new epoch with positions from 0`() {
        val cap = FixtureAudioCapture(clock, TestAudio.sine(10_000))
        val e0 = cap.start(reason = EpochReason.SHIFT_START)
        assertEquals(0, e0.index)
        assertEquals(e0, cap.epoch.value)
        assertEquals(clock.bootCount(), e0.bootCount)
        cap.runFor(2_000)
        assertEquals(32_000L, cap.ring.writePos().value)

        cap.restart(EpochReason.RESUME)
        assertEquals(1, cap.epoch.value!!.index)
        assertEquals(0L, cap.ring.writePos().value)
        assertEquals(cap.epoch.value, cap.ring.epoch)
        cap.runFor(1_000)
        cap.restart(EpochReason.ROUTE)

        val starts = cap.log<AudioSignal.EpochStarted>()
        assertEquals(listOf(0, 1, 2), starts.map { it.epoch })
        assertEquals(listOf(EpochReason.SHIFT_START, EpochReason.RESUME, EpochReason.ROUTE), starts.map { it.reason })
        assertEquals(t0 + 3_000 * MonoNanos.PER_MS, starts[2].at)

        cap.stop()
        assertNull(cap.epoch.value)
        assertFalse(cap.isRunning)
        assertEquals(0L, cap.ring.writePos().value)
    }

    @Test fun `audio_epoch event carries source, device type and reason`() {
        val cap = FixtureAudioCapture(clock, TestAudio.sine(1_000))
        cap.start(CaptureConfig(source = AudioSourceKind.UNPROCESSED))
        val body = AudioEvents.bodies(cap.log<AudioSignal.EpochStarted>().single()).single()
        assertEquals(
            EventBody.AudioEpochStart(0, 16_000, fieldvoice.core.model.session.AudioSource.UNPROCESSED,
                fieldvoice.core.model.session.DeviceType.BUILTIN, EpochReason.SHIFT_START),
            body,
        )
    }

    // ---- anchors ------------------------------------------------------------------------------

    @Test fun `anchors at epoch start then every 5 s on the mono clock`() {
        val cap = FixtureAudioCapture(clock, TestAudio.sine(21_000))
        cap.start()
        cap.runToEnd()
        val anchors = cap.log<AudioSignal.Anchor>()
        // first read (40 ms), then each time ≥ 5 s have passed since the last: 5.04, 10.04, 15.04, 20.04 s
        assertEquals(listOf(640L, 80_640L, 160_640L, 240_640L, 320_640L), anchors.map { it.readFrames })
        anchors.forEach { a ->
            assertEquals(a.readFrames, a.framePos)
            assertEquals(t0 + a.readFrames * 62_500L, a.at) // virtual clock advances with the audio
            assertEquals(0, a.epoch)
        }
        // an anchor pins frame ↔ mono exactly (T1.1 FrameTimeline)
        val tl = FrameTimeline.of(SessionEvent(1, anchors[2].at.value, 1, AudioEvents.bodies(anchors[2]).single()))
        assertEquals(t0 + 1_000 * MonoNanos.PER_MS, tl.monoAt(FramePos(16_000)))
    }

    @Test fun `scripted latency, forced anchors and requestAnchor`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.sine(4_000), anchorLatencyFrames = 160,
            script = listOf(Injection.Anchor(atMs = 1_000)),
        )
        cap.start()
        cap.runFor(2_000)
        cap.requestAnchor()
        cap.runFor(40)
        val anchors = cap.log<AudioSignal.Anchor>()
        assertEquals(listOf(640L, 16_640L, 32_640L), anchors.map { it.readFrames })
        anchors.forEach { a ->
            assertEquals(a.readFrames - 160, a.framePos)
            assertEquals(t0 + a.framePos * 62_500L, a.at, "nanoTime is when framePos was captured")
        }
        // the cadence restarts from the forced anchor
        cap.runToEnd()
        assertEquals(3, cap.log<AudioSignal.Anchor>().size)
    }

    @Test fun `each new epoch anchors again at once`() {
        val cap = FixtureAudioCapture(clock, TestAudio.sine(3_000))
        cap.start()
        cap.runFor(1_000)
        cap.restart(EpochReason.MANUAL)
        cap.runFor(40)
        assertEquals(listOf(0 to 640L, 1 to 640L), cap.log<AudioSignal.Anchor>().map { it.epoch to it.framePos })
    }

    // ---- read errors --------------------------------------------------------------------------

    @Test fun `read error emits a gap, ends the epoch and opens a new one`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.counting(6_000),
            script = listOf(Injection.ReadError(atMs = 2_000, code = -6, lostMs = 200)),
        )
        cap.start()
        val reader = cap.ring.openAnalysisCursor("kws")
        cap.runFor(2_000)
        assertEquals(0, cap.epoch.value!!.index)
        cap.runFor(40)

        val err = cap.log<AudioSignal.ReadError>().single()
        assertEquals(AudioSignal.ReadError(err.at, 0, 32_000, -6), err)
        assertEquals(listOf(EventBody.Gap(0, 32_000, GapCause.READ_ERROR)), AudioEvents.bodies(err))

        val e1 = cap.log<AudioSignal.EpochStarted>().last()
        assertEquals(1, e1.epoch)
        assertEquals(EpochReason.READ_ERROR, e1.reason)
        assertEquals(EpochReason.READ_ERROR, (AudioEvents.bodies(e1).single() as EventBody.AudioEpochStart).reason)
        // 200 ms were lost; the new epoch starts at fixture frame 35 200, ring frame 0
        assertEquals(t0 + 2_200 * MonoNanos.PER_MS, e1.at)
        val buf = ShortArray(640)
        assertEquals(PcmRing.EPOCH_ENDED, reader.read(buf))
        val r1 = cap.ring.openAnalysisCursor("kws", from = FramePos(0))
        assertEquals(640, r1.read(buf))
        assertEquals(35_200.toShort(), buf[0])
        // signal order: error, then the new epoch
        val i = cap.signalLog.indexOf(err)
        assertIs<AudioSignal.EpochStarted>(cap.signalLog[i + 1])
    }

    // ---- zero run / silencing / calls ------------------------------------------------------------

    @Test fun `injected zero run gives mic_state and a gap pair`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.concat(TestAudio.sine(2_000), TestAudio.sine(8_000)),
            script = listOf(Injection.ZeroRun(fromMs = 3_000, toMs = 7_000)),
        )
        cap.start()
        cap.runToEnd()
        val runs = cap.log<AudioSignal.ZeroRun>()
        assertEquals(2, runs.size)
        assertEquals(48_000L, runs[0].startFrame)
        assertFalse(runs[0].ended)
        assertEquals(t0 + 6_000 * MonoNanos.PER_MS, runs[0].at, "reported once 3 s of zeros are in")
        assertTrue(runs[1].ended)
        assertEquals(112_000L, runs[1].endFrame)
        assertEquals(64_000L, runs[1].frames)
        assertEquals(
            listOf(EventBody.MicState(true, MicCause.ZERO_RUN), EventBody.Gap(0, 48_000, GapCause.ZERO)),
            AudioEvents.bodies(runs[0]),
        )
        assertEquals(
            listOf(EventBody.MicState(false, MicCause.ZERO_RUN), EventBody.Gap(0, 48_000, GapCause.ZERO, 112_000)),
            AudioEvents.bodies(runs[1]),
        )
    }

    @Test fun `quiet but non-zero audio and short zero stretches produce nothing`() {
        val audio = TestAudio.concat(TestAudio.quietNonZero(30_000, maxAmplitude = 1), TestAudio.zeros(2_960), TestAudio.sine(500))
        val cap = FixtureAudioCapture(clock, audio, script = listOf(Injection.ZeroRun(10_000, 12_990)))
        cap.start()
        cap.runToEnd()
        assertEquals(emptyList(), cap.log<AudioSignal.ZeroRun>())
    }

    @Test fun `zeros during a call do not count`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.sine(20_000),
            script = listOf(Injection.ZeroRun(2_000, 12_000), Injection.Call(1_000, 13_000)),
        )
        cap.start()
        cap.runToEnd()
        assertEquals(emptyList(), cap.log<AudioSignal.ZeroRun>())
    }

    @Test fun `client silencing is reported, and its zeros are not also a zero run`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.sine(12_000),
            script = listOf(Injection.ClientSilenced(fromMs = 2_000, toMs = 8_000)),
        )
        cap.start()
        cap.runToEnd()
        val s = cap.log<AudioSignal.ClientSilenced>()
        assertEquals(listOf(true, false), s.map { it.silenced })
        assertEquals(32_000L, s[0].frame)
        assertEquals(128_000L, s[1].frame)
        assertEquals(32_000L, s[1].sinceFrame)
        assertEquals(emptyList(), cap.log<AudioSignal.ZeroRun>())
        assertEquals(
            listOf(EventBody.MicState(false, MicCause.CLIENT_SILENCED), EventBody.Gap(0, 32_000, GapCause.SILENCED, 128_000)),
            AudioEvents.bodies(s[1]),
        )
    }

    @Test fun `an epoch end closes open outages`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.sine(10_000),
            script = listOf(Injection.ZeroRun(1_000, 10_000), Injection.ClientSilenced(5_000, 10_000)),
        )
        cap.start()
        cap.runFor(4_480)
        cap.restart(EpochReason.MANUAL)
        val run = cap.log<AudioSignal.ZeroRun>()
        assertEquals(listOf(false, true), run.map { it.ended })
        assertTrue(run[1].byEpochEnd)
        assertEquals(71_680L, run[1].endFrame)
        assertEquals(0, run[1].epoch)
        cap.runToEnd()
        val sil = cap.log<AudioSignal.ClientSilenced>()
        // silenced from 5 s into epoch 1 (ring frame 8 320); closed by stop()
        cap.stop()
        val all = cap.log<AudioSignal.ClientSilenced>()
        assertEquals(listOf(true), sil.map { it.silenced })
        assertEquals(listOf(true, false), all.map { it.silenced })
        assertTrue(all[1].byEpochEnd)
        assertEquals(1, all[1].epoch)
    }

    @Test fun `route change becomes a route_change event`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.sine(3_000),
            script = listOf(
                Injection.RouteChanged(1_000, MicRoute.BluetoothSco("00:11:22:33:44:55", "Bob's buds")),
                Injection.RouteChanged(2_000, MicRoute.BuiltIn, RouteReason.REPINNED_BUILTIN),
            ),
        )
        cap.start()
        cap.runToEnd()
        val r = cap.log<AudioSignal.RouteChanged>()
        assertEquals(
            listOf(
                EventBody.RouteChange("builtin", "bt_sco", RouteReason.ROUTING_CALLBACK),
                EventBody.RouteChange("bt_sco", "builtin", RouteReason.REPINNED_BUILTIN),
            ),
            r.flatMap(AudioEvents::bodies),
        )
        assertEquals(MicRoute.BuiltIn, cap.currentRoute())
        assertFalse(r.flatMap(AudioEvents::bodies).toString().contains("Bob"), "no BT names or addresses in events")
    }

    @Test fun `losing the earbud mic starts a new epoch with a route gap`() {
        val cap = FixtureAudioCapture(
            clock, TestAudio.sine(4_000),
            script = listOf(Injection.RouteChanged(1_000, MicRoute.BuiltIn, RouteReason.DEVICE_REMOVED)),
            route = MicRoute.BluetoothSco(null, "buds"),
        )
        cap.start()
        cap.runToEnd()
        val r = cap.log<AudioSignal.RouteChanged>().single()
        assertTrue(r.newEpoch)
        assertEquals(16_000L, r.frame)
        assertEquals(
            listOf(EventBody.RouteChange("bt_sco", "builtin", RouteReason.DEVICE_REMOVED), EventBody.Gap(0, 16_000, GapCause.ROUTE)),
            AudioEvents.bodies(r),
        )
        val epochs = cap.log<AudioSignal.EpochStarted>()
        assertEquals(listOf(EpochReason.SHIFT_START, EpochReason.ROUTE), epochs.map { it.reason })
        assertEquals(MicRoute.BuiltIn, epochs[1].route)
        assertEquals(1, cap.epoch.value?.index)
    }

    @Test fun `the phone-mic repin and moves onto a headset keep the epoch`() {
        assertFalse(CaptureEngine.isRouteLoss(MicRoute.BluetoothSco(null, "b"), RouteReason.REPINNED_BUILTIN))
        assertFalse(CaptureEngine.isRouteLoss(MicRoute.BuiltIn, RouteReason.DEVICE_ADDED))
        assertFalse(CaptureEngine.isRouteLoss(MicRoute.BleHeadset(null, "b"), RouteReason.REQUESTED))
        assertTrue(CaptureEngine.isRouteLoss(MicRoute.Wired("h"), RouteReason.ROUTING_CALLBACK))
        assertTrue(CaptureEngine.isRouteLoss(MicRoute.BleHeadset(null, "b"), RouteReason.DEVICE_REMOVED))
    }

    @Test fun `a call is reported at both ends, as mic_state call`() {
        val cap = FixtureAudioCapture(clock, TestAudio.sine(6_000), script = listOf(Injection.Call(1_000, 4_000)))
        cap.start()
        cap.runToEnd()
        val c = cap.log<AudioSignal.CallState>()
        assertEquals(listOf(true, false), c.map { it.inCall })
        assertEquals(listOf(16_000L, 64_000L), c.map { it.frame })
        assertEquals(listOf(EventBody.MicState(true, MicCause.CALL)), AudioEvents.bodies(c[0]))
        assertFalse(cap.signalLog.any { it is AudioSignal.ZeroRun }, "the call's silence is not a blocked mic")
    }

    @Test fun `call state is reported on change only, even with the recorder off`() {
        val seen = mutableListOf<AudioSignal>()
        val e2 = CaptureEngine(PcmRing(fieldvoice.core.model.AudioEpoch(0, clock.mono(), 0)), clock, onSignal = { seen += it })
        e2.onCallState(false)
        e2.onCallState(true)
        e2.onCallState(true)
        e2.onCallState(false)
        assertEquals(listOf(true, false), seen.filterIsInstance<AudioSignal.CallState>().map { it.inCall })
        assertEquals(-1, seen.first().epoch)
    }

    // ---- replay through the ring ---------------------------------------------------------------

    @Test fun `stepped replay is continuous through a small ring`() {
        val audio = TestAudio.counting(30_000) // 480 000 frames, ~29 laps of a 16 384-frame ring
        val cap = FixtureAudioCapture(clock, audio, ringCapacityFrames = 1 shl 14)
        cap.start()
        val cursor = cap.ring.openAnalysisCursor("vad", from = FramePos(0))
        val out = ShortArray(audio.size)
        var got = 0
        val buf = ShortArray(1_000)
        while (cap.step()) {
            while (true) {
                val n = cursor.read(buf)
                assertTrue(n >= 0, "no overrun expected, got $n")
                if (n == 0) break
                buf.copyInto(out, got, 0, n)
                got += n
            }
        }
        assertEquals(audio.size, got)
        assertContentEquals(audio, out)
        assertEquals(0L, cursor.totalLostFrames)
        assertEquals(t0 + 30_000 * MonoNanos.PER_MS, clock.mono())
    }

    @Test fun `threaded replay at 50x real time with a concurrent reader`() {
        val audio = TestAudio.counting(20_000)
        val cap = FixtureAudioCapture(clock, audio, realtimeFactor = 50.0)
        cap.start()
        val cursor = cap.ring.openAnalysisCursor("kws", from = FramePos(0))
        val out = ShortArray(audio.size)
        var got = 0
        val buf = ShortArray(512)
        val deadline = System.nanoTime() + 20_000 * MonoNanos.PER_MS
        while (got < audio.size && System.nanoTime() < deadline) {
            cursor.awaitAvailable(1, 50)
            val n = cursor.read(buf)
            assertTrue(n >= 0, "read returned $n")
            buf.copyInto(out, got, 0, n)
            got += n
        }
        assertTrue(cap.awaitEnd(5_000))
        assertContentEquals(audio, out)
        cap.stop()
    }

    @Test fun `wav round trip feeds the fixture`() {
        val pcm = TestAudio.sine(500, hz = 1_000.0)
        val decoded = Wav.read(ByteArrayInputStream(Wav.encode(pcm)))
        assertContentEquals(pcm, decoded)
        val cap = FixtureAudioCapture(clock, decoded)
        cap.start()
        cap.runToEnd()
        assertEquals(8_000L, cap.ring.writePos().value)
        assertFalse(cap.step())
    }
}
