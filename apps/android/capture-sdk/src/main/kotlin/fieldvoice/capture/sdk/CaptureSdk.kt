package fieldvoice.capture.sdk

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import fieldvoice.capture.sdk.runtime.CaptureIdentity
import fieldvoice.capture.sdk.runtime.SessionCatalog
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.trigger.EntryPoint
import fieldvoice.capture.sdk.trigger.TriggerCommand
import fieldvoice.capture.sdk.trigger.TriggerContext
import fieldvoice.capture.sdk.trigger.TriggerPolicy
import fieldvoice.capture.sdk.trigger.TriggerRoute
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.android.AndroidMonoClock
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.FileCipher
import fieldvoice.security.AndroidSecurity
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SessionFileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/** What a vertical tells the SDK (08 §7, reduced to what T1.7 needs). */
data class CaptureSdkConfig(
    val tool: SessionManifest.Tool,
    /** Placeholders until enrolment (T2.5). */
    val userId: String = CaptureIdentity.UNENROLLED_USER,
    val deviceId: String = CaptureIdentity.UNENROLLED_DEVICE,
    /** Recording length cap for this tool (12 R2): 5 min by default; clamped to the compiled 15 min. */
    val maxRecordingMs: Long = CaptureParams.DEFAULT_MAX_DURATION_MS,
    /**
     * Headset media-button trigger (10 §3 T3, `media_button_trigger_allowed`). **Off by default**
     * (12 open question 2): any app can inject media keys. When on: double press, only while a headset
     * is the route, only toggles recording in a running shift, logged as a `button` event.
     */
    val mediaButtonTrigger: Boolean = false,
)

enum class UiPhase { OFF, LISTENING, RECORDING, PAUSED }

/** What the home screen shows (08 §1.9 `ShiftUiState`, T1.7 subset). */
data class ShiftUiState(
    val phase: UiPhase = UiPhase.OFF,
    val shiftId: String? = null,
    val sessionId: String? = null,
    /** `SystemClock.elapsedRealtime()` ms when recording started (for an elapsed timer). */
    val recordingSinceElapsedMs: Long? = null,
)

/** A sealed Session on this device. */
data class SessionSummary(
    val id: String,
    val shiftId: String,
    val createdUtcMs: Long,
    val durationMs: Long,
    val chunks: Int,
    val trigger: String,
    val endReason: String,
)

/** 08 §1.8 `Preflight`, T1.7 subset: [missing] blocks Start shift, [warnings] don't. */
data class Preflight(val missing: List<String>, val warnings: List<String>) {
    val canStart: Boolean get() = missing.isEmpty()
}

sealed interface StartResult {
    data object Started : StartResult
    data class Blocked(val preflight: Preflight) : StartResult
    data class Failed(val error: Throwable) : StartResult
}

/**
 * The capture SDK facade (08 §1.8). [configure] once from `Application.onCreate`; [startShift] only
 * from a visible Activity (F11). Nothing exported, and nothing driven by FCM or the server, can start
 * capture (10 §0 item 2): see [CaptureIntents].
 */
object CaptureSdk {
    const val TAG = "FieldVoice"

    /** Blocks Start shift (F7: the notification is the control surface; 08 §8.2 order). */
    val requiredPermissions: List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        add(Manifest.permission.RECORD_AUDIO)
    }

    /** Recommended: without location the service runs as `microphone` only and there is no trail. */
    val optionalPermissions: List<String> = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    internal class Runtime(
        val app: Application,
        val clock: MonoClock,
        val store: SessionFileStore,
        val cipher: FileCipher,
        val trail: LocationTrail,
        val identity: CaptureIdentity,
        val catalog: SessionCatalog,
        val params: CaptureParams,
        val mediaButtonTrigger: Boolean,
    )

    @Volatile private var runtime: Runtime? = null
    @Volatile private var service: CaptureService? = null

    private val _shift = MutableStateFlow(ShiftUiState())
    val shift: StateFlow<ShiftUiState> = _shift.asStateFlow()

    private val _sessions = MutableStateFlow<List<SessionSummary>>(emptyList())
    val sessions: StateFlow<List<SessionSummary>> = _sessions.asStateFlow()

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fv-sdk-io").also { it.isDaemon = true } }

    @Synchronized
    fun configure(app: Application, config: CaptureSdkConfig) {
        if (runtime != null) return
        val clock = AndroidMonoClock(app)
        // Encryption at rest (10 §4.1–4.2): one Tink StreamingAead key per Session/shift, wrapped by the
        // Keystore. Lazy: the Keystore is first touched on the io thread (recovery), not here.
        // no_backup keeps files and keys out of every backup (10 §4.6).
        val cipher: FileCipher = AndroidSecurity.create(app).fileCipher
        val store = SessionFileStore(File(app.noBackupFilesDir, "fieldvoice"), cipher)
        val rt = Runtime(app, clock, store, cipher, LocationTrail(), identity(app, config), SessionCatalog(store), CaptureParams(maxDurationMs = config.maxRecordingMs), config.mediaButtonTrigger)
        runtime = rt
        io.execute {
            // Process death left Sessions without a manifest: seal them before anything else (08 §2.6).
            rt.catalog.recoverUnsealed(rt.trail) { id, t -> Log.w(TAG, "recover $id failed", t) }
                .forEach { (id, r) -> Log.i(TAG, "recovered $id: ${r.javaClass.simpleName}") }
            refreshSessions()
        }
    }

    internal fun runtime(): Runtime = checkNotNull(runtime) { "CaptureSdk.configure was not called" }

    fun preflight(ctx: Context): Preflight {
        fun granted(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val missing = requiredPermissions.filterNot(::granted).toMutableList()
        if (Build.VERSION.SDK_INT < 33 && !NotificationManagerCompat.from(ctx).areNotificationsEnabled()) missing += "notifications_enabled"
        val warnings = if (optionalPermissions.none(::granted)) listOf(Manifest.permission.ACCESS_FINE_LOCATION) else emptyList()
        return Preflight(missing, warnings)
    }

    /**
     * Must be called from a visible Activity (F11). Starts `CaptureService` as FGS microphone|location.
     * [source] is the entry point that led to the Activity: the app button, or the tile, widget or
     * notification through [StartShiftTrampolineActivity].
     */
    fun startShift(from: Activity, source: Trigger = Trigger.APP_BUTTON): StartResult {
        runtime()
        val p = preflight(from)
        if (!p.canStart) return StartResult.Blocked(p)
        return try {
            CaptureIntents.startShift(from, source)
            StartResult.Started
        } catch (t: RuntimeException) {
            Log.e(TAG, "start shift failed", t)
            StartResult.Failed(t)
        }
    }

    /** Opens the visible trampoline that starts a shift; for a widget's or launcher's own PendingIntent. */
    fun startShiftIntent(context: Context, source: Trigger): Intent = CaptureIntents.trampoline(context, source)

    /**
     * One entry point's press, routed by [TriggerPolicy] against the current shift. [TriggerRoute.Deliver]
     * is carried out here (into the running service, so into the reducer); every other route is returned
     * for the caller to carry out with its own platform API (open the trampoline, post the prompt).
     * Never starts the service.
     */
    fun handle(entry: EntryPoint, command: TriggerCommand, headsetActive: Boolean = false): TriggerRoute {
        val ctx = TriggerContext(shift.value.phase, mediaButtonEnabled = runtime?.mediaButtonTrigger == true, headsetActive = headsetActive)
        val route = TriggerPolicy.route(entry, command, ctx)
        if (route is TriggerRoute.Deliver) {
            val s = service ?: return TriggerRoute.Ignore(TriggerPolicy.NO_SHIFT)
            val t = entry.trigger
            when (route.command) {
                TriggerCommand.RECORD -> s.post { it.recordNow(t) }
                TriggerCommand.STOP_RECORDING -> s.post { it.stopRecording(t) }
                TriggerCommand.STOP_SHIFT -> s.post { it.stopShift(t) }
                else -> error("TriggerPolicy resolves toggles and never delivers Start shift: $route")
            }
        }
        Log.i(TAG, "trigger $entry $command -> $route")
        return route
    }

    /** App Record button; ignored unless a shift is running. */
    fun recordNow(source: Trigger = Trigger.APP_BUTTON) {
        service?.post { it.recordNow(source) }
    }

    fun stopRecording(source: Trigger = Trigger.APP_BUTTON) {
        service?.post { it.stopRecording(source) }
    }

    fun stopShift(source: Trigger = Trigger.APP_BUTTON) {
        service?.post { it.stopShift(source) }
    }

    /** Re-reads the sealed Sessions (off the caller's thread). */
    fun refreshSessions() {
        val rt = runtime ?: return
        io.execute {
            _sessions.value = runCatching { rt.catalog.sealed() }.onFailure { Log.w(TAG, "list sessions", it) }.getOrDefault(emptyList())
        }
    }

    internal fun attach(s: CaptureService) {
        service = s
    }

    internal fun detach(s: CaptureService) {
        if (service === s) service = null
        if (_shift.value.phase != UiPhase.OFF) {
            _shift.value = ShiftUiState()
            onPhaseChanged(UiPhase.OFF)
        }
    }

    internal fun publish(model: CaptureModel) {
        val shift = model.shift?.id?.value
        val before = _shift.value.phase
        _shift.value = when (val s = model.state) {
            CaptureState.Off -> ShiftUiState()
            is CaptureState.Recording -> ShiftUiState(UiPhase.RECORDING, shift, s.session.value, s.startedAt.value / 1_000_000)
            is CaptureState.Closing -> ShiftUiState(UiPhase.RECORDING, shift, s.rec.session.value, s.rec.startedAt.value / 1_000_000)
            is CaptureState.Paused -> ShiftUiState(UiPhase.PAUSED, shift)
            is CaptureState.Starting, is CaptureState.Idle, is CaptureState.Finalizing, is CaptureState.Stopping ->
                ShiftUiState(UiPhase.LISTENING, shift)
        }
        if (_shift.value.phase != before) onPhaseChanged(_shift.value.phase)
    }

    /** The tile redraws itself; the shift marker tells the boot receiver a shift was cut short (F12). */
    private fun onPhaseChanged(phase: UiPhase) {
        val app = runtime?.app ?: return
        ShiftMarker(app).set(phase != UiPhase.OFF)
        ShiftTileService.requestUpdate(app)
    }

    private fun identity(app: Application, config: CaptureSdkConfig): CaptureIdentity {
        val pi = app.packageManager.getPackageInfo(app.packageName, 0)
        val versionCode = pi.longVersionCode.toInt()
        return CaptureIdentity(
            tool = config.tool,
            app = SessionManifest.App(app.packageName, pi.versionName ?: "0", versionCode, SDK_VERSION),
            device = SessionManifest.Device(
                deviceId = config.deviceId, manufacturer = Build.MANUFACTURER, model = Build.MODEL,
                androidSdk = Build.VERSION.SDK_INT, pageSize = Os.sysconf(OsConstants._SC_PAGESIZE).toInt(),
            ),
            userId = config.userId,
            privacy = PrivacyDefaults.placeholder(),
            locale = Locale.getDefault().toLanguageTag(),
        )
    }

    const val SDK_VERSION = "0.1.0"
}
