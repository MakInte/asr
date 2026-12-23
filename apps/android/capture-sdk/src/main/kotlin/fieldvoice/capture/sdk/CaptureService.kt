package fieldvoice.capture.sdk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import fieldvoice.capture.sdk.bench.AudioProgress
import fieldvoice.capture.sdk.bench.BenchRunner
import fieldvoice.capture.sdk.feedback.AndroidFeedback
import fieldvoice.capture.sdk.runtime.SpeechOut
import fieldvoice.capture.sdk.runtime.DispatchAcks
import fieldvoice.capture.sdk.speech.SpeechMessage
import fieldvoice.capture.sdk.speech.SpeechScheduler
import fieldvoice.capture.sdk.kws.LazyListener
import fieldvoice.capture.sdk.kws.Listening
import fieldvoice.capture.sdk.review.AndroidReviewHost
import fieldvoice.capture.sdk.review.ReviewCoordinator
import fieldvoice.capture.sdk.review.SessionAudio
import fieldvoice.capture.sdk.runtime.AndroidBatteryGauge
import fieldvoice.capture.sdk.runtime.CaptureController
import fieldvoice.capture.sdk.runtime.CaptureHost
import fieldvoice.capture.sdk.runtime.NotificationDismissals
import fieldvoice.capture.sdk.runtime.ShiftBattery
import fieldvoice.capture.sdk.runtime.SignalQueue
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.HapticPattern
import fieldvoice.capture.sdk.stt.DraftStt
import fieldvoice.capture.sdk.stt.DraftTranscriber
import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.android.AndroidAudioCapture
import fieldvoice.core.audio.android.MediaCodecFlacEncoder
import fieldvoice.core.audio.flac.FlacSelfTest
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.review.DialogParams
import fieldvoice.core.model.review.ReviewDialog
import fieldvoice.core.model.session.Trigger
import fieldvoice.storage.DraftAttacher
import fieldvoice.storage.SealResult
import fieldvoice.sync.result.AndroidReviewNotifier
import fieldvoice.sync.check.AndroidCheckNotifier
import fieldvoice.sync.upload.InServiceUploader
import fieldvoice.sync.upload.UploadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import fieldvoice.capture.sdk.runtime.CrewAlertWatcher
import fieldvoice.capture.sdk.runtime.EtrWatcher
import fieldvoice.capture.sdk.runtime.BriefingWatcher
import fieldvoice.capture.sdk.runtime.FaultApproachWatcher
import fieldvoice.capture.sdk.runtime.AssetHints
import fieldvoice.capture.sdk.runtime.VoiceCommandRunner
import fieldvoice.capture.sdk.runtime.VoiceCommandSink
import fieldvoice.core.faults.WatchedFault
import fieldvoice.sync.faults.FaultCatalog
import fieldvoice.sync.trail.ShiftTrailUploader

/**
 * THE capture service (08 §1.8, §8.1): a foreground service of type `microphone|location` that hosts
 * the audio epoch (T1.3), the location trail (T1.5), the shift log and Session packages (T1.6) and
 * the chunk writer (T1.4) for the length of a shift.
 *
 * Not exported, no intent filter: it is started only by [CaptureIntents] (Start shift from a visible
 * Activity, or a button on its own notification, F11). `START_NOT_STICKY`: after a kill the shift is
 * over; the system can't restart a microphone FGS from the background anyway (F11/F12).
 *
 * All capture work runs on one thread, `fv-capture-state` ([CaptureController] is single-threaded).
 */
class CaptureService : Service(), CaptureHost {
    private lateinit var executor: ScheduledExecutorService
    private lateinit var controller: CaptureController
    private lateinit var capture: AudioCapture
    private lateinit var notifications: CaptureNotifications
    private var wakeLock: PowerManager.WakeLock? = null
    /** Only when `CaptureSdkConfig.mediaButtonTrigger` is on (off by default, 10 §3 T3). */
    private var mediaButton: MediaButtonTrigger? = null
    /** Read by the feedback thread: earcons and speech only while in the foreground (F5). */
    @Volatile private var inForeground = false
    /** Earcons, speech and haptics (T3.4), on their own thread. */
    private lateinit var feedback: AndroidFeedback
    /** The approach alert's thread (T6.14); null before [onCreate] and after [onDestroy]. */
    private var faultIo: java.util.concurrent.ScheduledExecutorService? = null

    /** The last trail fix (Rscribe T8.5: where a voice command is carried out). */
    @Volatile private var lastFix: Pair<Double, Double>? = null
    /** SEC-29 / X5: the shift trail upload, when the org turned it on; network calls off the capture thread. */
    private var trailIo: java.util.concurrent.ScheduledExecutorService? = null
    /** Uploads during the shift (F4); created on the capture thread (it opens the encrypted database). */
    private var inService: InServiceUploader? = null
    /** F6: swipes of the ongoing notification in this shift (capture thread). */
    private val dismissals = NotificationDismissals()
    /** Bench builds only (T1.10): the 08 §9.4 battery sampler, for the life of the service. */
    private var bench: BenchRunner? = null
    /** Voice review (T4.4): Room's voice queue is watched here; its writes go to [reviewIo]. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var reviewIo: ExecutorService? = null
    /** Battery, thermal status and clock changes into the controller (red team). */
    private var environment: EnvironmentReceivers? = null

    /** Draft STT (T5.16): one low-priority thread, so a draft never competes with capture or upload. */
    private val draftIo: ExecutorService? by lazy {
        CaptureSdk.runtime().draftModels?.let {
            Executors.newSingleThreadExecutor { r -> Thread(r, "fv-draft-stt").also { t -> t.priority = Thread.MIN_PRIORITY } }
        }
    }
    private val drafter: DraftTranscriber? by lazy {
        val rt = CaptureSdk.runtime()
        val models = rt.draftModels ?: return@lazy null
        val power = getSystemService(PowerManager::class.java)
        DraftTranscriber(
            engine = { DraftStt.create(models) },
            audio = { id -> SessionAudio.read(rt.store, id)?.samples },
            existing = { id -> runBlocking { rt.uploads.repo.hasDraft(id.value) } },
            save = { d -> runBlocking { rt.uploads.repo.saveDraft(d) } },
            tooHot = { power != null && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE },
            nowUtcMs = System::currentTimeMillis,
            attach = { draft ->
                runBlocking { DraftAttacher(rt.uploads.repo, rt.store).attach(SessionId(draft.sessionId), draft).wire }
            },
        )
    }

    /** A sealed Session's draft transcript, off the capture thread; a failure only costs the draft. */
    private fun draft(id: SessionId) {
        val io = draftIo ?: return
        val d = drafter ?: return
        val telemetry = CaptureSdk.runtime().config.telemetry
        runCatching {
            io.execute {
                try {
                    telemetry.event("draft_stt", DraftTranscriber.fields(d.run(id)))
                } catch (t: Throwable) {
                    telemetry.error("draft_stt_failed", t)
                }
            }
        }
    }

    /** Upload kicks from the controller and from [CaptureSdk.onCredentialsChanged]. */
    internal val uploads: UploadScheduler = object : UploadScheduler {
        override fun kick(id: String, urgent: Boolean) { inService?.kick(id, urgent) }
        override fun kickAll() { inService?.kickAll() }
        override fun onCredentialsChanged() { inService?.onCredentialsChanged() }
    }

    override fun onCreate() {
        super.onCreate()
        val rt = CaptureSdk.runtime()
        notifications = CaptureNotifications(this).also { it.ensureChannel() }
        feedback = AndroidFeedback(
            this,
            foreground = { inForeground },
            verbose = { CaptureSdk.verboseFeedback },
            log = { name, fields -> rt.config.telemetry.event(name, fields) },
            // T7.9: the bundled voice sits with the other on-device models; a line with no offline voice is shown.
            models = java.io.File(noBackupFilesDir, "models"),
            onScreen = CaptureSdk::onUnspoken,
            onVoice = CaptureSdk::onSpeechVoice,
        ).also { it.prepare() }
        executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "fv-capture-state") }
        // First task on the capture thread, so every later controller call sees it.
        executor.execute {
            // Startup recovery (08 §2.6) must not seal a package this shift is about to write: wait for it.
            if (!CaptureSdk.awaitRecovery(RECOVERY_WAIT_MS)) rt.config.telemetry.event("startup_recovery_wait_timeout")
            guarded {
                val up = rt.uploads
                val connectivity = getSystemService(android.net.ConnectivityManager::class.java)
                inService = InServiceUploader(
                    up.uploader, up.repo, up.work,
                    log = { rt.config.telemetry.event("uploader", mapOf("detail" to it)) },
                    // Wi-Fi-only (08 §3.5): non-urgent Sessions wait for an unmetered network; urgent ones never do.
                    holdForWifi = { UploadPrefs.wifiOnly(this) && connectivity?.isActiveNetworkMetered != false },
                )
            }
        }
        val signals = SignalQueue()
        capture = CaptureSdk.micForTests?.invoke(rt.clock, signals::offer)
            ?: AndroidAudioCapture(this, rt.clock, onSignal = signals::offer)
        // T6.14: the approach alert, on its own thread (it reads the fault cache from Room).
        val watcher = FaultApproachWatcher(
            // Refreshes the nearby list (and its cache) while online; the cache answers offline.
            openFaults = { lat, lon ->
                runBlocking { rt.faults.nearby(lat, lon) }.faults.filter { it.status.open }
                    .map { WatchedFault(it.id, it.lat, it.lon, FaultCatalog.label(it.hazardType)) }
            },
            cue = ::watcherCue,
            verbose = { CaptureSdk.verboseFeedback },
            log = { name, fields -> rt.config.telemetry.event(name, fields) },
        )
        // T6.15: alerts from other crews, fetched when the server says they changed; same thread as T6.14.
        val crewWatcher = CrewAlertWatcher(
            load = { lat, lon -> runBlocking { rt.crewAlerts.nearby(lat, lon) }.alerts },
            cue = ::watcherCue,
            verbose = { CaptureSdk.verboseFeedback },
            mine = rt.crewAlerts::reportedHere,
            log = { name, fields -> rt.config.telemetry.event(name, fields) },
        )
        // T6.19: the ETR reminders, ticking on the same thread; the cache keeps time without signal.
        val etrWatcher = EtrWatcher(
            refresh = { runBlocking { rt.workOrders.mine() } },
            timers = { runBlocking { rt.workOrders.timers() } },
            cue = ::watcherCue,
            verbose = { CaptureSdk.verboseFeedback },
            log = { name, fields -> rt.config.telemetry.event(name, fields) },
        )
        // T6.35: the day's briefing, said once at the first trail point (or without one, after a wait).
        val briefingWatcher = BriefingWatcher(
            load = { lat, lon -> runBlocking { rt.briefing.today(lat, lon) } },
            cue = ::watcherCue,
            verbose = { CaptureSdk.verboseFeedback },
            log = { name, fields -> rt.config.telemetry.event(name, fields) },
        )
        // Rscribe T8.5: the spotter, built here so the nearby assets can be handed to it from the watchers' thread.
        val listener = rt.listenModels?.let { models ->
            LazyListener(Listening.engines.wake.id!!, Listening.engines.wake.modelId!!) { Listening.create(models) }
        }
        val assetHints = listener?.let { l ->
            AssetHints(
                near = { lat, lon, r, n -> rt.offlineMap.assetsNear(lat, lon, r, n).map { it.id to it.type } },
                listen = l::listenForAssets,
                nowMs = { rt.clock.mono().value / 1_000_000 },
            )
        }
        // Rscribe T8.5: a voice command heard in a report is carried out on the watchers' thread (it waits on the
        // network); what came of it is said between reports.
        val commandRunner = VoiceCommandRunner(
            orders = { rt.workOrders.mine().orders },
            setStatus = { wo, to -> rt.workOrders.setStatus(wo, to) },
            setEtr = { wo, at -> rt.workOrders.setEtr(wo, at) },
            openFaults = { lat, lon -> rt.faults.nearby(lat, lon).faults },
            moveFault = { f, to, lat, lon -> rt.faults.move(f, to, lat, lon) },
            alert = { type, lat, lon -> rt.crewAlerts.report(type, lat, lon) },
            position = { lastFix },
            camera = CaptureSdk::requestCamera,
            say = { line -> post { it.offerSpeech(SpeechScheduler.forWatcher(SpeechScheduler.VOICE_COMMAND, mapOf("line" to line))) } },
            log = { name, fields -> rt.config.telemetry.event(name, fields) },
        )
        faultIo = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fv-fault-watch") }.also {
            it.scheduleWithFixedDelay({
                runCatching { etrWatcher.tick() }
                runCatching { CaptureSdk.driveTick(rt.clock.mono().value) }
                runCatching { briefingWatcher.tick() }
            }, 0, EtrWatcher.TICK_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        val trail = AndroidTrailControl(this, rt.trail, rt.clock, executor) { p ->
            lastFix = p.lat to p.lon
            controller.onTrailPoint(p)
            // Rscribe T7.6: the moving vehicle hides the transcript editor.
            CaptureSdk.onTrailFix(p.tMonoNs, p.speedMps)
            faultIo?.execute {
                runCatching { watcher.onPoint(p.lat, p.lon) }
                runCatching { crewWatcher.onPoint(p.lat, p.lon) }
                runCatching { briefingWatcher.onPoint(p.lat, p.lon) }
                runCatching { assetHints?.onPoint(p.lat, p.lon) }
            }
        }
        CaptureSdk.serverChanges
            .filter { it == "crew_alert" || it == CaptureSdk.RESYNC }
            .onEach { faultIo?.execute { runCatching { crewWatcher.onChanged() } } }
            .launchIn(scope)
        // T7.17: each new dispatch message is said when the channel is free (urgent ones cut in between reports).
        CaptureSdk.incomingMessages
            .onEach { m ->
                rt.config.telemetry.event("message_queued", mapOf("urgent" to m.urgent))
                post { it.offerSpeech(SpeechScheduler.forWatcher(SpeechScheduler.DISPATCH_MESSAGE, messageArgs(m))) }
            }
            .launchIn(scope)
        CaptureSdk.serverChanges
            .filter { it == "work_order" || it == CaptureSdk.RESYNC }
            .onEach { etrWatcher.onChanged() }
            .launchIn(scope)
        val review = voiceReview(rt)
        controller = CaptureController(
            capture = capture,
            signals = signals,
            clock = rt.clock,
            reducer = CaptureReducer(rt.params, UlidGenerator(rt.clock)),
            store = rt.store,
            cipher = rt.cipher,
            trail = trail,
            host = this,
            identity = CaptureSdk.identityForShift(),
            flacBackend = {
                val (backend, results) = FlacSelfTest.choose(listOf(MediaCodecFlacEncoder()))
                results.forEach { rt.config.telemetry.event("flac_self_test", mapOf("result" to it.toLogString())) }
                backend
            },
            zoneId = { TimeZone.getDefault().id },
            onSealed = { id, r ->
                rt.config.telemetry.event("session_sealed", mapOf("result" to r.javaClass.simpleName))
                CaptureSdk.refreshSessions()
                if (r is SealResult.Sealed) draft(id)
            },
            log = { msg, t -> rt.config.telemetry.error("capture_controller", t, mapOf("detail" to msg)) },
            index = rt.uploads.index,
            uploads = uploads,
            shiftBattery = ShiftBattery(AndroidBatteryGauge(this), rt.uploads.metrics),
            snapshots = rt.snapshots,
            listener = listener,
            review = review,
            freeBytes = { EnvironmentReceivers.freeBytes(rt.store.baseDir) },
            speech = SpeechScheduler(),
            speechOut = speechOut(rt.config.telemetry),
            verbose = { CaptureSdk.verboseFeedback },
            // T7.17: the Room write and the receipt go on the SDK's io scope, never the capture thread.
            acks = object : DispatchAcks {
                override fun spoken(messageId: String) = CaptureSdk.messageSpoken(messageId)
                override fun acknowledged(messageId: String) = CaptureSdk.messageAckedByVoice(messageId)
            },
            commands = VoiceCommandSink { command, _ ->
                // Called on the capture thread while the report is still open: take its id for "take photo".
                val sid = (controller.model.value.state as? CaptureState.Recording)?.session?.value
                faultIo?.execute { runCatching { runBlocking { commandRunner.run(command, sid) } } }
            },
        )
        environment = EnvironmentReceivers(this, executor, ::post).also { it.start() }
        if (review != null) watchVoiceQueue(rt)
        executor.scheduleWithFixedDelay({ guarded { controller.tick() } }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        trailIo = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "fv-shift-trail") }.also {
            it.scheduleWithFixedDelay({
                runCatching {
                    if (controller.model.value.state == CaptureState.Off) return@runCatching
                    rt.uploads.shiftTrailPolicy.refresh()
                    rt.uploads.shiftTrail.tick()
                }.onFailure { t -> rt.config.telemetry.error("shift_trail_failed", t) }
            }, minOf(SHIFT_TRAIL_FIRST_MS, rt.config.shiftTrailPeriodMs), rt.config.shiftTrailPeriodMs, TimeUnit.MILLISECONDS)
        }
        CaptureSdk.attach(this)
        bench = rt.config.bench?.let { cfg ->
            BenchRunner.forService(this, cfg, rt.config.telemetry) {
                AudioProgress(capture.ring.epoch.index, capture.ring.writePos().value)
            }.also { it.start() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val trigger = CaptureIntents.trigger(intent)
        when (intent?.action) {
            CaptureIntents.ACTION_START_SHIFT -> {
                // startForegroundService: go foreground now, before the recorder opens (F11).
                if (!enterForeground()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val visible = CaptureIntents.fromVisibleUi(intent)
                post { it.startShift(trigger, visible) }
                if (CaptureSdk.runtime().mediaButtonTrigger) {
                    mediaButton = mediaButton ?: MediaButtonTrigger(this).also { it.start() }
                }
            }
            CaptureIntents.ACTION_RECORD -> post { it.recordNow(trigger) }
            CaptureIntents.ACTION_STOP_RECORDING -> post { it.stopRecording(trigger) }
            CaptureIntents.ACTION_STOP_SHIFT -> post { it.stopShift(trigger) }
            CaptureIntents.ACTION_PAUSE -> post { it.pause(CaptureIntents.DEFAULT_PAUSE_MS) }
            CaptureIntents.ACTION_RESUME -> post { it.resume(trigger) }
            CaptureIntents.ACTION_URGENT -> post { it.markUrgent() }
            CaptureIntents.ACTION_NOTIFICATION_DISMISSED -> post { if (it.model.value.state == CaptureState.Off) stopService() else it.notificationDismissed() }
            else -> post { if (it.model.value.state == CaptureState.Off) stopService() }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        mediaButton?.stop()
        mediaButton = null
        environment?.stop()
        environment = null
        // A draft in progress finishes in this process if it lives on; an unstarted one is dropped (it is a preview).
        draftIo?.shutdown()
        executor.submit { guarded { if (controller.model.value.state != CaptureState.Off) controller.stopShift(Trigger.SYSTEM) } }
        executor.submit { guarded { controller.close() } }
        scope.cancel()
        executor.shutdown()
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) CaptureSdk.telemetry.event("capture_thread_stop_timeout")
        // The dialog's last outcome (a confirm at shift end) is written before the database is left.
        reviewIo?.let {
            it.shutdown()
            if (!it.awaitTermination(REVIEW_IO_DRAIN_S, TimeUnit.SECONDS)) CaptureSdk.telemetry.event("review_io_stop_timeout")
        }
        bench?.stop()
        bench = null
        faultIo?.shutdownNow()
        faultIo = null
        CaptureSdk.driveStopped()
        trailIo?.shutdownNow()
        trailIo = null
        feedback.shutdown(FEEDBACK_DRAIN_MS)
        wakeLock(false, 0)
        // Whatever the shift didn't finish uploading continues as WorkManager work (08 §3.5).
        inService?.let { CaptureSdk.handOff(it) }
        inService = null
        CaptureSdk.detach(this)
        super.onDestroy()
    }

    /** An open Session's events so far, for the urgent partial upload (T3.6). Any thread. */
    internal fun liveEvents(id: String): ByteArray? = if (::controller.isInitialized) controller.liveEvents(id) else null

    /**
     * The voice review (T4.4), or null: it needs the wake-word models (the review set is spotted with
     * them) and `CaptureSdkConfig.voiceReview`. Slot answers are off (a "change" goes to the screen):
     * recording an answer as a mini-session is not built yet.
     */
    private fun voiceReview(rt: CaptureSdk.Runtime): ReviewCoordinator? {
        if (rt.listenModels == null || !rt.config.voiceReview) return null
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fv-review-io") }.also { reviewIo = it }
        val host = AndroidReviewHost(
            feedback = feedback,
            repo = { rt.uploads.repo },
            io = io,
            // A report left for the screen is announced even in a shift: the worker was told "on your phone".
            notifier = AndroidReviewNotifier(this) { false },
            post = ::post,
            echoCanceler = { on -> (capture as? AndroidAudioCapture)?.echoCanceler(on) ?: false },
            shiftLog = { controller.logReviewEvent(it) },
            telemetryOut = rt.config.telemetry,
            sendRevisions = { expedited -> rt.uploads.outbox.kick(expedited) },
            confirmCheck = { sid -> rt.uploads.checkScreen.confirmAsHeard(sid) },
            checkNotifier = AndroidCheckNotifier(this) { CaptureSdk.driving.value },
        )
        return ReviewCoordinator(ReviewDialog(DialogParams(slotAnswers = false), UlidGenerator(rt.clock)), host)
    }

    /** Room's voice queue, each time it changes, to the coordinator on the capture thread. */
    private fun watchVoiceQueue(rt: CaptureSdk.Runtime) {
        // Opening Room unwraps the SQLCipher key: on the io dispatcher, never here on the main thread.
        // Reports to review and transcripts to check (Rscribe T7.6) share the one voice dialog.
        flow { emitAll(rt.uploads.repo.observeVoiceQueue().combine(rt.uploads.repo.observeCheckVoiceQueue()) { a, b -> a to b }) }
            .map { (rows, checks) ->
                rows.mapNotNull { row ->
                    AndroidReviewHost.candidate(row)
                        ?: null.also { rt.config.telemetry.event("review_row_undecodable", mapOf("report" to row.reportId)) }
                } + checks.mapNotNull { c ->
                    AndroidReviewHost.candidate(c)
                        ?: null.also { rt.config.telemetry.event("review_check_undecodable") }
                }
            }
            .distinctUntilChanged()
            .onEach { list -> post { it.offerReviews(list) } }
            .catch { t -> rt.config.telemetry.error("review_queue_failed", t) }
            .launchIn(scope)
    }

    /**
     * The watchers' cues (T6.14, T6.15, T6.19, T6.35): earcons play at once (a tone is fine during a
     * report); their lines go through the speech scheduler (Rscribe T7.8), which says them when the channel
     * is free, so none is spoken over a recording.
     */
    private fun watcherCue(e: Effect) {
        if (e is Effect.Speak) post { it.offerSpeech(SpeechScheduler.forWatcher(e.key, e.args)) } else feedback.cue(e)
    }

    private fun messageArgs(m: fieldvoice.sync.messages.NewMessage) = buildMap {
        put(SpeechScheduler.ARG_MESSAGE_ID, m.id)
        put(SpeechScheduler.ARG_URGENT, m.urgent.toString())
        put("text", m.text)
        m.fromName?.let { put("from", it) }
    }

    private fun speechOut(telemetry: fieldvoice.core.telemetry.Telemetry) = object : SpeechOut {
        override fun say(id: Long, message: SpeechMessage) {
            telemetry.event("speech_said", mapOf("key" to message.key, "priority" to message.priority.name.lowercase()))
            feedback.sayMessage(id, message.key, message.args, object : AndroidFeedback.LineListener {
                override fun progress(charOffset: Int) = Unit
                override fun done() = post { it.speechDone(id) }
                override fun failed(reason: String) = post { it.speechFailed(id, reason) }
            })
        }

        // The watcher's earcon already played when the alert came in; a buzz says it is still waiting.
        override fun tone(message: SpeechMessage) = feedback.cue(Effect.Haptic(HapticPattern.TWO))

        override fun dropped(message: SpeechMessage, reason: String) =
            telemetry.event("speech_dropped", mapOf("key" to message.key, "reason" to reason))
    }

    /** Runs [block] on the capture thread. */
    internal fun post(block: (CaptureController) -> Unit) {
        try {
            executor.execute { guarded { block(controller) } }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // the service is stopping
        }
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (t: Exception) {
            CaptureSdk.telemetry.error("capture_thread_failed", t)
        }
    }

    // ServiceCompat drops the API 30 type bits on API 29 (minSdk), where only the manifest type counts.
    @SuppressLint("InlinedApi")
    private fun enterForeground(): Boolean {
        val n = notifications.build(controller.model.value, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtimeNanos())
        // Passing `location` without a location permission throws on 14+ (08 §8.1 notes): then mic only.
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        ) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        return try {
            ServiceCompat.startForeground(this, CaptureNotifications.NOTIFICATION_ID, n, type)
            inForeground = true
            true
        } catch (t: RuntimeException) {
            // SecurityException (no RECORD_AUDIO) or ForegroundServiceStartNotAllowedException (not visible).
            CaptureSdk.telemetry.error("start_foreground_failed", t)
            false
        }
    }

    // ---- CaptureHost (called on the capture thread) --------------------------------------------

    override fun publish(model: CaptureModel) {
        CaptureSdk.publish(model)
        // Dismissed twice (F6): respect it; the home banner says the shift still runs.
        if (model.state == CaptureState.Off || !inForeground || dismissals.hidden) return
        notifications.update(notifications.build(model, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtimeNanos()))
    }

    override fun notificationDismissed() {
        val model = controller.model.value
        when (dismissals.onDismissed()) {
            NotificationDismissals.Action.REPOST_COMPACT -> if (inForeground) {
                notifications.update(notifications.build(model, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtimeNanos(), compact = true))
            }
            NotificationDismissals.Action.HIDE -> CaptureSdk.setNotificationHidden(true)
        }
        CaptureSdk.telemetry.event("notification_dismissed", mapOf("count" to dismissals.count))
    }

    override fun cue(effect: Effect) {
        // Alerts are notifications on the `alerts` channel; the rest is sound, speech or a vibration.
        if (effect is Effect.Alert) notifications.postShiftAlert(effect.kind, effect.cancel) else feedback.cue(effect)
    }

    override fun wakeLock(on: Boolean, timeoutMs: Long) {
        synchronized(this) {
            if (on) {
                val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fieldvoice:recording").also { wakeLock = it }
                wl.setReferenceCounted(false)
                // 08 §4.1: Recording/Finalizing hold a partial wake lock; the reducer sets the timeout
                // (recording: the length cap + 60 s), bounded here by the compiled cap.
                wl.acquire(timeoutMs.takeIf { it > 0 }?.coerceAtMost(WAKE_LOCK_TIMEOUT_MS) ?: WAKE_LOCK_TIMEOUT_MS)
            } else {
                wakeLock?.takeIf { it.isHeld }?.release()
            }
        }
    }

    override fun stopService() {
        // Audio focus needs the FGS (F5): play the shift's last cues ("Listening off") before leaving it.
        if (inForeground) feedback.awaitIdle(FEEDBACK_DRAIN_MS)
        if (inForeground) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        inForeground = false
        stopSelf()
    }

    private companion object {
        const val TICK_MS = 250L
        /** The first shift trail pass: a minute in, so the shift has a few points and the config is fetched early. */
        const val SHIFT_TRAIL_FIRST_MS = 60_000L
        const val REVIEW_IO_DRAIN_S = 5L
        const val RECOVERY_WAIT_MS = 15_000L
        /** An earcon and a short line of speech. */
        const val FEEDBACK_DRAIN_MS = 3_000L
        /** The compiled recording cap (12 R2) + 60 s. */
        const val WAKE_LOCK_TIMEOUT_MS = CaptureParams.MAX_DURATION_CAP_MS + CaptureParams.WAKE_LOCK_SLACK_MS
    }
}
