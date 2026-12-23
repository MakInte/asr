package fieldvoice.capture.sdk.state

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.Trigger
import fieldvoice.wakeword.api.KeywordRole
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Fixture-time tests (08 §9.1): each 08 §2.2 timer fires on the first 250 ms tick at or past its
 * deadline. Times are ms after the recording started.
 */
class CaptureTimersTest {
    private val p = CaptureParams(vad = true)
    private val r = CaptureReducer(p, ReducerFixtures.FixedIds())
    private var m = CaptureModel()
    private var now = MonoNanos(0)
    private lateinit var effects: List<Effect>

    private fun feed(e: CaptureEvent) {
        val t = r.reduce(m, e)
        m = t.model
        effects = t.effects
    }

    private fun recording(params: CaptureParams = p): MonoNanos {
        val rr = CaptureReducer(params, ReducerFixtures.FixedIds())
        fun f(e: CaptureEvent) { m = rr.reduce(m, e).model }
        f(CaptureEvent.StartShift(now, Trigger.APP_BUTTON, true))
        f(CaptureEvent.ServiceStarted(now, true, true))
        f(CaptureEvent.AudioStarted(now, 0))
        f(CaptureEvent.RecordNow(now, Trigger.APP_BUTTON, FramePos(0)))
        assertIs<CaptureState.Recording>(m.state)
        return now
    }

    /** Ticks until [until] holds; returns ms since [from]. */
    private fun tickUntil(from: MonoNanos, limitMs: Long = 2_000_000, until: () -> Boolean): Long {
        while (!until()) {
            now += p.tickMs * MonoNanos.PER_MS
            check((now - from) / MonoNanos.PER_MS <= limitMs) { "timer never fired" }
            feed(CaptureEvent.Tick(now, FramePos(0)))
        }
        return (now - from) / MonoNanos.PER_MS
    }

    private fun ms(n: Long) = MonoNanos(n * MonoNanos.PER_MS)

    @Test fun `silence knock at 8 s and stop 20 s later`() {
        val start = recording()
        assertEquals(8_000, tickUntil(start) { (m.state as? CaptureState.Recording)?.phase is RecPhase.SilenceWarned })
        assertEquals(Effect.Earcon(EarconKind.KNOCK), effects.first())
        assertEquals(28_000, tickUntil(start) { m.state is CaptureState.Closing })
        assertEquals(EndReason.SILENCE_TIMEOUT, (m.state as CaptureState.Closing).reason)
    }

    @Test fun `speech resets the silence clock`() {
        val start = recording()
        now = start + 5_000 * MonoNanos.PER_MS
        feed(CaptureEvent.VadSpeechStart(now, FramePos(0)))
        now = start + 6_000 * MonoNanos.PER_MS
        feed(CaptureEvent.VadSpeechEnd(now, FramePos(0)))
        assertEquals(14_000, tickUntil(start) { (m.state as? CaptureState.Recording)?.phase is RecPhase.SilenceWarned })
    }

    @Test fun `an open camera holds the silence clock, which starts again when it closes (T7_7)`() {
        val start = recording()
        now = start + 5_000 * MonoNanos.PER_MS
        feed(CaptureEvent.CameraOpened(now))
        tickUntil(start) { now >= start + 65_000 * MonoNanos.PER_MS }
        assertIs<RecPhase.Active>((m.state as CaptureState.Recording).phase, "a minute framing a photo is not silence")
        feed(CaptureEvent.CameraClosed(now))
        val closed = now
        assertEquals(8_000, tickUntil(closed) { (m.state as? CaptureState.Recording)?.phase is RecPhase.SilenceWarned })
        assertEquals(28_000, tickUntil(closed) { m.state is CaptureState.Closing })
    }

    @Test fun `opening the camera takes back a silence knock`() {
        val start = recording()
        tickUntil(start) { (m.state as? CaptureState.Recording)?.phase is RecPhase.SilenceWarned }
        feed(CaptureEvent.CameraOpened(now))
        assertIs<RecPhase.Active>((m.state as CaptureState.Recording).phase)
        assertEquals(emptyList(), effects)
    }

    @Test fun `a camera that never closes holds the silence clock for two minutes at most`() {
        val start = recording()
        feed(CaptureEvent.CameraOpened(start))
        assertEquals(p.cameraHoldMaxMs, tickUntil(start) { (m.state as? CaptureState.Recording)?.phase is RecPhase.SilenceWarned })
    }

    @Test fun `the length cap applies with the camera open`() {
        val start = recording(p.copy(maxDurationMs = 60_000))
        feed(CaptureEvent.CameraOpened(start))
        assertEquals(60_000, tickUntil(start) { m.state !is CaptureState.Recording })
    }

    @Test fun `end phrase confirmed after 700 ms of no speech, on the next tick`() {
        val start = recording()
        now = start + 4_000 * MonoNanos.PER_MS
        feed(CaptureEvent.KeywordDetected(now, ReducerFixtures.detection(KeywordRole.END), FramePos(64_000)))
        assertEquals(750, tickUntil(now) { m.state is CaptureState.Closing })
        assertEquals(EndReason.END_PHRASE, (m.state as CaptureState.Closing).reason)
    }

    @Test fun `continue window is 3 s, then the seal`() {
        val start = recording()
        now = start + 4_000 * MonoNanos.PER_MS
        feed(CaptureEvent.KeywordDetected(now, ReducerFixtures.detection(KeywordRole.END), FramePos(64_000)))
        tickUntil(now) { m.state is CaptureState.Closing }
        val closedAt = now
        assertEquals(4_750, tickUntil(closedAt) { m.state is CaptureState.Finalizing }, "first tick after continueUntil + the 1.5 s grace")
        // and a "continue" at exactly 3 s still reopens
        m = CaptureModel(); now = ms(0)
        val s2 = recording()
        now = s2 + 4_000 * MonoNanos.PER_MS
        feed(CaptureEvent.KeywordDetected(now, ReducerFixtures.detection(KeywordRole.END), FramePos(64_000)))
        tickUntil(now) { m.state is CaptureState.Closing }
        now += 3_000 * MonoNanos.PER_MS
        feed(CaptureEvent.KeywordDetected(now, ReducerFixtures.detection(KeywordRole.CONTINUE), FramePos(0)))
        assertIs<CaptureState.Recording>(m.state)
    }

    @Test fun `wake refractory is 1,5 s after the seal`() {
        val start = recording()
        now = start + 2_000 * MonoNanos.PER_MS
        feed(CaptureEvent.StopRecording(now, Trigger.APP_BUTTON, FramePos(0)))
        val sealedAt = now
        val id = (m.state as CaptureState.Finalizing).session
        feed(CaptureEvent.FinalizeDone(now, id, ok = true, error = null))
        now = sealedAt + 1_499 * MonoNanos.PER_MS
        feed(CaptureEvent.KeywordDetected(now, ReducerFixtures.detection(KeywordRole.START), FramePos(0)))
        assertIs<CaptureState.Idle>(m.state)
        now = sealedAt + 1_500 * MonoNanos.PER_MS
        feed(CaptureEvent.KeywordDetected(now, ReducerFixtures.detection(KeywordRole.START), FramePos(0)))
        assertIs<CaptureState.Recording>(m.state)
    }

    @Test fun `cap warning 30 s before the 5 min default, seal at 5 min`() {
        val start = recording()
        feed(CaptureEvent.VadSpeechStart(start, FramePos(0))) // keep talking: no silence stop
        assertEquals(270_000, tickUntil(start) { (m.state as? CaptureState.Recording)?.capWarned == true })
        assertEquals(listOf(Effect.Earcon(EarconKind.CAP_WARN), Effect.Haptic(HapticPattern.TWO)), effects)
        assertEquals(300_000, tickUntil(start) { m.state is CaptureState.Finalizing })
        assertEquals(EndReason.MAX_DURATION, (m.state as CaptureState.Finalizing).reason)
    }

    @Test fun `length cap is compiled at 15 min and only lowered by config`() {
        assertEquals(5 * 60_000L, CaptureParams().effectiveMaxDurationMs)
        assertEquals(15 * 60_000L, CaptureParams(maxDurationMs = CaptureParams.DAILY_LOG_MAX_DURATION_MS).effectiveMaxDurationMs)
        assertEquals(15 * 60_000L, CaptureParams(maxDurationMs = 60 * 60_000L).effectiveMaxDurationMs, "never raised")
        assertEquals(2 * 60_000L, CaptureParams(maxDurationMs = 2 * 60_000L).effectiveMaxDurationMs, "lowered")
        val start = recording(CaptureParams(maxDurationMs = 60 * 60_000L))
        val rec = m.state as CaptureState.Recording
        assertEquals(CaptureParams.MAX_DURATION_CAP_MS, rec.maxDurationMs)
        assertEquals(start, rec.startedAt)
    }

    @Test fun `mic lost after 5 s of silencing`() {
        val start = recording()
        feed(CaptureEvent.VadSpeechStart(start, FramePos(0)))
        now = start + 1_000 * MonoNanos.PER_MS
        feed(CaptureEvent.ClientSilenced(now, true))
        assertEquals(6_000, tickUntil(start) { m.state is CaptureState.Paused })
    }

    @Test fun `starting watchdog 5 s, stopping watchdog 10 s`() {
        feed(CaptureEvent.StartShift(now, Trigger.APP_BUTTON, true))
        val t0 = now
        assertEquals(5_250, tickUntil(t0) { m.state == CaptureState.Off })
        // a seal that never reports back
        m = CaptureModel(); now = ms(0)
        val start = recording()
        now = start + 1_000 * MonoNanos.PER_MS
        feed(CaptureEvent.StopShift(now, Trigger.APP_BUTTON))
        assertIs<CaptureState.Stopping>(m.state)
        assertEquals(10_250, tickUntil(now) { m.state == CaptureState.Off })
    }
}
