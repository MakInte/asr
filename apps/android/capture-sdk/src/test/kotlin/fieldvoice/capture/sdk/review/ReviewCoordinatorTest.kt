package fieldvoice.capture.sdk.review

import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Env
import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.IdGenerator
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.review.DialogParams
import fieldvoice.core.model.review.ReviewDialog
import fieldvoice.core.model.review.ReviewPolicy
import fieldvoice.core.model.review.ReviewSubject
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.SlotChoice
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.Trigger
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.PilotKeywordSets
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T4.4: the coordinator's 08 §6.1 channel rules, queue and echo guard over the T4.3 dialog, with a
 * fake host. Time is ms from [T0]; audio frames are 16 per ms from frame 0 at [T0].
 */
class ReviewCoordinatorTest {
    private val T0 = MonoNanos(500 * MonoNanos.PER_SECOND)
    private fun at(ms: Long) = T0 + ms * MonoNanos.PER_MS
    private fun frame(ms: Long) = FramePos(ms * 16)

    private class Ids : IdGenerator {
        var n = 0
        override fun session() = SessionId("01J0000000000000000000000S")
        override fun shift() = ShiftId("01J000000000000000000000SH")
        override fun revision() = RevisionId("01J00000000000000000000R%02d".format(++n))
    }

    private class Host : ReviewHost {
        val calls = mutableListOf<String>()
        val said = mutableListOf<Utterance>()
        val submitted = mutableListOf<Revision>()
        override fun speak(u: Utterance) { said += u; calls += "speak:${u.text}" }
        override fun stopSpeech() { calls += "stop" }
        override fun earcon(kind: EarconKind) { calls += "earcon:$kind" }
        override fun submit(revision: Revision) { submitted += revision; calls += "submit:${revision.javaClass.simpleName}" }
        override fun announced(report: ReportId) { calls += "announced:${report.value}" }
        override fun deferred(report: ReportId, voiceAgain: Boolean) { calls += "deferred:${report.value}:$voiceAgain" }
        override fun notifyReview(report: ReportId) { calls += "notify:${report.value}" }
        override fun answered(report: ReportId) { calls += "answered:${report.value}" }
        override fun log(body: EventBody) { calls += "log:${(body as EventBody.Command).role}" }
    }

    private val host = Host()
    private val c = ReviewCoordinator(ReviewDialog(DialogParams(slotAnswers = false), Ids()), host)

    private fun subject(id: String, policy: ReviewPolicy = ReviewPolicy.Explicit(), version: Int = 1) =
        ReviewSubject(ReportId(id), version, "Pole $id leaning on Oak Avenue.", policy, listOf(SlotChoice("location", "Location", "Oak Avenue")))

    private fun cand(id: String, urgent: Boolean = false, received: Long = 0, policy: ReviewPolicy = ReviewPolicy.Explicit(), version: Int = 1) =
        ReviewCandidate(subject(id, policy, version), urgent, received)

    private fun idle(sinceMs: Long = -10_000, env: Env = Env()) = CaptureModel(CaptureState.Idle(at(sinceMs)), env)
    private val recording = CaptureModel(CaptureState.Recording(SessionId("01J0000000000000000000000X"), Trigger.WAKE_WORD, FramePos(0), 250, T0, T0, 120_000))

    private fun tick(ms: Long, model: CaptureModel = idle()) {
        c.at(frame(ms))
        c.tick(at(ms), model)
    }

    private fun det(k: Keyword, endMs: Long) = Detection(k, null, "test", "test", 0, frame(endMs - 800), frame(endMs))
    private fun heard(k: Keyword, ms: Long): Boolean {
        c.at(frame(ms))
        return c.heard(at(ms), det(k, ms))
    }
    private fun done(ms: Long) {
        c.at(frame(ms))
        c.ttsDone(at(ms), host.said.last().id, frame(ms))
    }

    @Test fun `voices a report only in Idle, 2 s after the last speech and the last state change`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0, recording)
        tick(0, idle(sinceMs = -1_000))
        tick(0, idle(env = Env(speaking = true)))
        tick(0, idle(env = Env(lastSpeechEndAt = at(-1_500))))
        tick(0, idle(env = Env(inCall = true)))
        assertTrue(host.calls.isEmpty(), "${host.calls}")
        assertNull(c.keywordSet)

        tick(0, idle(env = Env(lastSpeechEndAt = at(-2_000))))
        assertEquals(listOf("announced:A", "earcon:QUESTION", "speak:Pole A leaning on Oak Avenue. Say yes confirm, change location, or cancel recording."), host.calls)
        assertEquals(KeywordSetName.REVIEW_TTS, c.keywordSet, "boosted while it talks")
        done(5_000)
        assertEquals(KeywordSetName.REVIEW, c.keywordSet)
    }

    @Test fun `barge-in confirms and cuts the read-back`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        assertTrue(heard(PilotKeywordSets.THATS_CORRECT, 1_500), "the line doesn't say \"that's correct\"")
        assertEquals(listOf("log:CONFIRM", "stop", "submit:Confirm", "earcon:CONFIRMED", "speak:Sent."), host.calls.drop(3))
        assertFalse(c.active)
        assertNull(c.keywordSet)
    }

    @Test fun `the phone's own voice saying the phrase is not a command`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        // The hint says "yes confirm" and "cancel recording": heard while it plays, and just after it ends.
        assertTrue(heard(PilotKeywordSets.CONFIRM, 4_000))
        done(4_200)
        assertTrue(heard(PilotKeywordSets.CANCEL, 4_700))
        assertTrue(host.submitted.isEmpty())
        assertTrue(c.active)
        // The worker's own "yes confirm" ends later than the echo tail.
        assertTrue(heard(PilotKeywordSets.CONFIRM, 5_400))
        assertIs<Revision.Confirm>(host.submitted.single())
    }

    /** Word starts of the first line as the player reports them: each word [msPerWord] after the last, from 0. */
    private fun progress(msPerWord: Long = 300) {
        val u = host.said.first()
        Regex("""\S+""").findAll(u.text).forEachIndexed { i, m -> c.ttsProgress(u.id, m.range.first, frame(i * msPerWord)) }
    }
    private fun wordMs(word: String, msPerWord: Long = 300): Long =
        Regex("""\S+""").findAll(host.said.first().text).indexOfFirst { it.value.trimEnd(',', '.') == word } * msPerWord

    @Test fun `with word timings, the phrase is the phone's only around where the phone says it`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        progress()
        val yes = wordMs("yes")
        // The phone says "yes confirm" at `yes`..`yes`+600 ms; the spotter reports its echo up to ~0.5 s later.
        assertTrue(heard(PilotKeywordSets.CONFIRM, yes + 900))
        assertTrue(host.submitted.isEmpty(), "the phone's own \"yes confirm\"")
        assertTrue(c.active)
    }

    @Test fun `with word timings, the worker saying the phrase over the summary is barge-in`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        val u = host.said.first()
        // The player has only reached "Oak" when the worker's "yes confirm" ends.
        Regex("""\S+""").findAll(u.text).take(5).forEachIndexed { i, m -> c.ttsProgress(u.id, m.range.first, frame(i * 300L)) }
        assertTrue(heard(PilotKeywordSets.CONFIRM, 1_400))
        assertIs<Revision.Confirm>(host.submitted.single())
        assertEquals("stop", host.calls[host.calls.indexOf("log:CONFIRM") + 1])
    }

    @Test fun `queued lines end together, so the dialog's timeouts start when the last one is done`() {
        c.offer(at(0), listOf(cand("A", policy = ReviewPolicy.Implicit(undoSeconds = 5))))
        tick(0)
        heard(PilotKeywordSets.REPEAT, 500) // barge-in: cut, then the review line again
        val lines = host.said.size
        assertTrue(lines >= 2)
        done(6_000)
        assertEquals(KeywordSetName.REVIEW, c.keywordSet)
    }

    @Test fun `silence never confirms, it re-prompts and then leaves it for the screen`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        done(4_000)
        tick(10_000)
        assertEquals("Say yes confirm, or change location.", host.said.last().text)
        done(11_500)
        tick(17_500)
        assertTrue(host.submitted.isEmpty())
        assertEquals(listOf("deferred:A:false", "earcon:SAVED", "notify:A"), host.calls.takeLast(3))
        // Deferred stays off the voice queue for the shift, though Room still lists it as needing review.
        c.offer(at(18_000), listOf(cand("A")))
        tick(30_000)
        assertFalse(c.active)
    }

    @Test fun `a wake or a call interrupts, the report comes back as the next attempt, and after three goes to the screen`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        tick(1_000, recording)
        assertEquals(listOf("stop", "deferred:A:true"), host.calls.takeLast(2))
        assertFalse(c.active)
        tick(20_000)
        assertTrue(c.active, "voiced again")
        tick(21_000, idle(env = Env(inCall = true)))
        assertEquals(listOf("stop", "deferred:A:true"), host.calls.takeLast(2))
        tick(40_000)
        tick(41_000, recording)
        assertEquals(listOf("stop", "deferred:A:false", "notify:A"), host.calls.takeLast(3))
        assertEquals(3, host.calls.count { it == "announced:A" })
        tick(60_000)
        assertFalse(c.active)
    }

    @Test fun `urgent first, then the newest`() {
        c.offer(at(0), listOf(cand("old", received = 1), cand("new", received = 2), ))
        tick(0)
        assertEquals("announced:new", host.calls.first())
        heard(PilotKeywordSets.LATER, 1_000)
        done(1_200) // "Saved" isn't said; the TTS finishes the cut line's queue
        c.offer(at(2_000), listOf(cand("old", received = 1), cand("hazard", urgent = true, received = 0), cand("new", received = 2)))
        tick(10_000)
        assertEquals("announced:hazard", host.calls.filter { it.startsWith("announced") }.last())
    }

    @Test fun `three waiting means one backlog line, then only urgent reports are voiced`() {
        c.offer(at(0), listOf(cand("A", received = 1), cand("B", received = 2), cand("C", received = 3)))
        tick(0)
        assertEquals(listOf("speak:You have 3 reports to review on your phone."), host.calls)
        done(3_000)
        tick(10_000)
        assertEquals(1, host.calls.size, "no more voicing: ${host.calls}")
        c.offer(at(11_000), listOf(cand("A", received = 1), cand("B", received = 2), cand("C", received = 3), cand("H", urgent = true)))
        tick(20_000)
        assertEquals("announced:H", host.calls.last { it.startsWith("announced") })
    }

    @Test fun `a report reviewed elsewhere or replaced by a newer version is withdrawn`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        c.offer(at(1_000), listOf(cand("A", version = 2)))
        assertEquals("stop", host.calls.last())
        assertFalse(c.active)
        tick(10_000)
        assertEquals(2, (host.calls.count { it == "announced:A" }))
        c.offer(at(11_000), emptyList())
        assertFalse(c.active)
        assertTrue(host.submitted.isEmpty())
    }

    @Test fun `the camera and a message being said hold the review back (T7_8)`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0, idle(env = Env(cameraSince = at(-500))))
        c.tick(at(0), idle(), otherSpeech = true)
        assertTrue(host.calls.isEmpty(), "${host.calls}")
        assertFalse(c.busy)
        tick(0)
        assertTrue(c.busy)
    }

    @Test fun `an urgent message cuts in and the report is voiced again later (T7_8)`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        c.yieldTo(at(100))
        val after = host.calls.drop(3) // announced, earcon, speak
        assertTrue(after.containsAll(listOf("stop", "deferred:A:true")), "$after")
        assertFalse(c.busy)
    }

    @Test fun `no audio focus or no TTS stops it and voices it again later`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        c.ttsFailed(at(100), host.said.last().id, "focus_denied")
        assertEquals("deferred:A:true", host.calls.last())
        assertFalse(c.active)
    }

    @Test fun `implicit is confirmed only when the undo window runs out after the line was heard`() {
        c.offer(at(0), listOf(cand("A", policy = ReviewPolicy.Implicit(undoSeconds = 5))))
        tick(0)
        assertEquals("earcon:ACK", host.calls[1])
        tick(30_000) // the line is still playing: no window yet
        assertTrue(host.submitted.isEmpty())
        done(31_000)
        tick(35_999)
        assertTrue(host.submitted.isEmpty())
        tick(36_000)
        assertEquals(true, (host.submitted.single() as Revision.Confirm).implicit)
    }

    @Test fun `change location goes to the screen until slot answers are recorded`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        done(4_000)
        heard(PilotKeywordSets.CHANGE_LOCATION, 6_000)
        assertEquals("Saved. Change it on your phone.", host.said.last().text)
        assertTrue(host.submitted.isEmpty())
        assertTrue("deferred:A:false" in host.calls)
    }

    @Test fun `a wake is not a review command`() {
        c.offer(at(0), listOf(cand("A")))
        tick(0)
        assertFalse(c.heard(at(500), det(PilotKeywordSets.START, 500)))
    }
}
