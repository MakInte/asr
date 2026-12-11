package fieldvoice.capture.sdk.state

import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.session.ButtonAction
import fieldvoice.core.model.session.ButtonSource
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.Trigger
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SimpleCaptureReducerTest {
    private val reducer = SimpleCaptureReducer(UlidGenerator({ 1_765_000_000_000L }, Random(7)))
    private fun at(s: Long) = MonoNanos(s * MonoNanos.PER_SECOND)

    private fun idle(): ShiftState.Idle = reducer.reduce(ShiftState.Off, CaptureEvent.StartShift(at(1), Trigger.APP_BUTTON)).state as ShiftState.Idle

    private fun recording(source: Trigger = Trigger.APP_BUTTON): ShiftState.Recording =
        reducer.reduce(idle(), CaptureEvent.RecordNow(at(5), source, epoch = 0, writePos = 64_000)).state as ShiftState.Recording

    private inline fun <reified T : Effect> List<Effect>.only(): List<T> = filterIsInstance<T>()

    @Test fun `start shift opens the shift log, audio, idle trail and notification in that order`() {
        val t = reducer.reduce(ShiftState.Off, CaptureEvent.StartShift(at(1), Trigger.APP_BUTTON))
        val s = assertIs<ShiftState.Idle>(t.state)
        assertEquals(
            listOf(
                Effect.OpenShift(s.shift),
                Effect.Log(EventBody.State("off", "idle", "start_shift", "app_button")),
                Effect.StartAudio,
                Effect.StartTrail(LocationMode.IDLE),
                Effect.Notify(s),
            ),
            t.effects,
        )
    }

    @Test fun `record opens a session at the write position with the button pre-roll`() {
        val s = idle()
        val t = reducer.reduce(s, CaptureEvent.RecordNow(at(5), Trigger.NOTIFICATION, epoch = 2, writePos = 64_000))
        val r = assertIs<ShiftState.Recording>(t.state)
        assertEquals(s.shift, r.shift)
        assertEquals(Trigger.NOTIFICATION, r.trigger)
        assertEquals(64_000L, r.startFrame)
        val open = t.effects.only<Effect.OpenSession>().single()
        assertEquals(Effect.OpenSession(r.session, s.shift, Trigger.NOTIFICATION, 2, 64_000, 500, at(5)), open)
        assertEquals(Effect.WakeLock(true), t.effects.first(), "wake lock before any work")
        assertTrue(t.effects.indexOf(open) < t.effects.indexOfFirst { it is Effect.Log }, "button logged after the session log is attached")
        assertEquals(EventBody.Button(ButtonSource.NOTIFICATION, ButtonAction.RECORD), t.effects.only<Effect.Log>().first().body)
        assertTrue(Effect.SetTrailMode(LocationMode.RECORDING) in t.effects)
        assertEquals(Effect.Notify(r), t.effects.last())
    }

    @Test fun `each recording gets a new session id`() {
        val s = idle()
        val a = reducer.reduce(s, CaptureEvent.RecordNow(at(5), Trigger.APP_BUTTON, 0, 1)).state as ShiftState.Recording
        val b = reducer.reduce(s, CaptureEvent.RecordNow(at(6), Trigger.APP_BUTTON, 0, 2)).state as ShiftState.Recording
        assertTrue(a.session != b.session)
    }

    @Test fun `record without audio stays idle and logs an error`() {
        val s = idle()
        val t = reducer.reduce(s, CaptureEvent.RecordNow(at(5), Trigger.APP_BUTTON, epoch = null, writePos = 0))
        assertEquals(s, t.state)
        assertEquals("record_without_audio", (t.effects.only<Effect.Log>().single().body as EventBody.Error).code)
    }

    @Test fun `stop recording closes with reason button and returns to idle`() {
        val r = recording()
        val t = reducer.reduce(r, CaptureEvent.StopRecording(at(9), Trigger.APP_BUTTON))
        val s = assertIs<ShiftState.Idle>(t.state)
        assertEquals(r.shift, s.shift)
        assertEquals(EventBody.Button(ButtonSource.APP, ButtonAction.STOP), (t.effects.first() as Effect.Log).body, "stop button lands in the session log")
        assertEquals(Effect.CloseSession(r.session, EndReason.BUTTON), t.effects[1])
        assertTrue(Effect.WakeLock(false) in t.effects)
        assertTrue(Effect.SetTrailMode(LocationMode.IDLE) in t.effects)
    }

    @Test fun `stop shift from idle stops everything and the service`() {
        val s = idle()
        val t = reducer.reduce(s, CaptureEvent.StopShift(at(9), Trigger.NOTIFICATION))
        assertEquals(ShiftState.Off, t.state)
        assertEquals(
            listOf(
                Effect.Log(EventBody.State("idle", "off", "stop_shift", "notification")),
                Effect.StopTrail, Effect.StopAudio, Effect.CloseShift(s.shift), Effect.Notify(ShiftState.Off), Effect.StopService,
            ),
            t.effects,
        )
    }

    @Test fun `stop shift while recording seals first with reason shift_stop`() {
        val r = recording()
        val t = reducer.reduce(r, CaptureEvent.StopShift(at(9), Trigger.APP_BUTTON))
        assertEquals(ShiftState.Off, t.state)
        assertEquals(Effect.CloseSession(r.session, EndReason.SHIFT_STOP), t.effects.first())
        assertTrue(t.effects.indexOf(Effect.StopAudio) > 0)
        assertEquals(Effect.StopService, t.effects.last())
    }

    @Test fun `mic lost while recording ends the session and the shift`() {
        val r = recording()
        val t = reducer.reduce(r, CaptureEvent.MicLost(at(9), "code=-3"))
        assertEquals(ShiftState.Off, t.state)
        assertEquals(Effect.CloseSession(r.session, EndReason.MIC_LOST), t.effects.first())
        assertTrue(t.effects.any { it is Effect.Log && (it.body as? EventBody.Error)?.code == "mic_lost" })
    }

    @Test fun `audio start failure ends the shift`() {
        val t = reducer.reduce(idle(), CaptureEvent.AudioStartFailed(at(1), "RECORD_AUDIO not granted"))
        assertEquals(ShiftState.Off, t.state)
        assertTrue(Effect.StopService in t.effects)
        assertTrue(t.effects.none { it is Effect.CloseSession })
    }

    @Test fun `a failed session open returns to idle`() {
        val r = recording()
        val t = reducer.reduce(r, CaptureEvent.SessionFailed(at(6), r.session, "disk full"))
        assertIs<ShiftState.Idle>(t.state)
        assertTrue(Effect.WakeLock(false) in t.effects)
        val other = reducer.reduce(r, CaptureEvent.SessionFailed(at(6), fieldvoice.core.model.SessionId("01JF3Z8Q4K7M2N5P8R1S3T6V9W"), "x"))
        assertEquals(r, other.state, "a stale failure for another session is ignored")
    }

    @Test fun `events that do not apply are ignored`() {
        val s = idle()
        assertEquals(Transition(s, emptyList()), reducer.reduce(s, CaptureEvent.StopRecording(at(2), Trigger.APP_BUTTON)))
        assertEquals(Transition(s, emptyList()), reducer.reduce(s, CaptureEvent.StartShift(at(2), Trigger.APP_BUTTON)))
        val r = recording()
        assertEquals(Transition(r, emptyList()), reducer.reduce(r, CaptureEvent.RecordNow(at(7), Trigger.APP_BUTTON, 0, 9)))
        assertEquals(Transition(r, emptyList()), reducer.reduce(r, CaptureEvent.StartShift(at(7), Trigger.APP_BUTTON)))
    }

    @Test fun `off only stops a stray service and ignores late failures`() {
        for (e in listOf(
            CaptureEvent.RecordNow(at(1), Trigger.NOTIFICATION, 0, 0),
            CaptureEvent.StopRecording(at(1), Trigger.NOTIFICATION),
            CaptureEvent.StopShift(at(1), Trigger.NOTIFICATION),
        )) assertEquals(Transition(ShiftState.Off, listOf(Effect.StopService)), reducer.reduce(ShiftState.Off, e), "$e")
        assertEquals(Transition(ShiftState.Off, emptyList()), reducer.reduce(ShiftState.Off, CaptureEvent.MicLost(at(1), "x")))
    }

    @Test fun `every transition into a state class notifies`() {
        val r = recording()
        val transitions = listOf(
            reducer.reduce(ShiftState.Off, CaptureEvent.StartShift(at(1), Trigger.APP_BUTTON)),
            reducer.reduce(idle(), CaptureEvent.RecordNow(at(5), Trigger.APP_BUTTON, 0, 1)),
            reducer.reduce(r, CaptureEvent.StopRecording(at(9), Trigger.APP_BUTTON)),
            reducer.reduce(r, CaptureEvent.StopShift(at(9), Trigger.APP_BUTTON)),
        )
        transitions.forEach { t -> assertEquals(Effect.Notify(t.state), t.effects.only<Effect.Notify>().single()) }
    }
}
