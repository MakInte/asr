package fieldvoice.core.audio.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.AudioSignal
import fieldvoice.core.audio.AudioSourceKind
import fieldvoice.core.audio.AudioStartException
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.CaptureEngine
import fieldvoice.core.audio.MicRoute
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.RouteReason
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * [AudioCapture] on a real `AudioRecord` (08 §4.1–4.2). Kept thin: everything that can be decided
 * without the platform lives in [CaptureEngine].
 *
 * - One `AudioRecord` per epoch: `VOICE_RECOGNITION` (or `UNPROCESSED` if asked and supported),
 *   16 kHz mono PCM16, buffer ≥ max(4 × minBuf, 500 ms), `setPreferredDevice(builtin)` by default.
 *   `startRecording` is called once per epoch and never between Idle and Recording (F1).
 * - Thread `fv-audio-capture` at `THREAD_PRIORITY_URGENT_AUDIO` does blocking 40 ms reads into the
 *   ring, the zero-run detector, and `getTimestamp(TIMEBASE_BOOTTIME)` anchors every 5 s.
 * - Thread `fv-audio-callbacks` gets routing, device, recording-config (silencing) and mode callbacks.
 * - A negative read ends the epoch (`gap` cause `read_error`) and, if
 *   [CaptureConfig.restartOnReadError], opens a new recorder (epoch reason `read_error`).
 *
 * Needs `RECORD_AUDIO`, and must run inside the microphone FGS (T1.7). No device test runs in CI;
 * see `AndroidAudioCaptureSmokeTest` (androidTest).
 */
class AndroidAudioCapture(
    context: Context,
    private val clock: MonoClock = AndroidMonoClock(context),
    ringCapacityFrames: Int = PcmRing.DEFAULT_CAPACITY_FRAMES,
    /** Synchronous tap on every signal, on the thread that raised it (must not block). */
    onSignal: ((AudioSignal) -> Unit)? = null,
) : AudioCapture {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager = appContext.getSystemService(AudioManager::class.java)

    override val ring = PcmRing(AudioEpoch(0, clock.mono(), clock.bootCount()), ringCapacityFrames)
    private val engine = CaptureEngine(ring, clock, onSignal = onSignal)

    override val epoch: StateFlow<AudioEpoch?> get() = engine.epoch
    override val signals: SharedFlow<AudioSignal> get() = engine.signals

    private val lock = Any()
    private var thread: Thread? = null
    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null
    private var modeListener: Any? = null

    @Volatile private var cfg = CaptureConfig()
    @Volatile private var stopRequested = false
    @Volatile private var pendingRestart: EpochReason? = null
    @Volatile private var current: AudioRecord? = null
    @Volatile private var callActive = false
    @Volatile private var repinPending = false

    override val isRunning: Boolean get() = thread?.isAlive == true

    override fun currentRoute(): MicRoute = engine.route

    private var aec: android.media.audiofx.AcousticEchoCanceler? = null
    private var aecSession = -1

    /**
     * Echo cancelling on the open recorder while the phone's own read-back plays (T4.4, 08 §6.3), so
     * the worker can be heard over it. Best effort: false when the device has none, the recorder isn't
     * open, or the effect couldn't be made. Off releases it. A recorder restart drops it (asked again
     * with the next line). Never during a recording: the voice review runs only in Idle.
     */
    fun echoCanceler(on: Boolean): Boolean = synchronized(lock) {
        val rec = current
        if (!on || rec == null || aecSession != rec.audioSessionId) {
            aec?.let { runCatching { it.enabled = false; it.release() } }
            aec = null
            aecSession = -1
        }
        if (!on || rec == null) return false
        if (aec != null) return true
        if (!android.media.audiofx.AcousticEchoCanceler.isAvailable()) return false
        val fx = runCatching { android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId) }.getOrNull() ?: return false
        if (runCatching { fx.setEnabled(true) }.getOrNull() != android.media.audiofx.AudioEffect.SUCCESS) {
            fx.release()
            return false
        }
        aec = fx
        aecSession = rec.audioSessionId
        true
    }

    override fun requestAnchor() = engine.requestAnchor()

    override fun restart(reason: EpochReason) {
        if (isRunning) pendingRestart = reason
    }

    override fun start(cfg: CaptureConfig, reason: EpochReason): AudioEpoch = synchronized(lock) {
        check(!isRunning) { "capture already running" }
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw AudioStartException("RECORD_AUDIO not granted")
        }
        releaseCallbacks()
        this.cfg = cfg
        stopRequested = false
        pendingRestart = null
        val ht = HandlerThread("fv-audio-callbacks").also { it.start() }
        val handler = Handler(ht.looper)
        callbackThread = ht
        callbackHandler = handler
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        setCall(isCallMode(audioManager.mode))
        if (Build.VERSION.SDK_INT >= 31) {
            val l = AudioManager.OnModeChangedListener { mode -> setCall(isCallMode(mode)) }
            audioManager.addOnModeChangedListener(Executor { handler.post(it) }, l)
            modeListener = l
        }
        val started = CompletableFuture<AudioEpoch>()
        val t = Thread({ runLoop(cfg, reason, started) }, "fv-audio-capture")
        thread = t
        t.start()
        try {
            started.get(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            stopLocked()
            throw e.cause as? AudioStartException ?: AudioStartException("start failed", cause = e.cause)
        } catch (e: TimeoutException) {
            stopLocked()
            throw AudioStartException("recorder did not start in ${START_TIMEOUT_MS} ms", cause = e)
        }
    }

    override fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        aec?.let { runCatching { it.release() } }
        aec = null
        aecSession = -1
        stopRequested = true
        current?.let { runCatching { it.stop() } } // unblocks a blocking read
        thread?.join(STOP_JOIN_MS)
        thread = null
        releaseCallbacks()
    }

    private fun releaseCallbacks() {
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        if (Build.VERSION.SDK_INT >= 31) {
            (modeListener as? AudioManager.OnModeChangedListener)?.let { runCatching { audioManager.removeOnModeChangedListener(it) } }
        }
        modeListener = null
        callbackThread?.quitSafely()
        callbackThread = null
        callbackHandler = null
    }

    // ---- capture thread ---------------------------------------------------------------------------

    private fun runLoop(cfg: CaptureConfig, firstReason: EpochReason, started: CompletableFuture<AudioEpoch>) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ShortArray(cfg.readFrames)
        val ts = AudioTimestamp()
        var reason = firstReason
        var failures = 0
        var first: CompletableFuture<AudioEpoch>? = started
        try {
            while (!stopRequested) {
                val opened = try {
                    open(cfg)
                } catch (e: AudioStartException) {
                    if (first != null) first.completeExceptionally(e) else engine.onCaptureFailed(e.code, e.message.orEmpty())
                    return
                }
                val rec = opened.first
                current = rec
                val e = engine.beginEpoch(cfg, reason, opened.second, rec.routedDevice.toMicRoute())
                first?.complete(e)
                first = null
                rec.activeRecordingConfiguration?.let {
                    engine.onClientSilenced(it.isClientSilenced, othersRecording(audioManager.activeRecordingConfigurations, rec))
                }

                var errorCode = 0
                var emptyReads = 0
                while (!stopRequested && pendingRestart == null) {
                    val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (n == 0 && ++emptyReads < MAX_EMPTY_READS) continue
                    if (n <= 0) {
                        if (!stopRequested) errorCode = if (n < 0) n else EMPTY_READS_CODE
                        break
                    }
                    emptyReads = 0
                    engine.onFrames(buf, 0, n, callActive)
                    if (engine.readFrames >= cfg.sampleRate) failures = 0
                    if (engine.anchorDue()) {
                        if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                            engine.onTimestamp(ts.framePosition, ts.nanoTime)
                        }
                        if (Build.VERSION.SDK_INT < 31) setCall(isCallMode(audioManager.mode))
                    }
                }
                if (errorCode != 0) engine.onReadError(errorCode)
                engine.endEpoch()
                current = null
                runCatching { rec.stop() }
                rec.release()
                if (stopRequested) break
                if (errorCode != 0) {
                    if (!cfg.restartOnReadError || ++failures > cfg.maxConsecutiveRestarts) {
                        engine.onCaptureFailed(errorCode, "read error; no restart (${failures - 1} restarts)")
                        break
                    }
                    reason = EpochReason.READ_ERROR
                    SystemClock.sleep(RESTART_BACKOFF_MS * failures)
                } else {
                    reason = pendingRestart ?: EpochReason.MANUAL
                    pendingRestart = null
                }
            }
        } finally {
            engine.stopped()
            ring.wipe()
            if (!started.isDone) started.completeExceptionally(AudioStartException("stopped before start"))
        }
    }

    /** Builds and starts one recorder. Returns it and the source actually used. */
    @SuppressLint("MissingPermission") // checked in start(); start() documents the requirement
    private fun open(cfg: CaptureConfig): Pair<AudioRecord, AudioSourceKind> {
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw AudioStartException("RECORD_AUDIO not granted")
        }
        val minBuf = AudioRecord.getMinBufferSize(cfg.sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) throw AudioStartException("getMinBufferSize failed", minBuf)
        val bytes = maxOf(minBuf * 4, cfg.sampleRate * 2 * cfg.recorderBufferMs / 1000)
        val source = when {
            cfg.source == AudioSourceKind.UNPROCESSED &&
                audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true" -> AudioSourceKind.UNPROCESSED
            cfg.source == AudioSourceKind.MIC -> AudioSourceKind.MIC
            else -> AudioSourceKind.VOICE_RECOGNITION
        }
        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(
                    when (source) {
                        AudioSourceKind.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
                        AudioSourceKind.MIC -> MediaRecorder.AudioSource.MIC
                        AudioSourceKind.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
                    },
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(cfg.sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
                )
                .setBufferSizeInBytes(bytes)
                .build()
        } catch (e: UnsupportedOperationException) {
            throw AudioStartException("AudioRecord.Builder failed", cause = e)
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw AudioStartException("AudioRecord not initialized")
            audioManager.findInput(cfg.preferred)?.let { rec.setPreferredDevice(it) }
            rec.setPreferredMicrophoneDirection(MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER)
            val handler = callbackHandler
            rec.addOnRoutingChangedListener(routingListener, handler)
            rec.registerAudioRecordingCallback(Executor { r -> handler?.post(r) ?: r.run() }, recordingCallback)
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw AudioStartException("startRecording failed")
            return rec to source
        } catch (e: Exception) {
            rec.release()
            throw e as? AudioStartException ?: AudioStartException("open failed", cause = e)
        }
    }

    // ---- callbacks (fv-audio-callbacks) -----------------------------------------------------------

    /**
     * Another client is recording (apps see each other's configurations, anonymized). When we are
     * silenced and nobody else records, the system did it: the mic toggle (E2), not an app (E16).
     */
    private fun othersRecording(configs: List<AudioRecordingConfiguration>, mine: AudioRecord): Boolean =
        configs.any { it.clientAudioSessionId != mine.audioSessionId }

    /** 08 §2.5 E1: call mode, reported to the engine (and the reducer) on change. */
    private fun setCall(active: Boolean) {
        callActive = active
        engine.onCallState(active)
    }

    private val routingListener = AudioRouting.OnRoutingChangedListener { router -> onRouted(router.routedDevice, RouteReason.ROUTING_CALLBACK) }

    private fun onRouted(device: AudioDeviceInfo?, reason: RouteReason) {
        val to = device.toMicRoute()
        val why = if (repinPending && to == MicRoute.BuiltIn) RouteReason.REPINNED_BUILTIN else reason
        if (to == MicRoute.BuiltIn) repinPending = false
        // E3a/c: the earbud or headset we were recording from went away: new epoch.
        if (engine.onRoute(to, why)) restart(EpochReason.ROUTE)
        // 08 §2.5 E3b: in phone-mic mode a headset connecting must not move the input. Re-assert.
        if (cfg.preferred == MicRoute.BuiltIn && to != MicRoute.BuiltIn) {
            val builtin = audioManager.findInput(MicRoute.BuiltIn) ?: return
            current?.let { if (it.setPreferredDevice(builtin)) repinPending = true }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            if (added.any { it.isSource }) recheck(RouteReason.DEVICE_ADDED)
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.isSource }) recheck(RouteReason.DEVICE_REMOVED)
        }
    }

    private fun recheck(reason: RouteReason) {
        val rec = current ?: return
        audioManager.findInput(cfg.preferred)?.let { rec.setPreferredDevice(it) }
        onRouted(rec.routedDevice, reason)
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val rec = current ?: return
            val mine = configs.firstOrNull { it.clientAudioSessionId == rec.audioSessionId } ?: return
            engine.onClientSilenced(mine.isClientSilenced, othersRecording(configs, rec))
        }
    }

    companion object {
        private const val START_TIMEOUT_MS = 2_000L
        private const val STOP_JOIN_MS = 1_000L
        private const val RESTART_BACKOFF_MS = 200L
        private const val MAX_EMPTY_READS = 50
        /** Reported as the read error code when the recorder returns nothing 50 times in a row. */
        const val EMPTY_READS_CODE = -1000
    }
}
