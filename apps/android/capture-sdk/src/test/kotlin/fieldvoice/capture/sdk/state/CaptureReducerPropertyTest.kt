package fieldvoice.capture.sdk.state

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.session.ClockChangeKind
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.ThermalStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.wakeword.api.KeywordRole
import org.junit.Test
import java.util.PriorityQueue
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Property tests (08 §9.1): random shifts of 10³–10⁵ events on a virtual clock, with a simulated
 * effect runner answering `StartForeground`, `StartAudio`, `Seal` and `RouteMic` the way the real one
 * does (sometimes late, sometimes failing). After every transition, invariants 1–4, 6 and 7 hold, and
 * every run ends with each opened Session sealed or trashed exactly once (2).
 *
 * Invariant 5 ("never confirm silence") belongs to the review dialog reducer (08 §6.2), which comes
 * with M4; the capture reducer emits no `Submit`.
 *
 * Hand-rolled generator (seeded `kotlin.random.Random`) rather than kotest-property/jqwik: no new
 * dependency for the build to verify, and a failure prints the seed and step to replay.
 */
class CaptureReducerPropertyTest {

    private class Sim(val seed: Long, val events: Int) {
        val rnd = Random(seed)
        val params = CaptureParams(
            vad = rnd.nextBoolean(),
            recordViaEarbud = rnd.nextInt(4) == 0,
            maxDurationMs = listOf(1_000L, 20_000L, 60_000L, 300_000L, 900_000L, 3_600_000L).random(rnd), // 1 h is clamped to 15 min
        )
        private var clockMs = 0L
        val reducer = CaptureReducer(params, UlidGenerator({ 1_700_000_000_000L + clockMs }, Random(seed)))
        var model = CaptureModel()
        var now = MonoNanos(10 * MonoNanos.PER_SECOND)
        val t0 = now
        var nextTick = now
        private var epoch = -1

        private data class Scheduled(val at: MonoNanos, val n: Long, val make: (MonoNanos) -> CaptureEvent)
        private var n = 0L
        private val queue = PriorityQueue<Scheduled>(compareBy({ it.at }, { it.n }))
        private fun schedule(delayMs: Long, make: (MonoNanos) -> CaptureEvent) {
            queue += Scheduled(now + delayMs * MonoNanos.PER_MS, n++, make)
        }

        // invariant bookkeeping
        val open = LinkedHashSet<SessionId>()
        val opened = HashSet<SessionId>()
        val closedOnce = HashSet<SessionId>()
        val terminated = HashMap<SessionId, Int>()
        private var lastOpenAt: MonoNanos? = null
        var step = 0
        var maxRecordingMs = 0L
        val stateClasses = HashSet<String>()

        private fun writePos() = FramePos((now - t0) / MonoNanos.PER_MS * 16)

        fun fail(msg: String): Nothing = kotlin.test.fail("seed=$seed step=$step: $msg\nmodel=$model")

        fun run() {
            feed(CaptureEvent.StartShift(now, Trigger.APP_BUTTON, fromVisibleUi = true))
            while (step < events) {
                val due = queue.peek()
                when {
                    due != null && due.at <= nextTick -> { queue.poll(); now = maxOf(now, due.at); feed(due.make(now)) }
                    rnd.nextInt(10) < 3 -> { now = now + rnd.nextLong(0, 250) * MonoNanos.PER_MS; if (now > nextTick) now = nextTick; feed(randomEvent()) }
                    else -> { now = nextTick; nextTick += params.tickMs * MonoNanos.PER_MS; feed(CaptureEvent.Tick(now, writePos())) }
                }
            }
            drainToOff()
        }

        /** Stop the shift and let every pending seal finish, then check invariant 2. */
        private fun drainToOff() {
            if (model.state != CaptureState.Off) feed(CaptureEvent.StopShift(now, Trigger.APP_BUTTON))
            var guard = 0
            while (model.state != CaptureState.Off && guard++ < 1_000) {
                val due = queue.poll()
                if (due != null) { now = maxOf(now, due.at); feed(due.make(now)) }
                else { now += params.tickMs * MonoNanos.PER_MS; feed(CaptureEvent.Tick(now, writePos())) }
            }
            if (model.state != CaptureState.Off) fail("did not reach Off")
            if (open.isNotEmpty()) fail("sessions still open at Off: $open")
            val missing = opened.filter { terminated[it] != 1 }
            if (missing.isNotEmpty()) fail("invariant 2: not sealed or trashed exactly once: ${missing.associateWith { terminated[it] }}")
        }

        private fun randomEvent(): CaptureEvent {
            val e = model.env
            return when (rnd.nextInt(40)) {
                0, 1, 2, 3 -> CaptureEvent.RecordNow(now, listOf(Trigger.APP_BUTTON, Trigger.NOTIFICATION).random(rnd), writePos())
                4, 5, 6 -> CaptureEvent.StopRecording(now, Trigger.APP_BUTTON, writePos())
                7, 8, 9 -> CaptureEvent.KeywordDetected(now, ReducerFixtures.detection(KeywordRole.entries.random(rnd), maxOf(epoch, 0)), writePos())
                10, 11 -> CaptureEvent.VadSpeechStart(now, writePos())
                12, 13 -> CaptureEvent.VadSpeechEnd(now, writePos())
                14 -> CaptureEvent.CallState(now, !e.inCall)
                15 -> CaptureEvent.ClientSilenced(now, !e.clientSilenced)
                16 -> CaptureEvent.ZeroRun(now, rnd.nextLong(3_000, 6_000), ended = e.zeroSince != null)
                17 -> CaptureEvent.Pause(now, if (rnd.nextBoolean()) now + rnd.nextLong(1, 120_000) * MonoNanos.PER_MS else null)
                18 -> CaptureEvent.Resume(now, Trigger.APP_BUTTON)
                19 -> CaptureEvent.Discard(now, Trigger.NOTIFICATION)
                20 -> CaptureEvent.MarkUrgent(now)
                // Mostly healthy values, so recordings happen, with every bad one reachable.
                21 -> CaptureEvent.Storage(now, (if (rnd.nextInt(4) == 0) listOf(10L, 50L, 150L, 250L).random(rnd) else 10_000L) * CaptureParams.MB)
                22 -> CaptureEvent.Battery(now, if (rnd.nextInt(4) == 0) rnd.nextInt(0, 20) else rnd.nextInt(20, 101), charging = rnd.nextBoolean())
                23 -> CaptureEvent.ThermalChanged(now, if (rnd.nextInt(4) == 0) ThermalStatus.entries.random(rnd) else ThermalStatus.NONE)
                24 -> CaptureEvent.PermissionChanged(now, Permissions.RECORD_AUDIO, granted = rnd.nextInt(8) != 0)
                25 -> CaptureEvent.PermissionChanged(now, listOf(Permissions.FINE_LOCATION, Permissions.COARSE_LOCATION).random(rnd), rnd.nextBoolean())
                26 -> CaptureEvent.ShiftHoursEnded(now)
                27 -> if (rnd.nextInt(5) == 0) CaptureEvent.StopShift(now, Trigger.NOTIFICATION) else CaptureEvent.NotificationDismissed(now)
                28, 29 -> CaptureEvent.StartShift(now, listOf(Trigger.APP_BUTTON, Trigger.NOTIFICATION, Trigger.TILE).random(rnd), rnd.nextBoolean())
                30 -> CaptureEvent.ClockChanged(now, ClockChangeKind.entries.random(rnd))
                31 -> CaptureEvent.Connectivity(now, rnd.nextBoolean(), rnd.nextBoolean())
                32 -> CaptureEvent.AudioReadError(now, -6)
                33 -> CaptureEvent.AudioFailed(now, -3, "dead")
                34 -> CaptureEvent.TtsState(now, rnd.nextBoolean())
                35 -> CaptureEvent.RouteChanged(now, e.route, listOf("builtin", "bt_sco", "wired").random(rnd))
                37 -> if (e.cameraSince == null) CaptureEvent.CameraOpened(now) else CaptureEvent.CameraClosed(now)
                36 -> CaptureEvent.FinalizeDone(now, opened.randomOrNull(rnd) ?: ReducerFixtures.S0, rnd.nextBoolean(), null) // stray/duplicate
                else -> CaptureEvent.Tick(now, writePos())
            }
        }

        private fun feed(e: CaptureEvent) {
            step++
            val before = model
            val t = reducer.reduce(before, e)
            model = t.model
            stateClasses += model.state.javaClass.simpleName
            check(before, e, t)
            runner(t.effects)
        }

        /** The simulated effect runner: what the real one feeds back, with delays and failures. */
        private fun runner(effects: List<Effect>) {
            for (f in effects) when (f) {
                is Effect.StartForeground -> schedule(rnd.nextLong(0, 200)) { CaptureEvent.ServiceStarted(it, f.mic, f.location) }
                is Effect.StartAudio -> {
                    if (rnd.nextInt(30) == 0) schedule(rnd.nextLong(0, 100)) { CaptureEvent.AudioFailed(it, -3, "open failed") }
                    else { val ep = ++epoch; schedule(rnd.nextLong(0, 100)) { CaptureEvent.AudioStarted(it, ep) } }
                }
                is Effect.Seal -> schedule(rnd.nextLong(0, 3_000)) { CaptureEvent.FinalizeDone(it, f.id, rnd.nextInt(10) != 0, null) }
                is Effect.RouteMic -> schedule(rnd.nextLong(100, 3_000)) {
                    if (rnd.nextBoolean()) CaptureEvent.RouteReady(it, "bt_sco") else CaptureEvent.RouteFailed(it, "sco_timeout")
                }
                is Effect.OpenSession -> if (rnd.nextInt(50) == 0) schedule(0) { CaptureEvent.SessionOpenFailed(it, f.id, "disk") }
                else -> Unit
            }
        }

        private val recordingEarcons = setOf(EarconKind.WAKE, EarconKind.KNOCK, EarconKind.CAP_WARN, EarconKind.STOP)

        private fun check(before: CaptureModel, e: CaptureEvent, t: Transition) {
            val m = t.model
            // 1 + 2 (running part): at most one open Session; Seal/Trash only once, only for opened ids.
            for (f in t.effects) when (f) {
                is Effect.OpenSession -> {
                    if (f.id in opened) fail("session ${f.id} opened twice")
                    open += f.id; opened += f.id
                    if (open.size > 1) fail("invariant 1: two sessions open: $open")
                    lastOpenAt?.let { if (f.at < it) fail("invariant 6: OpenSession time went backwards") }
                    lastOpenAt = f.at
                }
                is Effect.CloseSession -> {
                    if (f.id !in open) fail("CloseSession for a session that isn't open: ${f.id}")
                    if (!closedOnce.add(f.id)) fail("CloseSession twice for ${f.id}")
                }
                is Effect.Seal, is Effect.Trash -> {
                    val id = if (f is Effect.Seal) f.id else (f as Effect.Trash).id
                    if (id !in opened) fail("Seal/Trash for unknown session $id")
                    if (id !in closedOnce) fail("Seal/Trash before CloseSession for $id")
                    terminated[id] = (terminated[id] ?: 0) + 1
                    if (terminated[id]!! > 1) fail("invariant 2: $id sealed/trashed twice")
                    open -= id
                }
                else -> Unit
            }
            when (val s = m.state) {
                is CaptureState.Recording -> if (open != setOf(s.session)) fail("Recording ${s.session} but open=$open")
                is CaptureState.Closing -> if (open != setOf(s.rec.session)) fail("Closing ${s.rec.session} but open=$open")
                else -> if (open.isNotEmpty()) fail("${s.wire} with an open session: $open")
            }
            // 3: no StartAudio without the mic permission or in a user pause.
            if (t.effects.any { it is Effect.StartAudio }) {
                if (!m.env.micGranted) fail("invariant 3: StartAudio without RECORD_AUDIO")
                if ((m.state as? CaptureState.Paused)?.reason is PauseReason.User) fail("invariant 3: StartAudio in Paused(User)")
            }
            // 4: no earcon/speech in a call; while recording only the recording earcons and verbose speech.
            if (m.env.inCall && t.effects.any { it is Effect.Earcon || it is Effect.Speak }) fail("invariant 4: cue during a call: ${t.effects}")
            if (m.state is CaptureState.Recording) {
                t.effects.filterIsInstance<Effect.Earcon>().firstOrNull { it.kind !in recordingEarcons }?.let { fail("invariant 4: $it while recording") }
                t.effects.filterIsInstance<Effect.Speak>().firstOrNull { !it.verboseOnly }?.let { fail("invariant 4: $it while recording") }
            }
            // 6: the model's clocks never run ahead of the event that set them.
            when (val s = m.state) {
                is CaptureState.Idle -> if (s.since > e.at) fail("invariant 6: Idle.since in the future")
                is CaptureState.Recording -> if (s.startedAt > e.at || s.lastSpeechAt > e.at) fail("invariant 6: Recording times in the future")
                is CaptureState.Paused -> if (s.since > e.at) fail("invariant 6: Paused.since in the future")
                else -> Unit
            }
            // 7: Recording.duration ≤ maxDuration + tick.
            (m.state as? CaptureState.Recording)?.let { s ->
                val dur = (e.at - s.startedAt) / MonoNanos.PER_MS
                maxRecordingMs = maxOf(maxRecordingMs, dur)
                if (s.maxDurationMs > CaptureParams.MAX_DURATION_CAP_MS) fail("cap above the compiled 15 min: ${s.maxDurationMs}")
                if (dur > s.maxDurationMs + params.tickMs) fail("invariant 7: recording for $dur ms, cap ${s.maxDurationMs}")
            }
            // State-class bookkeeping: a `state` log and a snapshot exactly when the class changes.
            val changed = before.state.javaClass != m.state.javaClass
            val logs = t.effects.count { it is Effect.Log && it.body is EventBody.State }
            val snaps = t.effects.filterIsInstance<Effect.PersistSnapshot>()
            if (changed != (logs == 1) || logs > 1) fail("state log count $logs for change=$changed")
            if (changed != (snaps.size == 1) || snaps.size > 1 || (snaps.isNotEmpty() && snaps.single().model != m)) fail("snapshot mismatch")
            if (m.state == CaptureState.Off && m.shift != null) fail("Off with a shift")
            if (m.state != CaptureState.Off && m.shift == null) fail("${m.state.wire} without a shift")
            // the generator itself: event time only moves forward
            if (e.at < lastEventAt) fail("events went backwards")
            lastEventAt = e.at
        }
        private var lastEventAt = MonoNanos(0)
    }

    @Test fun `invariants hold over 200 random shifts of 2 000 events`() {
        val seen = HashSet<String>()
        var sessions = 0
        for (seed in 1L..200L) {
            val sim = Sim(seed, 2_000)
            sim.run()
            seen += sim.stateClasses
            sessions += sim.opened.size
        }
        assertEquals(setOf("Off", "Starting", "Idle", "Recording", "Closing", "Finalizing", "Paused", "Stopping"), seen, "every state reached")
        assertTrue(sessions > 1_000, "the generator opens sessions ($sessions)")
    }

    @Test fun `invariants hold over one shift of 100 000 events`() {
        val sim = Sim(seed = 42, events = 100_000)
        sim.run()
        assertTrue(sim.opened.size > 100, "sessions opened: ${sim.opened.size}")
    }

    @Test fun `long button recordings hit the cap within one tick`() {
        // Few interruptions: record and wait. The cap must cut each recording at max + ≤ 1 tick.
        for (max in listOf(CaptureParams.DEFAULT_MAX_DURATION_MS, CaptureParams.MAX_DURATION_CAP_MS, 60 * 60_000L)) {
            val p = CaptureParams(maxDurationMs = max)
            val r = CaptureReducer(p, ReducerFixtures.FixedIds())
            var m = CaptureModel()
            var now = MonoNanos(0)
            fun feed(e: CaptureEvent) { m = r.reduce(m, e).model }
            feed(CaptureEvent.StartShift(now, Trigger.APP_BUTTON, true))
            feed(CaptureEvent.ServiceStarted(now, true, true))
            feed(CaptureEvent.AudioStarted(now, 0))
            feed(CaptureEvent.RecordNow(now, Trigger.APP_BUTTON, FramePos(0)))
            val started = now
            while (m.state is CaptureState.Recording) {
                now += p.tickMs * MonoNanos.PER_MS
                feed(CaptureEvent.Tick(now, FramePos(0)))
            }
            val dur = (now - started) / MonoNanos.PER_MS
            assertEquals(p.effectiveMaxDurationMs, dur, "max=$max")
            assertTrue(dur <= CaptureParams.MAX_DURATION_CAP_MS, "compiled cap")
        }
    }
}
