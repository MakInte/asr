package fieldvoice.capture.sdk.speech

import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.Env
import fieldvoice.capture.sdk.state.PauseReason
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.Trigger
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Rscribe T7.8: one queue and one gate for the phone's own lines. Time is ms from [T0]. */
class SpeechSchedulerTest {
    private val T0 = MonoNanos(500 * MonoNanos.PER_SECOND)
    private fun at(ms: Long) = T0 + ms * MonoNanos.PER_MS
    private fun idle(sinceMs: Long = -10_000, env: Env = Env()) = CaptureModel(CaptureState.Idle(at(sinceMs)), env)
    private val recording = CaptureModel(CaptureState.Recording(SessionId("01J0000000000000000000000X"), Trigger.WAKE_WORD, FramePos(0), 250, T0, T0, 120_000))
    private val paused = CaptureModel(CaptureState.Paused(PauseReason.User(null), T0, autoResume = false))

    private val s = SpeechScheduler()
    private fun tick(ms: Long, model: CaptureModel = idle(), verbose: Boolean = true, review: Boolean = false) =
        s.tick(at(ms), model, verbose, review)
    private fun said(t: SpeechScheduler.Tick) = t.actions.filterIsInstance<SpeechAction.Say>().map { it.message.key }
    private fun msg(key: String, p: SpeechPriority = SpeechPriority.NORMAL, ttlMs: Long? = null, tag: String? = null) =
        SpeechMessage(key, priority = p, ttlMs = ttlMs, tag = tag)

    @Test fun `a crew alert offered during a recording is said only once the channel is free again`() {
        s.offer(at(0), SpeechScheduler.forWatcher("crew_alert", mapOf("line" to "road blocked")))
        assertEquals(emptyList(), tick(0, recording).actions, "never over a recording")
        assertEquals(emptyList(), said(tick(1_000, idle(sinceMs = 0))), "settling: less than 2 s since the report")
        assertEquals(emptyList(), said(tick(2_500, idle(sinceMs = 2_000, env = Env(lastSpeechEndAt = at(1_000))))), "2 s after the scouter spoke")
        val t = tick(5_000, idle(sinceMs = 2_000, env = Env(lastSpeechEndAt = at(1_000))))
        assertEquals(listOf("crew_alert"), said(t))
        assertEquals("road blocked", t.actions.filterIsInstance<SpeechAction.Say>().single().message.args["line"])
    }

    @Test fun `nothing is said in a call, with the camera open, while the scouter talks, or while a review runs`() {
        s.offer(at(0), msg("etr_reminder"))
        assertEquals(emptyList(), said(tick(0, idle(env = Env(inCall = true)))))
        assertEquals(emptyList(), said(tick(0, idle(env = Env(cameraSince = at(-500))))))
        assertEquals(emptyList(), said(tick(0, idle(env = Env(speaking = true)))))
        assertEquals(emptyList(), said(tick(0, review = true)))
        assertEquals(emptyList(), said(tick(0, paused)), "a paused shift is not a free channel for ordinary lines")
        assertEquals(listOf("etr_reminder"), said(tick(0)))
    }

    @Test fun `one line at a time, highest priority first then oldest`() {
        s.offer(at(0), msg("briefing", SpeechPriority.LOW))
        s.offer(at(1), msg("etr_a"))
        s.offer(at(2), msg("crew", SpeechPriority.HIGH))
        s.offer(at(3), msg("etr_b"))
        val first = tick(10)
        assertEquals(listOf("crew"), said(first))
        assertTrue(s.speaking)
        assertEquals(emptyList(), said(tick(20)), "waits for the line to end")
        s.done((first.actions.single() as SpeechAction.Say).id)
        assertFalse(s.speaking)
        val order = mutableListOf<String>()
        repeat(3) { i ->
            val t = tick(30L + i)
            order += said(t)
            s.done((t.actions.filterIsInstance<SpeechAction.Say>().single()).id)
        }
        assertEquals(listOf("etr_a", "etr_b", "briefing"), order)
    }

    @Test fun `a line whose time ran out is dropped unsaid`() {
        s.offer(at(0), SpeechScheduler.forWatcher("fault_ahead", mapOf("line" to "Downed wire, about 500 feet ahead")))
        tick(0, recording)
        val t = tick(45_000, idle(sinceMs = 40_000))
        assertEquals(emptyList(), said(t))
        assertEquals("expired", (t.actions.single() as SpeechAction.Dropped).reason)
        assertEquals(0, s.waiting)
    }

    @Test fun `quiet mode drops ordinary lines but not urgent ones`() {
        s.offer(at(0), msg("crew_alert", SpeechPriority.HIGH))
        s.offer(at(0), msg("fault_ahead", SpeechPriority.URGENT))
        val t = tick(0, verbose = false)
        assertEquals(listOf("quiet_mode"), t.actions.filterIsInstance<SpeechAction.Dropped>().map { it.reason })
        assertEquals(listOf("fault_ahead"), said(t))
    }

    @Test fun `an urgent alert during a recording plays one tone and waits, then cuts in between reports`() {
        s.offer(at(0), msg("fault_ahead", SpeechPriority.URGENT))
        val first = tick(0, recording)
        assertIs<SpeechAction.Tone>(first.actions.single())
        assertEquals(emptyList(), tick(250, recording).actions, "the tone plays once")
        assertEquals(emptyList(), said(tick(500, idle(env = Env(inCall = true)))), "never in a call")
        // Back in Idle: no 2 s settling for an urgent line, and it goes ahead of a running review.
        val t = tick(600, idle(sinceMs = 550), review = true)
        assertEquals(listOf("fault_ahead"), said(t))
        assertTrue(t.preemptReview)
    }

    @Test fun `an urgent alert may speak while listening is paused`() {
        s.offer(at(0), msg("dispatch", SpeechPriority.URGENT))
        assertEquals(listOf("dispatch"), said(tick(0, paused)))
    }

    @Test fun `a newer line with the same tag replaces the waiting one, and a withdrawn line is not said`() {
        s.offer(at(0), msg("etr_reminder", tag = "wo-1"))
        val replaced = s.offer(at(1), msg("etr_reminder_late", tag = "wo-1"))
        assertEquals("replaced", (replaced.single() as SpeechAction.Dropped).reason)
        s.offer(at(2), msg("crew_alert", tag = "ca-9"))
        assertEquals("withdrawn", (s.withdraw("ca-9").single() as SpeechAction.Dropped).reason)
        assertEquals(listOf("etr_reminder_late"), said(tick(10)))
        assertEquals(0, s.waiting)
    }

    @Test fun `a failed line is dropped and frees the channel`() {
        s.offer(at(0), msg("a"))
        s.offer(at(0), msg("b"))
        val id = (tick(0).actions.single() as SpeechAction.Say).id
        assertEquals("failed:focus_denied", (s.failed(id, "focus_denied").single() as SpeechAction.Dropped).reason)
        assertEquals(listOf("b"), said(tick(1)))
    }

    @Test fun `the shift's end drops what waits`() {
        s.offer(at(0), msg("a"))
        assertEquals(listOf("shift_end"), s.clear().map { (it as SpeechAction.Dropped).reason })
        assertEquals(emptyList(), tick(10).actions)
    }

    @Test fun `busy names every reason the phone can't talk`() {
        assertEquals(emptySet(), s.busy(at(0), idle(), reviewActive = false))
        assertEquals(setOf(BusyReason.RECORDING), s.busy(at(0), recording, reviewActive = false))
        assertEquals(
            setOf(BusyReason.SETTLING, BusyReason.IN_CALL, BusyReason.CAMERA, BusyReason.SCOUTER_SPEAKING, BusyReason.REVIEW),
            s.busy(at(0), idle(sinceMs = -500, env = Env(inCall = true, cameraSince = at(-100), speaking = true)), reviewActive = true),
        )
        s.offer(at(0), msg("a"))
        tick(0)
        assertEquals(setOf(BusyReason.PHONE_SPEAKING), s.busy(at(1), idle(), reviewActive = false))
        assertEquals(setOf(BusyReason.OFF), SpeechGate.busy(at(0), CaptureModel(), 2_000))
    }

    @Test fun `the watchers' lines get their priority and lifetime`() {
        assertEquals(SpeechPriority.URGENT, SpeechScheduler.forWatcher("fault_ahead", emptyMap()).priority)
        assertEquals(SpeechPriority.HIGH, SpeechScheduler.forWatcher("crew_alert", emptyMap()).priority)
        assertEquals(SpeechPriority.NORMAL, SpeechScheduler.forWatcher("etr_reminder", emptyMap()).priority)
        assertEquals(SpeechPriority.LOW, SpeechScheduler.forWatcher("briefing", emptyMap()).priority)
        assertTrue(SpeechScheduler.forWatcher("fault_ahead", emptyMap()).ttlMs!! < 60_000)
    }

    @Test fun `a dispatch message is said in quiet mode, urgent when sent urgent, and done names it (T7_17)`() {
        fun m(id: String, urgent: Boolean) = SpeechScheduler.forWatcher(
            SpeechScheduler.DISPATCH_MESSAGE,
            mapOf(SpeechScheduler.ARG_MESSAGE_ID to id, SpeechScheduler.ARG_URGENT to urgent.toString(), "text" to "Check Elm"),
        )
        assertEquals(SpeechPriority.URGENT, m("msg_1", true).priority)
        assertEquals(SpeechPriority.HIGH, m("msg_2", false).priority)
        assertEquals("message:msg_2", m("msg_2", false).tag)
        s.offer(at(0), m("msg_2", false))
        s.offer(at(0), msg("crew_alert", SpeechPriority.HIGH))
        val t = tick(0, verbose = false)
        assertEquals(listOf(SpeechScheduler.DISPATCH_MESSAGE), said(t), "quiet mode keeps it, drops the alert")
        val id = t.actions.filterIsInstance<SpeechAction.Say>().single().id
        assertEquals(null, s.done(id + 1), "not the line playing")
        assertEquals("msg_2", s.done(id)?.args?.get(SpeechScheduler.ARG_MESSAGE_ID))
        assertFalse(s.speaking)
    }
}
