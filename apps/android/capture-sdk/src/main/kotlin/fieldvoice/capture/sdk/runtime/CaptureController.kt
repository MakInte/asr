@file:OptIn(RecordingAuthority::class)

package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.kws.KeywordListener
import fieldvoice.capture.sdk.kws.toCaptureEvent
import fieldvoice.capture.sdk.review.ReviewCandidate
import fieldvoice.capture.sdk.review.ReviewCoordinator
import fieldvoice.capture.sdk.speech.BusyReason
import fieldvoice.capture.sdk.speech.SpeechAction
import fieldvoice.capture.sdk.speech.SpeechMessage
import fieldvoice.capture.sdk.speech.SpeechScheduler
import fieldvoice.capture.sdk.session.ChunkAudioFinalizer
import fieldvoice.capture.sdk.session.LocationTrailSlices
import fieldvoice.capture.sdk.session.PartRelease
import fieldvoice.capture.sdk.state.CaptureEvent
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.capture.sdk.state.NotifyKind
import fieldvoice.capture.sdk.state.SensingMode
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
import fieldvoice.core.model.GnssFix
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.ClockChangeKind
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.GapCause
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.ThermalStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.security.FileCipher
import fieldvoice.core.telemetry.Metrics
import fieldvoice.storage.EventLogWriter
import fieldvoice.storage.EventRouter
import fieldvoice.storage.JsonlEventLog
import fieldvoice.storage.LiveEventCopy
import fieldvoice.storage.SealResult
import fieldvoice.storage.Sealer
import fieldvoice.storage.SessionFileStore
import fieldvoice.sync.upload.UploadScheduler
import fieldvoice.wakeword.api.KeywordRole
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.VadTransition
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/**
 * The capture state machine's effect runner (08 §1.8 `CaptureController` + `EffectRunner`):
 * [CaptureReducer] decides, this class does, and feeds back what happened (`ServiceStarted`,
 * `AudioStarted`/`AudioFailed`, `FinalizeDone`, mic health) as events.
 *
 * **One thread.** Every method must be called from the same thread (the service's `fv-capture-state`
 * executor, T5 in 08 §4.1); JVM tests call it directly. [tick] is the 250 ms heartbeat: it drains
 * audio signals into the event logs and the reducer, moves kept audio from the ring into PCM parts,
 * encodes closed parts, writes periodic clock anchors and dispatches `Tick` (every timeout). Encoding
 * and sealing still run here, so `Seal` completes synchronously and its `FinalizeDone` is queued at
 * once (08 §4.1's encoder thread T4 comes with T2.3/T2.4).
 *
 * The only place a [RecordingSession] is minted: on [Effect.OpenSession] (and for the same Session
 * when the recorder restarts in a new epoch); each one is revoked by [Effect.CloseSession].
 * Idle audio never leaves the ring (10 §0 item 1).
 *
 * Room rows (T2.6): [index] gets the RECORDING row when `open.json` is written, each encoded chunk,
 * CLOSING with the `end`, and the seal's outcome. Uploads: every
 * encoded chunk and every `KickUpload` effect kick [uploads], so chunks stream while recording.
 *
 * Listening (T3.2): with a [listener], every heartbeat first pumps the ring's new audio through the
 * VAD-gated keyword spotter for the reducer's current keyword set, and dispatches what it heard
 * (keywords, speech start/end) before the keep cursor moves, so a wake opens its Session while the
 * pre-roll is still in the ring. The spotter runs on this thread, not 08 §4.1's T2: one 250 ms block
 * decodes in a few ms (T3.1 measured RTF 0.009 on the emulator). Without a listener (no models on the
 * device) only buttons record.
 *
 * "Continue" (T3.3): a closed Session's writer and log stay parked until its `Seal` or `Trash`;
 * `ReopenSession` re-attaches the log and keeps audio again from the frame the reducer names (the
 * old end, so the audio has no hole), with a new capability. Chunk numbering carries on.
 *
 * Voice review (T4.4): with a [review] coordinator, each heartbeat ends with its turn (08 §6.1: it
 * voices a report only in Idle, 2 s after the last speech). While its dialog runs it chooses the keyword
 * set (`review`, `review_tts` while it talks) and takes the review commands the listener hears; a wake
 * still goes to the reducer, and the new report interrupts the dialog.
 *
 * Environment (red team): [battery], [thermal] and [clockChanged] come from the service's receivers;
 * free space ([freeBytes], the recording volume) is read every [storageEveryNs] on the heartbeat and
 * right before a shift or a recording starts. They feed the reducer's storage, battery and thermal
 * guards (rows 15–17, 39–40, E17) and the clock-change row 61. A write error while recording (a full
 * or failing disk) is not left to repeat every tick: it re-reads the free space and, if the report is
 * still recording, raises `AudioFailed`, which seals what was saved and stops the recorder.
 *
 * Not built yet, so dropped here: earbud routing (`RouteMic` answers `RouteFailed`; T1.8).
 * `PersistSnapshot` goes to [snapshots] (T2.9). Earcons, speech, haptics and alerts go to [CaptureHost.cue].
 */
class CaptureController(
    private val capture: AudioCapture,
    private val signals: SignalSource,
    private val clock: MonoClock,
    private val reducer: CaptureReducer,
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
    /** The Room rows of what this controller writes (T2.3 tables, wired in T2.6). */
    private val index: SessionIndex = SessionIndex.None,
    /** Upload kicks: the in-service uploader during a shift (F4). */
    private val uploads: UploadScheduler = UploadScheduler.None,
    /** The recovery snapshot (08 §2.6): `PersistSnapshot` and the 60 s heartbeat (T2.9). */
    private val snapshots: SnapshotStore = SnapshotStore.None,
    private val heartbeatEveryNs: Long = 60 * MonoNanos.PER_SECOND,
    /** The wake word and VAD (T3.2); null = buttons only. */
    listener: KeywordListener? = null,
    /** Voice review (T4.4); null = screen review only. */
    private val review: ReviewCoordinator? = null,
    /** Battery % per shift (T5.18): measured at the shift's start and its normal end. */
    private val shiftBattery: ShiftBattery = ShiftBattery(BatteryGauge.None, Metrics.NONE),
    /** Free bytes on the volume that holds the Session packages; null when unknown. */
    private val freeBytes: () -> Long? = { null },
    private val storageEveryNs: Long = 5 * MonoNanos.PER_SECOND,
    /** The phone's own lines (Rscribe T7.8): alerts, reminders, the briefing; null = none spoken. */
    private val speech: SpeechScheduler? = null,
    private val speechOut: SpeechOut = SpeechOut.None,
    /** 04 §1.2 verbose mode: quiet mode drops the scheduler's `verboseOnly` lines. */
    private val verbose: () -> Boolean = { true },
    /** Dispatch messages said and acknowledged by voice (Rscribe T7.17). */
    private val acks: DispatchAcks = DispatchAcks.None,
    private val ackWindowNs: Long = ACK_WINDOW_MS * MonoNanos.PER_MS,
    /** Voice commands to carry out (Rscribe T8.5). */
    private val commands: VoiceCommandSink = VoiceCommandSink.None,
) {
    private var listener: KeywordListener? = listener

    private val backend by lazy(LazyThreadSafetyMode.NONE, flacBackend)
    private val sealer by lazy(LazyThreadSafetyMode.NONE) {
        Sealer(store, ChunkAudioFinalizer(cipher, backend), LocationTrailSlices(trail.trail))
    }

    private val _model = MutableStateFlow(CaptureModel())
    val model: StateFlow<CaptureModel> = _model.asStateFlow()

    /** The keyword set the reducer asked for; [tick] listens with it, or with the review dialog's over `idle`. */
    var keywordSet: KeywordSetName = KeywordSetName.NONE
        private set

    /**
     * What the listener runs now: the review dialog's set while one runs in Idle, else ACK in the window after a
     * dispatch message was said (T7.17), else the reducer's.
     */
    val listeningSet: KeywordSetName
        get() = if (keywordSet == KeywordSetName.IDLE) {
            review?.keywordSet ?: if (ackOpen(clock.mono())) KeywordSetName.ACK else keywordSet
        } else {
            keywordSet
        }

    /** The message said last and until when "got it" acknowledges it (T7.17); null when no window is open. */
    private var ackWindow: Pair<String, MonoNanos>? = null

    private fun ackOpen(now: MonoNanos): Boolean {
        val w = ackWindow ?: return false
        if (now < w.second) return true
        ackWindow = null
        return false
    }

    @Volatile private var router: EventRouter? = null
    private var shiftLog: JsonlEventLog? = null
    private var anchors: ClockAnchorPolicy? = null
    private var lastFlush = 0L
    private var lastHeartbeat = 0L
    private var trailMode: LocationMode? = null

    /** The last GNSS fix (provider `gps`, not mocked, this boot), for clock anchors. Written by [onTrailPoint]. */
    @Volatile private var gnss: GnssFix? = null

    /** Environment readings already given to the reducer (repeats are dropped). */
    private var lastBattery: CaptureEvent.Battery? = null
    private var lastThermal: ThermalStatus? = null
    private var lastStorageAt: Long? = null

    private class OpenRecording(
        val id: SessionId,
        val writer: SessionAudioWriter,
        val encoder: ChunkEncoder,
        val capabilities: MutableList<RecordingSession>,
    )
    private var rec: OpenRecording? = null

    /** Open Sessions' event lines in memory, for the urgent partial upload (T3.6). Read from the upload thread. */
    private val live = java.util.concurrent.ConcurrentHashMap<String, LiveEventCopy>()

    /** Closed Sessions waiting for `Seal`/`Trash`: their detached event logs. */
    private val closed = HashMap<SessionId, EventLogWriter?>()

    /** Closed Sessions' writers, kept for a "continue" until `Seal`/`Trash` (their capabilities are revoked). */
    private val parked = HashMap<SessionId, OpenRecording>()

    private val pending = ArrayDeque<CaptureEvent>()
    private var dispatching = false
    private var notify = false

    /** Feeds [e] to the reducer and runs its effects; events raised by effects are handled after. */
    fun dispatch(e: CaptureEvent) {
        pending.addLast(e)
        if (dispatching) return
        dispatching = true
        try {
            while (pending.isNotEmpty()) {
                val ev = pending.removeFirst()
                val before = _model.value
                val t = reducer.reduce(before, ev)
                _model.value = t.model
                notify = false
                // The recovery snapshot is written ahead of the transition's other effects, so a death while
                // they run (closing, sealing) is recovered as the state being entered (08 §2.6).
                t.effects.sortedBy { if (it is Effect.PersistSnapshot) 0 else 1 }.forEach { run(it) }
                if (notify || t.model.state != before.state) host.publish(_model.value)
            }
        } finally {
            dispatching = false
        }
    }

    // ---- entry points (all on the state thread) ------------------------------------------------

    /** The service is already in the foreground (F11): only a visible Activity or a notification starts it. */
    /** [fromVisibleUi]: started by a resumed Activity (app or trampoline), not a background path (F11). */
    fun startShift(source: Trigger, fromVisibleUi: Boolean = source == Trigger.APP_BUTTON) {
        checkStorage(force = true) // row 1 needs room to start
        dispatch(CaptureEvent.StartShift(clock.mono(), source, fromVisibleUi))
    }

    /** [urgent]: the Hazard button (T3.6): starts an urgent report, or marks the one recording now urgent. */
    fun recordNow(source: Trigger, urgent: Boolean = false) {
        drainSignals()
        if (_model.value.state != CaptureState.Off) checkStorage(force = true) // row 10 refuses a full disk
        dispatch(CaptureEvent.RecordNow(clock.mono(), source, capture.ring.writePos(), urgent))
    }

    /** "Mark urgent" on the recording notification (T3.6); ignored unless recording. */
    fun markUrgent() = dispatch(CaptureEvent.MarkUrgent(clock.mono()))

    /**
     * The events of Session [id] so far, while it is open (any thread): the uploader sends them for an
     * urgent Session before it is sealed (T3.6). Null once sealed or trashed.
     */
    fun liveEvents(id: String): ByteArray? = live[id]?.snapshot()

    fun stopRecording(source: Trigger) = dispatch(CaptureEvent.StopRecording(clock.mono(), source, capture.ring.writePos()))

    /** The camera opened or closed over the app (Rscribe T7.7): while open, a report's silence clock holds. */
    fun camera(open: Boolean) = dispatch(if (open) CaptureEvent.CameraOpened(clock.mono()) else CaptureEvent.CameraClosed(clock.mono()))

    fun stopShift(source: Trigger) = dispatch(CaptureEvent.StopShift(clock.mono(), source))

    /**
     * Pause listening (04 §2.5, §5.4) for [forMs] (null: until [resume]). While recording, the report
     * is sealed first (row 38). The recorder stops, so the privacy indicator goes off (row 14).
     */
    fun pause(forMs: Long?) {
        val now = clock.mono()
        dispatch(CaptureEvent.Pause(now, forMs?.let { now + it * MonoNanos.PER_MS }))
    }

    /** Ends a user pause early, or retries after an audio fault (rows 56, 59). */
    fun resume(source: Trigger) = dispatch(CaptureEvent.Resume(clock.mono(), source))

    /** The ongoing notification's `deleteIntent` (F6, row 60). */
    fun notificationDismissed() = dispatch(CaptureEvent.NotificationDismissed(clock.mono()))

    /** A trail point accepted while the shift runs (`location` event). Any thread. */
    fun onTrailPoint(p: TrailPoint) {
        if (p.provider == LocationProvider.GPS && p.mock != true && p.boot == clock.bootCount()) {
            p.fixUtcMs?.let { gnss = GnssFix(it, MonoNanos(p.tMonoNs)) }
        }
        router?.emit(p.tMonoNs, p.boot, p.toLocationEvent())
    }

    /** `ACTION_BATTERY_CHANGED` (sticky, so the first comes at once). Only a change reaches the reducer. */
    fun battery(pct: Int, charging: Boolean, powerSave: Boolean) {
        val prev = lastBattery
        if (prev != null && prev.pct == pct && prev.charging == charging && prev.powerSave == powerSave) return
        val e = CaptureEvent.Battery(clock.mono(), pct.coerceIn(0, 100), charging, powerSave)
        lastBattery = e
        dispatch(e)
    }

    /** The thermal status listener (`PowerManager.addThermalStatusListener`). Only a change reaches the reducer. */
    fun thermal(status: ThermalStatus) {
        if (status == lastThermal) return
        lastThermal = status
        dispatch(CaptureEvent.ThermalChanged(clock.mono(), status))
    }

    /** `ACTION_TIME_CHANGED` / `ACTION_TIMEZONE_CHANGED` during a shift: logged with a fresh anchor (row 61). */
    fun clockChanged(kind: ClockChangeKind) {
        if (_model.value.state == CaptureState.Off) return
        dispatch(CaptureEvent.ClockChanged(clock.mono(), kind))
    }

    /** Free space as a `Storage` event, at most every [storageEveryNs] unless [force]d. */
    private fun checkStorage(force: Boolean) {
        val now = clock.mono().value
        val last = lastStorageAt
        if (!force && last != null && now - last < storageEveryNs) return
        lastStorageAt = now
        val free = try {
            freeBytes()
        } catch (e: Exception) {
            log("free space", e)
            null
        } ?: return
        dispatch(CaptureEvent.Storage(clock.mono(), free))
    }

    /** The 250 ms heartbeat. */
    fun tick() {
        drainSignals()
        if (_model.value.state == CaptureState.Off) return
        checkStorage(force = false)
        listen()
        try {
            pumpRecording()
        } catch (e: IOException) {
            recordingWriteFailed(e)
        }
        router?.let { r ->
            anchors?.poll(0)?.let { r.emit(it.tMonoNs, it.boot, it.body, it.tUtcMs) }
            val now = clock.mono().value
            if (now - lastFlush >= flushEveryNs) {
                r.flush(true)
                lastFlush = now
            }
            if (now - lastHeartbeat >= heartbeatEveryNs) heartbeat(now)
        }
        dispatch(CaptureEvent.Tick(clock.mono(), capture.ring.writePos()))
        // T7.8: messages first (an urgent one may cut in ahead of a review); review starts only when none plays.
        speech?.let { sp ->
            val t = sp.tick(clock.mono(), _model.value, verbose(), review?.busy == true)
            if (t.preemptReview) review?.yieldTo(clock.mono())
            speak(t.actions)
        }
        review?.let {
            it.at(capture.ring.writePos())
            it.tick(clock.mono(), _model.value, otherSpeech = speech?.speaking == true)
        }
    }

    // ---- the phone's own lines (Rscribe T7.8) ----------------------------------------------------

    /** Queue a line; it is said on a later [tick] when the channel is free. */
    fun offerSpeech(message: SpeechMessage) {
        speech?.let { speak(it.offer(clock.mono(), message)) }
    }

    /** Drop the waiting lines tagged [tag]. */
    fun withdrawSpeech(tag: String) {
        speech?.let { speak(it.withdraw(tag)) }
    }

    fun speechDone(id: Long) {
        val m = speech?.done(id) ?: return
        if (m.key != SpeechScheduler.DISPATCH_MESSAGE) return
        val mid = m.args[SpeechScheduler.ARG_MESSAGE_ID] ?: return
        acks.spoken(mid)
        // "Got it" now acknowledges this one; a wake phrase still starts a report (the ACK set holds it too).
        if (keywordSet == KeywordSetName.IDLE) ackWindow = mid to (clock.mono() + ackWindowNs)
    }

    fun speechFailed(id: Long, reason: String) {
        speech?.let { speak(it.failed(id, reason)) }
    }

    /** Why the phone can't talk now (empty: free); the busy status for dispatch (T7.12). */
    fun speechBusy(): Set<BusyReason> =
        speech?.busy(clock.mono(), _model.value, review?.busy == true)
            ?: fieldvoice.capture.sdk.speech.SpeechGate.busy(clock.mono(), _model.value, 2_000)

    private fun speak(actions: List<SpeechAction>) = actions.forEach { a ->
        when (a) {
            is SpeechAction.Say -> speechOut.say(a.id, a.message)
            is SpeechAction.Tone -> speechOut.tone(a.message)
            is SpeechAction.Dropped -> speechOut.dropped(a.message, a.reason)
        }
    }

    // ---- voice review (T4.4) ---------------------------------------------------------------------

    /** The reports waiting for review (Room's list, each time it changes). */
    fun offerReviews(candidates: List<ReviewCandidate>) {
        review?.offer(clock.mono(), candidates)
    }

    /** The TTS player finished a review line. */
    fun reviewTtsDone(utteranceId: Long) {
        val r = review ?: return
        drainSignals()
        listen() // what the mic heard up to the end of the line is judged with the line still playing
        r.at(capture.ring.writePos())
        r.ttsDone(clock.mono(), utteranceId, capture.ring.writePos())
    }

    /** The TTS player started the word at [charOffset] of a review line (`onRangeStart`): the echo guard's timing. */
    fun reviewTtsProgress(utteranceId: Long, charOffset: Int) {
        review?.ttsProgress(utteranceId, charOffset, capture.ring.writePos())
    }

    /** A voice-review line for the shift log (the coordinator's `command` events). */
    fun logReviewEvent(body: EventBody) = emit(body)

    /** The TTS player couldn't say a review line ([reason]: `focus_denied`, `tts_unavailable`, …). */
    fun reviewTtsFailed(utteranceId: Long, reason: String) {
        review?.ttsFailed(clock.mono(), utteranceId, reason)
    }

    // ---- effects -------------------------------------------------------------------------------

    private fun run(e: Effect) {
        try {
            when (e) {
                is Effect.OpenShift -> openShift(e)
                is Effect.CloseShift -> {
                    review?.stop(clock.mono())
                    speech?.let { speak(it.clear()) }
                    closeShift(e)
                }
                // The service entered the foreground in onStartCommand, before this thread ran (F11).
                is Effect.StartForeground -> pending.addLast(CaptureEvent.ServiceStarted(clock.mono(), e.mic, e.location))
                Effect.StopForeground -> Unit // stopService() leaves the foreground too
                Effect.StopSelf -> host.stopService()
                is Effect.StartAudio -> startAudio(e.reason)
                Effect.StopAudio -> stopAudio()
                is Effect.KeywordSet -> keywordSet = e.set
                is Effect.Sensing -> sensing(e.mode)
                is Effect.OpenSession -> openSession(e)
                is Effect.CloseSession -> closeSession(e)
                is Effect.ReopenSession -> reopenSession(e)
                is Effect.Seal -> seal(e.id, e.reason, finalize = true)
                is Effect.Trash -> seal(e.id, EndReason.CANCELLED, finalize = false)
                is Effect.Log -> emit(e.body)
                is Effect.ForceClockAnchor -> emitAnchor(e.reason)
                is Effect.WakeLock -> host.wakeLock(e.hold, e.timeoutMs)
                is Effect.Notify -> {
                    notify = true
                    if (e.kind == NotifyKind.COMPACT) host.notificationDismissed()
                }
                is Effect.Earcon, is Effect.Speak, is Effect.Haptic, is Effect.Alert -> host.cue(e)
                is Effect.RouteMic -> pending.addLast(CaptureEvent.RouteFailed(clock.mono(), "earbud_route_not_built"))
                is Effect.KickUpload -> e.id?.let {
                    // The hint may come after the start: the row (and so the server, on the next run) learns it first.
                    if (e.urgent) index.sessionUrgent(it)
                    uploads.kick(it.value, e.urgent)
                } ?: uploads.kickAll()
                is Effect.PersistSnapshot -> persist(e.model)
                is Effect.VoiceCommand -> commands.heard(e.command, e.keywordId)
                Effect.ClearRoute -> Unit
            }
        } catch (t: Exception) {
            log("effect $e failed", t)
            runCatching { emit(EventBody.Error("effect_failed", "${e.javaClass.simpleName}: ${t.message}".take(500))) }
            if (e is Effect.OpenSession) {
                abandonSession()
                pending.addLast(CaptureEvent.SessionOpenFailed(clock.mono(), e.id, t.message ?: t.javaClass.simpleName))
            }
        }
    }

    /**
     * Audio could not be written: the mic must not stay live for a report that saves nothing. A full disk
     * seals it as `storage` (row 39); anything else as a mic fault, which stops the recorder until a tap.
     */
    private fun recordingWriteFailed(e: IOException) {
        log("recording write failed", e)
        emit(EventBody.Error("write_failed", "${e.javaClass.simpleName}: ${e.message}".take(500)))
        checkStorage(force = true)
        if (_model.value.state is CaptureState.Recording) {
            dispatch(CaptureEvent.AudioFailed(clock.mono(), WRITE_FAILED, "write_failed: ${e.message}".take(500)))
        }
    }

    /** Runs a write of [what]; an [IOException] is logged and swallowed so closing a Session still finishes. */
    private inline fun writeOrLog(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            log("$what failed", e)
            emit(EventBody.Error("write_failed", "$what: ${e.javaClass.simpleName}: ${e.message}".take(500)))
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
        anchors = ClockAnchorPolicy(clock, zoneId, latestGnss = { gnss })
        emitAnchor(AnchorReason.STATE)
        lastFlush = clock.mono().value
        lastHeartbeat = lastFlush
        runCatching { shiftBattery.opened(lastFlush) }.onFailure { log("shift battery", it) }
        index.shiftOpened(
            ShiftRecord(
                e.shift, identity.tool.id, identity.userId, identity.device.deviceId,
                clock.wallMillis(), lastFlush, clock.bootCount(), zoneId(),
            ),
        )
    }

    /** 08 §2.6: the snapshot follows every change of state class; Off clears it (nothing to recover). */
    private fun persist(model: CaptureModel) {
        if (model.state == CaptureState.Off) snapshots.clear()
        else snapshots.save(RecoverySnapshot.of(model, clock.bootCount(), clock.wallMillis(), clock.mono().value))
    }

    /** The service is alive (08 §2.5 E7): the snapshot's and the shift row's heartbeat, every 60 s. */
    private fun heartbeat(now: Long) {
        lastHeartbeat = now
        val utc = clock.wallMillis()
        snapshots.heartbeat(utc, now)
        _model.value.shift?.let { index.heartbeat(it.id, utc, now) }
    }

    private fun startAudio(reason: EpochReason) {
        if (capture.isRunning) return
        try {
            capture.start(captureConfig, reason)
        } catch (t: AudioStartException) {
            log("audio start failed", t)
            drainSignals()
            pending.addLast(CaptureEvent.AudioFailed(clock.mono(), -1, t.message ?: "audio_start_failed"))
        }
        drainSignals()
    }

    private fun stopAudio() {
        if (capture.isRunning) capture.stop()
        drainSignals()
    }

    private fun sensing(mode: SensingMode) {
        val want = when (mode) {
            SensingMode.OFF -> null
            SensingMode.IDLE, SensingMode.PAUSED -> LocationMode.IDLE
            SensingMode.RECORDING -> LocationMode.RECORDING
        }
        val now = trailMode
        when {
            want == now -> Unit
            want == null -> trail.stop()
            now == null -> trail.start(want)
            else -> trail.setMode(want)
        }
        trailMode = want
    }

    private fun closeShift(e: Effect.CloseShift) {
        drainSignals()
        router?.flush(true)
        router = null
        anchors = null
        lastStorageAt = null
        shiftLog?.close()
        shiftLog = null
        runCatching { shiftBattery.closed(clock.mono().value) }.onFailure { log("shift battery", it) }
        index.shiftClosed(e.shift)
    }

    private fun openSession(e: Effect.OpenSession) {
        drainSignals()
        val r = checkNotNull(router) { "no shift log" }
        // The epoch the trigger saw; if the recorder restarted in between (or is starting now), start
        // at the current epoch's head with no pre-roll.
        val current = checkNotNull(capture.epoch.value) { "audio is not running" }
        val (startFrame, preRoll) =
            if (current.index == e.epoch) e.startFrame.value to e.preRollMs
            else capture.ring.writePos().value to 0
        val open = sessionOpen(e, current.index, startFrame, preRoll)
        val dir = store.create(open)
        index.sessionOpened(open, dir.root.path)
        val events = LiveEventCopy(store.openEventLog(e.id)).also { live[e.id.value] = it }
        r.attachSession(events)?.let { stale ->
            log("a session log was still attached", null)
            stale.close()
        }
        emitAnchor(AnchorReason.SESSION_OPEN)
        emit(EventBody.SessionStart(e.id.value, e.shift.value, e.trigger, current.index, startFrame, preRoll, SessionPurpose.REPORT))
        val cap = RecordingSession.open(e.id, current, FramePos(startFrame), preRoll)
        val writer = SessionAudioWriter(capture.ring, cap, PcmChunkWriter(e.id, dir.audio, cipher))
        val encoder = ChunkEncoder(e.id, dir.audio, cipher, backend)
        encoder.onBackendFailure = { seq, id, why -> emit(EventBody.Error("flac_backend_failed", "seq=$seq $id: $why".take(500))) }
        rec = OpenRecording(e.id, writer, encoder, mutableListOf(cap))
        capture.requestAnchor()
    }

    private fun sessionOpen(e: Effect.OpenSession, epoch: Int, startFrame: Long, preRollMs: Int): SessionOpen {
        val route = capture.currentRoute()
        return SessionOpen(
            schemaVersion = SessionManifest.SCHEMA_VERSION,
            sessionId = e.id.value,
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
            urgentHint = e.urgentHint.takeIf { it },
        )
    }

    /** Stops keeping audio at [Effect.CloseSession.endFrame] (or the ring head), logs `end`, revokes. */
    private fun closeSession(e: Effect.CloseSession) {
        val r = rec
        if (r == null || r.id != e.id) {
            // Open (or a reopen) failed earlier: seal whatever exists. A failed reopen left the log parked here.
            val detached = router?.detachSession()
            if (detached != null || e.id !in closed) closed[e.id] = detached
            return
        }
        val hint = e.endFrame?.value
        val epochNow = capture.epoch.value
        if (hint == null || epochNow?.index != r.writer.cursorEpoch || !capture.isRunning) writeOrLog("pump at close") { pumpRecording() }
        val endEpoch = r.writer.cursorEpoch
        val live = epochNow?.index == endEpoch && capture.isRunning
        val head = if (live) capture.ring.writePos().value else r.writer.position
        val endFrame = if (live && hint != null) hint.coerceIn(r.writer.position, head) else head
        // A failing disk must not leave the Session open (capability live, writer attached): close it anyway.
        writeOrLog("finish at close") {
            val fin = r.writer.finish(endFrame)
            logLost(fin)
            fin.closed.forEach { encode(r, it) }
        }
        emit(EventBody.End(e.reason, endEpoch, endFrame, phrase = e.phrase))
        index.sessionClosing(e.id, e.reason, endFrame)
        emitAnchor(AnchorReason.SESSION_CLOSE)
        r.capabilities.forEach { it.revoke() }
        rec = null
        parked[e.id] = r
        if (capture.isRunning) capture.requestAnchor()
        closed[e.id] = router?.detachSession()
    }

    /**
     * "Continue": keeps the Session's audio again from [Effect.ReopenSession.atFrame] (clamped to the
     * ring head; the new epoch's head if the recorder restarted since the close) and re-attaches its log.
     */
    private fun reopenSession(e: Effect.ReopenSession) {
        drainSignals()
        val r = parked.remove(e.id)
        val log = closed.remove(e.id)
        val router = router
        val current = capture.epoch.value
        if (r == null || router == null || current == null || !capture.isRunning) {
            log?.let { closed[e.id] = it }
            r?.let { parked[e.id] = it }
            emit(EventBody.Error("reopen_failed", "${e.id.value}: ${if (r == null) "not parked" else "audio is not running"}"))
            pending.addLast(CaptureEvent.SessionOpenFailed(clock.mono(), e.id, "reopen_failed"))
            return
        }
        log?.let { router.attachSession(it)?.let { stale -> log("a session log was still attached", null); stale.close() } }
        val head = capture.ring.writePos().value
        val from = if (current.index == r.writer.cursorEpoch) e.atFrame.value.coerceIn(0, head) else head
        val cap = RecordingSession.open(e.id, current, FramePos(from), preRollMs = 0)
        r.capabilities += cap
        r.writer.continueWith(cap)?.let { encode(r, it) }
        rec = r
        index.sessionReopened(e.id)
        emitAnchor(AnchorReason.SESSION_OPEN)
        capture.requestAnchor()
    }

    /** [finalize]: report `FinalizeDone` (Seal); a Trash expects none. */
    private fun seal(id: SessionId, reason: EndReason, finalize: Boolean) {
        parked.remove(id)
        live.remove(id.value)
        val logFile = closed.remove(id)
        val result = try {
            sealer.seal(id, logFile, reason)
        } catch (t: Exception) {
            log("seal $id failed", t)
            SealResult.Unrecoverable(t.message ?: t.javaClass.simpleName)
        }
        if (result !is SealResult.Sealed && result != SealResult.Cancelled) emit(EventBody.Error("seal_failed", "${id.value}: $result".take(500)))
        index.sessionSealed(id, result)
        // Parts the seal itself encoded (the last ones) are covered by the manifest now.
        if (result is SealResult.Sealed) runCatching { PartRelease.releaseSealed(store.dir(id).audio, result.manifest) }
        onSealed(id, result)
        if (finalize) {
            val ok = result is SealResult.Sealed
            pending.addLast(CaptureEvent.FinalizeDone(clock.mono(), id, ok, if (ok) null else result.toString()))
        }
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
            if (_model.value.state == CaptureState.Off) continue
            // Reducer events use the state thread's clock so their times never go backwards.
            val now = clock.mono()
            when (s) {
                is AudioSignal.EpochStarted -> CaptureEvent.AudioStarted(now, s.epoch)
                is AudioSignal.ClientSilenced -> CaptureEvent.ClientSilenced(now, s.silenced, s.otherApp)
                is AudioSignal.ZeroRun -> CaptureEvent.ZeroRun(
                    now, if (s.ended) s.frames * 1_000 / captureConfig.sampleRate else captureConfig.zeroRunMs.toLong(), s.ended,
                )
                is AudioSignal.RouteChanged -> CaptureEvent.RouteChanged(now, s.from.wire, s.to.wire)
                is AudioSignal.CallState -> CaptureEvent.CallState(now, s.inCall)
                is AudioSignal.CaptureFailed -> CaptureEvent.AudioFailed(now, s.code, s.detail)
                // A read error: core-audio reopens the recorder itself (T1.3) and the gap is logged above,
                // so rows 18/19/41 (AudioReadError) are for an AudioCapture that doesn't.
                is AudioSignal.ReadError, is AudioSignal.Anchor, is AudioSignal.Overrun -> null
            }?.let { pending.addLast(it) }
        }
        if (!dispatching && pending.isNotEmpty()) dispatch(pending.removeFirst())
    }

    /**
     * Runs the listener over the ring's new audio and dispatches what it heard. Times are the state
     * clock's now (≤ 250 ms late; frames in the events are exact). A listener that throws is turned off
     * for the rest of the process, with one `error` event: buttons still record.
     */
    private fun listen() {
        val l = listener ?: return
        val heard = try {
            l.pump(capture.ring, listeningSet)
        } catch (t: Throwable) {
            // Exceptions, and LinkageError: a missing or wrong-ABI sherpa-onnx library throws
            // UnsatisfiedLinkError on first load. Anything else (OOM, …) is not ours to swallow.
            if (t !is Exception && t !is LinkageError) throw t
            log("listener failed; wake word off", t)
            emit(EventBody.Error("kws_failed", (t.message ?: t.javaClass.name).take(500)))
            listener = null
            runCatching { l.close() }
            return
        }
        if (heard.isEmpty()) return
        val now = clock.mono()
        val head = capture.ring.writePos()
        review?.at(head)
        heard.forEach { ev ->
            // An acknowledgment is the controller's own (T7.17); the reducer never sees one.
            if (ev is ListenEvent.Keyword && ev.detection.keyword.role == KeywordRole.ACK) {
                acknowledge(now)
                return@forEach
            }
            // Review commands go to the dialog while one runs; everything else (a wake, the VAD) to the reducer.
            if (ev is ListenEvent.Keyword && review?.active == true && review.heard(now, ev.detection)) return@forEach
            if (ev is ListenEvent.Vad && ev.transition is VadTransition.SpeechStart) review?.vadSpeechStart(now)
            pending.addLast(ev.toCaptureEvent(now, head))
        }
        if (!dispatching && pending.isNotEmpty()) dispatch(pending.removeFirst())
    }

    /** "Got it" in the window after a dispatch message: acknowledged, with the ack earcon. Late ones are dropped. */
    private fun acknowledge(now: MonoNanos) {
        val (mid, _) = ackWindow?.takeIf { ackOpen(now) } ?: return
        ackWindow = null
        acks.acknowledged(mid)
        host.cue(Effect.Earcon(EarconKind.ACK))
    }

    /** Releases the listener's engines (the service's onDestroy). */
    fun close() {
        listener?.close()
        listener = null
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

    companion object {
        /** `AudioFailed.code` when the recorder ran but its audio could not be written. */
        private const val WRITE_FAILED = -2

        /** How long after a dispatch message is said "got it" acknowledges it (T7.17). */
        const val ACK_WINDOW_MS = 10_000L
    }

    private fun encode(r: OpenRecording, part: ClosedPart) {
        val chunk = r.encoder.encode(part)
        emit(chunk.toEvent())
        index.chunkEncoded(r.id, chunk)
        // The `chunk` event is a state-class line, fsynced by the append above: from here the sealer rebuilds
        // this chunk from the FLAC and the logged event (ChunkAudioFinalizer), so the part can go (T2.9).
        if (router?.sessionLog != null) {
            try {
                r.encoder.release(part)
            } catch (t: java.io.IOException) {
                log("release part ${part.file.name}", t)
            }
        }
        uploads.kick(r.id.value, (_model.value.state as? CaptureState.Recording)?.urgentHint == true)
    }
}
