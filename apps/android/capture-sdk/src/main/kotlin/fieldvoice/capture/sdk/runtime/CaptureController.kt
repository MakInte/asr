@file:OptIn(RecordingAuthority::class)

package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.session.ChunkAudioFinalizer
import fieldvoice.capture.sdk.session.LocationTrailSlices
import fieldvoice.capture.sdk.state.CaptureEvent
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.ShiftState
import fieldvoice.capture.sdk.state.SimpleCaptureReducer
import fieldvoice.context.sensors.trail.toLocationEvent
import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.AudioEvents
import fieldvoice.core.audio.AudioSignal
import fieldvoice.core.audio.AudioStartException
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.RecordingAuthority
import fieldvoice.core.audio.RecordingSession
import fieldvoice.core.audio.chunk.ChunkEncoder
import fieldvoice.core.audio.chunk.ClosedPart
import fieldvoice.core.audio.chunk.PcmChunkWriter
import fieldvoice.core.audio.chunk.SessionAudioWriter
import fieldvoice.core.audio.flac.FlacEncoderBackend
import fieldvoice.core.model.ClockAnchorPolicy
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.GapCause
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.security.FileCipher
import fieldvoice.storage.EventLogWriter
import fieldvoice.storage.EventRouter
import fieldvoice.storage.JsonlEventLog
import fieldvoice.storage.SealResult
import fieldvoice.storage.Sealer
import fieldvoice.storage.SessionFileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The capture state machine plus its effect runner (08 §1.8 `CaptureController` + `EffectRunner`),
 * T1.7 edition: [SimpleCaptureReducer] decides, this class does.
 *
 * **One thread.** Every method must be called from the same thread (the service's `fv-capture-state`
 * executor, T5 in 08 §4.1); JVM tests call it directly. [tick] is the 250 ms heartbeat: it drains
 * audio signals into the event logs, moves kept audio from the ring into PCM parts, encodes closed
 * parts, and writes periodic clock anchors. Encoding and sealing also run here for now (T2.1/T2.3
 * move them to the encoder thread T4).
 *
 * The only place a [RecordingSession] is minted: on the reducer's [Effect.OpenSession] (and for the
 * same Session when the recorder restarts in a new epoch); each one is revoked when the Session closes.
 * Idle audio never leaves the ring (10 §0 item 1).
 */
class CaptureController(
    private val capture: AudioCapture,
    private val signals: SignalSource,
    private val clock: MonoClock,
    private val reducer: SimpleCaptureReducer,
    private val store: SessionFileStore,
    private val cipher: FileCipher,
    private val trail: TrailControl,
    private val host: CaptureHost,
    private val identity: CaptureIdentity,
    flacBackend: () -> FlacEncoderBackend,
    private val zoneId: () -> String,
    private val captureConfig: CaptureConfig = CaptureConfig(),
    private val onSealed: (SessionId, SealResult) -> Unit = { _, _ -> },
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    private val flushEveryNs: Long = 2 * MonoNanos.PER_SECOND,
) {
    private val backend by lazy(LazyThreadSafetyMode.NONE, flacBackend)
    private val sealer by lazy(LazyThreadSafetyMode.NONE) {
        Sealer(store, ChunkAudioFinalizer(cipher, backend), LocationTrailSlices(trail.trail))
    }

    private val _state = MutableStateFlow<ShiftState>(ShiftState.Off)
    val state: StateFlow<ShiftState> = _state.asStateFlow()

    @Volatile private var router: EventRouter? = null
    private var shiftLog: JsonlEventLog? = null
    private var anchors: ClockAnchorPolicy? = null
    private var lastFlush = 0L

    private class OpenRecording(
        val id: SessionId,
        val writer: SessionAudioWriter,
        val encoder: ChunkEncoder,
        val capabilities: MutableList<RecordingSession>,
    )
    private var rec: OpenRecording? = null

    private val pending = ArrayDeque<CaptureEvent>()
    private var dispatching = false

    /** Feeds [e] to the reducer and runs its effects; events raised by effects are handled after. */
    fun dispatch(e: CaptureEvent) {
        pending.addLast(e)
        if (dispatching) return
        dispatching = true
        try {
            while (pending.isNotEmpty()) {
                val ev = pending.removeFirst()
                val t = reducer.reduce(_state.value, ev)
                _state.value = t.state
                t.effects.forEach { run(it) }
            }
        } finally {
            dispatching = false
        }
    }

    // ---- convenience entry points (all on the state thread) ------------------------------------

    fun startShift(source: Trigger) = dispatch(CaptureEvent.StartShift(clock.mono(), source))

    fun recordNow(source: Trigger) {
        val epoch = capture.epoch.value
        dispatch(CaptureEvent.RecordNow(clock.mono(), source, epoch?.index, capture.ring.writePos().value))
    }

    fun stopRecording(source: Trigger) = dispatch(CaptureEvent.StopRecording(clock.mono(), source))

    fun stopShift(source: Trigger) = dispatch(CaptureEvent.StopShift(clock.mono(), source))

    /** A trail point accepted while the shift runs (`location` event). Any thread. */
    fun onTrailPoint(p: TrailPoint) {
        router?.emit(p.tMonoNs, p.boot, p.toLocationEvent())
    }

    /** The 250 ms heartbeat. */
    fun tick() {
        drainSignals()
        if (_state.value == ShiftState.Off) return
        pumpRecording()
        val r = router ?: return
        anchors?.poll(0)?.let { r.emit(it.tMonoNs, it.boot, it.body, it.tUtcMs) }
        val now = clock.mono().value
        if (now - lastFlush >= flushEveryNs) {
            r.flush(true)
            lastFlush = now
        }
    }

    // ---- effects -------------------------------------------------------------------------------

    private fun run(e: Effect) {
        try {
            when (e) {
                is Effect.OpenShift -> openShift(e)
                Effect.StartAudio -> startAudio()
                is Effect.StartTrail -> trail.start(e.mode)
                is Effect.SetTrailMode -> trail.setMode(e.mode)
                is Effect.OpenSession -> openSession(e)
                is Effect.CloseSession -> closeSession(e)
                Effect.StopTrail -> trail.stop()
                Effect.StopAudio -> stopAudio()
                is Effect.CloseShift -> closeShift()
                is Effect.Log -> emit(e.body)
                is Effect.WakeLock -> host.wakeLock(e.on)
                is Effect.Notify -> host.publish(e.state)
                Effect.StopService -> host.stopService()
            }
        } catch (t: Exception) {
            log("effect $e failed", t)
            runCatching { emit(EventBody.Error("effect_failed", "${e.javaClass.simpleName}: ${t.message}".take(500))) }
            if (e is Effect.OpenSession) {
                abandonSession()
                pending.addLast(CaptureEvent.SessionFailed(clock.mono(), e.session, t.message ?: t.javaClass.simpleName))
            }
        }
    }

    private fun emit(body: EventBody, tUtcMs: Long? = null) {
        router?.emit(clock.mono().value, clock.bootCount(), body, tUtcMs)
    }

    private fun emitAnchor(reason: AnchorReason) {
        val a = anchors?.anchor(reason, 0) ?: return
        router?.emit(a.tMonoNs, a.boot, a.body, a.tUtcMs)
    }

    private fun openShift(e: Effect.OpenShift) {
        val logFile = store.openShiftLog(e.shift)
        shiftLog = logFile
        router = EventRouter(logFile)
        anchors = ClockAnchorPolicy(clock, zoneId)
        emitAnchor(AnchorReason.STATE)
        lastFlush = clock.mono().value
    }

    private fun startAudio() {
        try {
            capture.start(captureConfig, EpochReason.SHIFT_START)
        } catch (t: AudioStartException) {
            log("audio start failed", t)
            drainSignals()
            pending.addLast(CaptureEvent.AudioStartFailed(clock.mono(), t.message ?: "audio_start_failed"))
        }
        drainSignals()
    }

    private fun stopAudio() {
        if (capture.isRunning) capture.stop()
        drainSignals()
    }

    private fun closeShift() {
        drainSignals()
        router?.flush(true)
        router = null
        anchors = null
        shiftLog?.close()
        shiftLog = null
    }

    private fun openSession(e: Effect.OpenSession) {
        drainSignals()
        val r = checkNotNull(router) { "no shift log" }
        // The epoch the button saw; if the recorder restarted in between, start at the new epoch's head.
        val current = checkNotNull(capture.epoch.value) { "audio is not running" }
        val (epoch, startFrame, preRoll) =
            if (current.index == e.epoch) Triple(current, e.startFrame, e.preRollMs)
            else Triple(current, capture.ring.writePos().value, 0)
        val open = sessionOpen(e, epoch.index, startFrame, preRoll)
        val dir = store.create(open)
        r.attachSession(store.openEventLog(e.session))?.let { stale ->
            log("a session log was still attached", null)
            stale.close()
        }
        emitAnchor(AnchorReason.SESSION_OPEN)
        emit(EventBody.SessionStart(e.session.value, e.shift.value, e.trigger, epoch.index, startFrame, preRoll, SessionPurpose.REPORT))
        val cap = RecordingSession.open(e.session, epoch, FramePos(startFrame), preRoll)
        val writer = SessionAudioWriter(capture.ring, cap, PcmChunkWriter(e.session, dir.audio, cipher))
        val encoder = ChunkEncoder(e.session, dir.audio, cipher, backend)
        encoder.onBackendFailure = { seq, id, why -> emit(EventBody.Error("flac_backend_failed", "seq=$seq $id: $why".take(500))) }
        rec = OpenRecording(e.session, writer, encoder, mutableListOf(cap))
        capture.requestAnchor()
    }

    private fun sessionOpen(e: Effect.OpenSession, epoch: Int, startFrame: Long, preRollMs: Int): SessionOpen {
        val route = capture.currentRoute()
        return SessionOpen(
            schemaVersion = SessionManifest.SCHEMA_VERSION,
            sessionId = e.session.value,
            shiftId = e.shift.value,
            purpose = SessionPurpose.REPORT,
            tool = identity.tool,
            app = identity.app,
            device = identity.device,
            userId = identity.userId,
            tz = zoneId(),
            boot = clock.bootCount(),
            createdUtcMs = clock.wallMillis(),
            start = SessionManifest.Start(e.trigger, e.at.value, epoch, startFrame, preRollMs),
            engines = identity.engines,
            privacy = identity.privacy,
            orgId = identity.orgId,
            locale = identity.locale,
            audio = SessionOpen.Audio(
                codec = "flac", sampleRate = captureConfig.sampleRate, channels = 1, bits = 16,
                source = captureConfig.source.wire, chunkMs = 30_000,
                routes = listOf(SessionManifest.Route(epoch, route.deviceType.name.lowercase(), route.eventName)),
            ),
            location = SessionOpen.LocationInfo(permission = trail.permission),
        )
    }

    private fun closeSession(e: Effect.CloseSession) {
        val r = rec
        if (r == null || r.id != e.session) {
            // Open failed earlier: seal whatever exists (normally nothing).
            router?.detachSession()?.let { seal(e.session, it, e.reason) }
            return
        }
        pumpRecording()
        val epochNow = capture.epoch.value
        val endEpoch = r.writer.cursorEpoch
        val endFrame = if (epochNow?.index == endEpoch && capture.isRunning) capture.ring.writePos().value else r.writer.position
        val fin = r.writer.finish(endFrame)
        logLost(fin)
        fin.closed.forEach { encode(r, it) }
        emit(EventBody.End(e.reason, endEpoch, endFrame))
        emitAnchor(AnchorReason.SESSION_CLOSE)
        r.capabilities.forEach { it.revoke() }
        rec = null
        if (capture.isRunning) capture.requestAnchor()
        val logFile = router?.detachSession()
        seal(e.session, logFile, e.reason)
    }

    private fun seal(id: SessionId, logFile: EventLogWriter?, reason: EndReason) {
        val result = try {
            sealer.seal(id, logFile, reason)
        } catch (t: Exception) {
            log("seal $id failed", t)
            SealResult.Unrecoverable(t.message ?: t.javaClass.simpleName)
        }
        if (result !is SealResult.Sealed) emit(EventBody.Error("seal_failed", "${id.value}: $result".take(500)))
        onSealed(id, result)
    }

    private fun abandonSession() {
        rec?.capabilities?.forEach { it.revoke() }
        rec = null
    }

    // ---- heartbeat work ------------------------------------------------------------------------

    private fun drainSignals() {
        val sigs = signals.drain()
        if (sigs.isEmpty()) return
        val r = router
        for (s in sigs) {
            r?.let { AudioEvents.bodies(s).forEach { b -> it.emit(s.at.value, clock.bootCount(), b) } }
            if (s is AudioSignal.CaptureFailed && _state.value != ShiftState.Off) {
                pending.addLast(CaptureEvent.MicLost(s.at, "code=${s.code} ${s.detail}"))
            }
        }
        if (!dispatching && pending.isNotEmpty()) dispatch(pending.removeFirst())
    }

    private fun pumpRecording() {
        val r = rec ?: return
        val p = r.writer.pump()
        logLost(p)
        p.closed.forEach { encode(r, it) }
        if (p.stopped == SessionAudioWriter.Stop.EPOCH_ENDED) {
            // The recorder restarted (read error, route): keep recording the same Session in the new epoch.
            val next = capture.epoch.value
            if (next != null && next.index != r.writer.cursorEpoch) {
                drainSignals()
                val cap = RecordingSession.open(r.id, next, FramePos(0), preRollMs = 0)
                r.capabilities += cap
                r.writer.continueWith(cap)?.let { encode(r, it) }
                pumpRecording()
            }
        }
    }

    private fun logLost(p: SessionAudioWriter.PumpResult) {
        p.lost.forEach { emit(EventBody.Gap(it.epoch, it.fromFrame, GapCause.OVERRUN, endFrame = it.fromFrame + it.frames)) }
    }

    private fun encode(r: OpenRecording, part: ClosedPart) {
        emit(r.encoder.encode(part).toEvent())
    }
}
