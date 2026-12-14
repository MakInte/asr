package fieldvoice.core.model.review

import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.review.DialogEffect.Submit
import fieldvoice.core.model.review.DialogState.Active
import fieldvoice.core.model.review.DialogState.CapturingSlotAnswer
import fieldvoice.core.model.review.DialogState.Idle
import fieldvoice.core.model.review.DialogState.UndoWindow
import fieldvoice.core.model.session.CommandRole
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * Property tests (08 §9.1): seeded random runs of 10³–10⁵ events against the reducer, with a
 * simulated TTS (`TtsDone` some time after each `Speak`, none after a `StopSpeech`) and recorder
 * (a slot answer seals, fails or never ends). After every transition:
 *
 * - **Invariant 5, never confirm silence:** a `Confirm` comes only from a CONFIRM command, or from a
 *   Tick at or after an [UndoWindow]'s end (and only then is it `implicit`). A `Discard` comes only
 *   from a CANCEL command. Neither is ever made for a Q&A answer or a ScreenOnly report, and only an
 *   escalation offer confirms with `escalate`.
 * - Every voiced report ends in exactly one outcome (a revision, a deferral or "answered"), except
 *   when it is withdrawn, which ends with none; outcomes only on the way back to Idle.
 * - `KeywordSet(REVIEW)` exactly on leaving Idle, `KeywordSet(IDLE)` exactly on returning.
 * - No deadline is set in the past; slot captures start only into `CapturingSlotAnswer` and each is
 *   ended exactly once (sealed, failed, or cancelled).
 * - Liveness: with only TTS completions and ticks, every state returns to Idle.
 *
 * Hand-rolled like the capture reducer's property test: a failure prints the seed and step.
 */
class ReviewDialogPropertyTest {

    private class Sim(val seed: Long, val events: Int) {
        val rnd = Random(seed)
        val dialog = ReviewDialog(
            DialogParams(maxAttempts = listOf(1, 2, 3, 5).random(rnd)),
            UlidGenerator({ 1_700_000_000_000L + (now - T0) / MonoNanos.PER_MS }, Random(seed)),
        )
        var state: DialogState = Idle
        var now = T0
        var step = 0

        private var ttsDoneAt: MonoNanos? = null
        private var capture: Pair<SessionId, MonoNanos?>? = null   // session, when it ends (null: never)
        private var captureFails = false
        private val ended = HashSet<SessionId>()
        private var outcomes = 0
        private var keywords = DialogKeywords.IDLE
        var presented = 0
        var confirms = 0
        var implicitConfirms = 0
        var discards = 0
        var deferrals = 0

        fun fail(msg: String): Nothing = kotlin.test.fail("seed=$seed step=$step: $msg\nstate=$state")

        fun run() {
            while (step < events) {
                val tts = ttsDoneAt
                val cap = capture?.second
                when {
                    tts != null && tts <= now -> { ttsDoneAt = null; feed(DialogEvent.TtsDone(now)) }
                    cap != null && cap <= now -> {
                        val s = capture!!.first
                        capture = null
                        feed(if (captureFails) DialogEvent.SlotAnswerFailed(now, s) else DialogEvent.SlotAnswerSealed(now, s))
                    }
                    else -> { now += rnd.nextLong(1, 400) * MonoNanos.PER_MS; feed(randomEvent()) }
                }
            }
            drain()
        }

        /** Only TTS completions and ticks: the dialog must come back to Idle on its own. */
        private fun drain() {
            val until = now + 600 * MonoNanos.PER_SECOND
            while (state != Idle) {
                if (now > until) fail("stuck without input")
                val tts = ttsDoneAt
                if (tts != null && tts <= now) { ttsDoneAt = null; feed(DialogEvent.TtsDone(now)); continue }
                now += 250 * MonoNanos.PER_MS
                feed(DialogEvent.Tick(now))
            }
        }

        /** A third of the reports get a user who says nothing at all, so timeouts and undo windows run out. */
        private var silentUser = false

        private fun randomEvent(): DialogEvent = if (silentUser && state != Idle) DialogEvent.Tick(now) else when (rnd.nextInt(100)) {
            in 0..39 -> DialogEvent.Tick(now)
            in 40..59 -> if (state == Idle) DialogEvent.Present(now, SUBJECTS.random(rnd), attempt = rnd.nextInt(1, 4)) else command()
            in 60..79 -> command()
            in 80..87 -> DialogEvent.VadSpeechStart(now)
            in 88..90 -> DialogEvent.Interrupted(now, InterruptReason.entries.random(rnd))
            in 91..92 -> DialogEvent.Withdrawn(now, if (rnd.nextBoolean()) ReportId("R1") else ReportId("R2"))
            in 93..94 -> DialogEvent.SlotAnswerSealed(now, SessionId("01J0000000000000000000000Z"))
            in 95..96 -> DialogEvent.TtsDone(now)                                  // a late or duplicate completion
            else -> DialogEvent.Present(now, SUBJECTS.random(rnd))                   // while busy: ignored
        }

        private fun command() = DialogEvent.Command(
            now, CommandRole.entries.random(rnd), listOf(null, null, "location", "severity", "asset", "pole_number").random(rnd),
        )

        private fun feed(e: DialogEvent) {
            step++
            val from = state
            val t = dialog.reduce(from, e)
            check(from, e, t)
            state = t.state
            simulate(t)
        }

        private fun simulate(t: DialogTransition) {
            var speaking = ttsDoneAt
            for (eff in t.effects) when (eff) {
                is DialogEffect.Speak -> speaking = now + rnd.nextLong(300, 8_000) * MonoNanos.PER_MS
                DialogEffect.StopSpeech -> speaking = null
                is DialogEffect.StartSlotCapture -> {
                    captureFails = rnd.nextInt(5) == 0
                    capture = eff.session to if (rnd.nextInt(6) == 0) null else now + rnd.nextLong(500, 12_000) * MonoNanos.PER_MS
                }
                is DialogEffect.CancelSlotCapture -> capture = null
                else -> {}
            }
            ttsDoneAt = speaking
        }

        private fun check(from: DialogState, e: DialogEvent, t: DialogTransition) {
            val effects = t.effects
            val to = t.state
            val submits = effects.filterIsInstance<Submit>()
            if (submits.size > 1) fail("two revisions in one transition: $effects")

            // ---- invariant 5 ----
            for (s in submits) {
                val report = (from as? Active)?.report ?: fail("submit from Idle")
                when (val r = s.revision) {
                    is Revision.Confirm -> {
                        confirms++
                        if (r.implicit) {
                            implicitConfirms++
                            if (from !is UndoWindow || e !is DialogEvent.Tick || e.at < from.until) fail("implicit confirm without an expired undo window: $e")
                        } else if (e !is DialogEvent.Command || e.role != CommandRole.CONFIRM) fail("confirm without CONFIRM: $e")
                        if (report.policy is ReviewPolicy.AnswerPolicy || report.policy == ReviewPolicy.ScreenOnly) fail("confirmed a ${report.policy}")
                        if (r.escalate && (report.policy as? ReviewPolicy.Explicit)?.offerEscalation != true) fail("escalated without an offer")
                    }
                    is Revision.Discard -> {
                        discards++
                        if (e !is DialogEvent.Command || e.role != CommandRole.CANCEL) fail("discard without CANCEL: $e")
                    }
                    is Revision.SlotAudio -> {
                        if (from !is CapturingSlotAnswer || e !is DialogEvent.SlotAnswerSealed || e.session != from.session) fail("slot audio without its sealed answer")
                        if (!ended.add(from.session)) fail("capture ended twice")
                    }
                    is Revision.FieldEdit, is Revision.PinMove, is Revision.WordFix -> fail("the voice dialog made a screen edit: ${s.revision}")
                }
                if (s.revision.reportId != report.id || s.revision.baseVersion != report.version) fail("revision for the wrong report: ${s.revision}")
            }

            // ---- one outcome per voiced report ----
            val n = effects.count { it is Submit || it is DialogEffect.MarkDeferred || it is DialogEffect.Answered }
            if (n > 0 && to != Idle) fail("outcome without returning to Idle: $effects")
            deferrals += effects.count { it is DialogEffect.MarkDeferred }
            if (from == Idle && e is DialogEvent.Present) {
                presented++
                silentUser = rnd.nextInt(3) == 0
                if (to == Idle && n != 1) fail("Present that stays Idle needs exactly one outcome: $effects")
            }
            if (from is Active && to == Idle) {
                val expected = if (e is DialogEvent.Withdrawn) 0 else 1
                if (n != expected) fail("expected $expected outcome(s) on leaving, got $effects")
                outcomes++
            }

            // ---- keyword sets ----
            val sets = effects.filterIsInstance<DialogEffect.KeywordSet>().map { it.set }
            val want = when {
                from == Idle && to != Idle -> listOf(DialogKeywords.REVIEW)
                from != Idle && to == Idle -> listOf(DialogKeywords.IDLE)
                else -> emptyList()
            }
            if (sets != want) fail("keyword sets $sets, expected $want")
            sets.lastOrNull()?.let { keywords = it }
            if ((keywords == DialogKeywords.REVIEW) != (to != Idle)) fail("keyword set $keywords in $to")

            // ---- deadlines and captures ----
            val deadline = when (to) {
                is DialogState.AwaitingCommand -> to.deadline
                is DialogState.SlotQuestion -> to.deadline
                is CapturingSlotAnswer -> to.deadline
                is UndoWindow -> to.until
                is DialogState.Answering -> to.deadline
                else -> null
            }
            if (deadline != null && to != from && deadline < e.at) fail("deadline in the past: $to at ${e.at}")
            effects.filterIsInstance<DialogEffect.StartSlotCapture>().forEach {
                if (to !is CapturingSlotAnswer || to.session != it.session) fail("capture started outside CapturingSlotAnswer")
            }
            if (from is CapturingSlotAnswer && to !is CapturingSlotAnswer) {
                val cancelled = effects.any { it is DialogEffect.CancelSlotCapture && it.session == from.session }
                val sealed = submits.any { it.revision is Revision.SlotAudio }
                val failed = e is DialogEvent.SlotAnswerFailed && e.session == from.session
                if (listOf(cancelled, sealed, failed).count { it } != 1) fail("capture ${from.session} not ended exactly once: $e $effects")
                if (!sealed && !ended.add(from.session)) fail("capture ended twice")
            }
        }
    }

    @Test fun `random dialogs keep the invariants`() {
        var totals = IntArray(5)
        for (seed in 1L..40L) {
            val sim = Sim(seed, events = if (seed == 1L) 100_000 else 5_000)
            sim.run()
            totals = intArrayOf(totals[0] + sim.presented, totals[1] + sim.confirms, totals[2] + sim.implicitConfirms, totals[3] + sim.discards, totals[4] + sim.deferrals)
        }
        // The generator reaches every outcome, so the checks above were exercised.
        val (presented, confirms, implicit, discards, deferrals) = totals.toList()
        listOf("presented" to presented, "confirms" to confirms, "implicit" to implicit, "discards" to discards, "deferrals" to deferrals)
            .forEach { (k, v) -> kotlin.test.assertTrue(v > 50, "$k: only $v") }
    }

    @Test fun `silence alone never confirms or discards an explicit review`() {
        for (subject in SUBJECTS.filter { it.policy !is ReviewPolicy.Implicit }) {
            val dialog = ReviewDialog(ids = DialogFixtures.FixedIds())
            var now = T0
            var t = dialog.reduce(Idle, DialogEvent.Present(now, subject))
            val all = t.effects.toMutableList()
            repeat(10) {
                now += 3 * MonoNanos.PER_SECOND
                t = dialog.reduce(t.state, DialogEvent.TtsDone(now)); all += t.effects
                repeat(40) { now += 250 * MonoNanos.PER_MS; t = dialog.reduce(t.state, DialogEvent.Tick(now)); all += t.effects }
            }
            assertEquals(Idle, t.state, subject.policy.toString())
            assertEquals(emptyList(), all.filterIsInstance<Submit>(), subject.policy.toString())
        }
    }

    companion object {
        val T0 = MonoNanos(10 * MonoNanos.PER_SECOND)
        val SUBJECTS = with(DialogFixtures) { listOf(EXPLICIT, ONE_SLOT, NO_SLOTS, HAZARD, ASK, IMPLICIT, IMPLICIT_8, SCREEN, ANSWER) }
    }
}
