package fieldvoice.capture.sdk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import fieldvoice.capture.sdk.CaptureSdk.TAG
import fieldvoice.capture.sdk.runtime.CaptureController
import fieldvoice.capture.sdk.runtime.CaptureHost
import fieldvoice.capture.sdk.runtime.SignalQueue
import fieldvoice.capture.sdk.state.ShiftState
import fieldvoice.capture.sdk.state.SimpleCaptureReducer
import fieldvoice.core.audio.android.AndroidAudioCapture
import fieldvoice.core.audio.android.MediaCodecFlacEncoder
import fieldvoice.core.audio.flac.FlacSelfTest
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.session.Trigger
import java.util.TimeZone
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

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
    private lateinit var capture: AndroidAudioCapture
    private lateinit var notifications: CaptureNotifications
    private var wakeLock: PowerManager.WakeLock? = null
    private var inForeground = false

    override fun onCreate() {
        super.onCreate()
        val rt = CaptureSdk.runtime()
        notifications = CaptureNotifications(this).also { it.ensureChannel() }
        executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "fv-capture-state") }
        val signals = SignalQueue()
        capture = AndroidAudioCapture(this, rt.clock, onSignal = signals::offer)
        val trail = AndroidTrailControl(this, rt.trail, rt.clock, executor) { p -> controller.onTrailPoint(p) }
        controller = CaptureController(
            capture = capture,
            signals = signals,
            clock = rt.clock,
            reducer = SimpleCaptureReducer(UlidGenerator(rt.clock)),
            store = rt.store,
            cipher = rt.cipher,
            trail = trail,
            host = this,
            identity = rt.identity,
            flacBackend = {
                val (backend, results) = FlacSelfTest.choose(listOf(MediaCodecFlacEncoder()))
                results.forEach { Log.i(TAG, "flac self-test: ${it.toLogString()}") }
                backend
            },
            zoneId = { TimeZone.getDefault().id },
            onSealed = { id, r ->
                Log.i(TAG, "sealed $id: ${r.javaClass.simpleName}")
                CaptureSdk.refreshSessions()
            },
            log = { msg, t -> Log.w(TAG, msg, t) },
        )
        executor.scheduleWithFixedDelay({ guarded { controller.tick() } }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        CaptureSdk.attach(this)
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
                post { it.startShift(trigger) }
            }
            CaptureIntents.ACTION_RECORD -> post { it.recordNow(trigger) }
            CaptureIntents.ACTION_STOP_RECORDING -> post { it.stopRecording(trigger) }
            CaptureIntents.ACTION_STOP_SHIFT -> post { it.stopShift(trigger) }
            else -> post { if (it.state.value == ShiftState.Off) stopService() }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        executor.submit { guarded { if (controller.state.value != ShiftState.Off) controller.stopShift(Trigger.SYSTEM) } }
        executor.shutdown()
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) Log.w(TAG, "capture thread did not stop in time")
        wakeLock(false)
        CaptureSdk.detach(this)
        super.onDestroy()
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
            Log.e(TAG, "capture thread", t)
        }
    }

    // ServiceCompat drops the API 30 type bits on API 29 (minSdk), where only the manifest type counts.
    @SuppressLint("InlinedApi")
    private fun enterForeground(): Boolean {
        val n = notifications.build(controller.state.value, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtimeNanos())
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
            Log.e(TAG, "startForeground failed", t)
            false
        }
    }

    // ---- CaptureHost (called on the capture thread) --------------------------------------------

    override fun publish(state: ShiftState) {
        CaptureSdk.publish(state)
        if (state == ShiftState.Off || !inForeground) return
        notifications.update(notifications.build(state, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtimeNanos()))
    }

    override fun wakeLock(on: Boolean) {
        synchronized(this) {
            if (on) {
                val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fieldvoice:recording").also { wakeLock = it }
                wl.setReferenceCounted(false)
                // 08 §4.1: Recording/Finalizing hold a partial wake lock, timeout = max duration + 60 s.
                wl.acquire(WAKE_LOCK_TIMEOUT_MS)
            } else {
                wakeLock?.takeIf { it.isHeld }?.release()
            }
        }
    }

    override fun stopService() {
        if (inForeground) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        inForeground = false
        stopSelf()
    }

    private companion object {
        const val TICK_MS = 250L
        /** 15 min compiled recording cap (12 R2) + 60 s. */
        const val WAKE_LOCK_TIMEOUT_MS = 16 * 60 * 1000L
    }
}
