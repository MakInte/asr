package fieldvoice.capture.sdk

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import fieldvoice.capture.sdk.onboarding.Onboarding
import fieldvoice.capture.sdk.onboarding.OnboardingPlan
import fieldvoice.capture.sdk.onboarding.OnboardingStep
import fieldvoice.capture.sdk.onboarding.OnboardingStore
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
import fieldvoice.core.security.ConsentRecord
import fieldvoice.core.security.FileCipher
import fieldvoice.security.AndroidSecurity
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.SessionRepository
import fieldvoice.capture.sdk.runtime.RoomSessionIndex
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.upload.InServiceUploader
import fieldvoice.sync.upload.SessionUploader
import fieldvoice.sync.upload.SyncWorkers
import fieldvoice.sync.upload.UploadIdentity
import fieldvoice.sync.upload.WorkUploadScheduler
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/** What a vertical tells the SDK (08 §7, reduced to what T1.7 needs). */
data class CaptureSdkConfig(
    val tool: SessionManifest.Tool,
    /**
     * Version of the consent and location notice the app shows in onboarding (T2.8). Start shift stays
     * blocked until the worker accepted this version; it is written into every Session's
     * `privacy.consent_notice_version`. Bump it whenever the notice text changes.
     */
    val consentNoticeVersion: String,
    /** Placeholders while [enrolment] gives nothing (not signed in or not registered yet). */
    val userId: String = CaptureIdentity.UNENROLLED_USER,
    val deviceId: String = CaptureIdentity.UNENROLLED_DEVICE,
    /**
     * Enrolment (T2.5), read at each shift start: the signed-in user (Keycloak `sub`) and the server's id
     * for this install. Every Session of that shift carries them in `open.json` and the manifest.
     */
    val enrolment: () -> EnrolledIdentity? = { null },
    /** Recording length cap for this tool (12 R2): 5 min by default; clamped to the compiled 15 min. */
    val maxRecordingMs: Long = CaptureParams.DEFAULT_MAX_DURATION_MS,
    /**
     * Headset media-button trigger (10 §3 T3, `media_button_trigger_allowed`). **Off by default**
     * (12 open question 2): any app can inject media keys. When on: double press, only while a headset
     * is the route, only toggles recording in a running shift, logged as a `button` event.
     */
    val mediaButtonTrigger: Boolean = false,
    /**
     * F7: notifications are required before Start shift. Only an MDM fleet admin may turn this off
     * (the notification is then visible in Task Manager only).
     */
    val notificationsRequired: Boolean = true,
    /**
     * The upload-only API client (T2.5 `ApiClients.upload`, 12 R5/R6), or null while uploads are not set
     * up. It is the only credential the uploader sees; Sessions wait on the phone until it exists.
     */
    val uploadClient: () -> UploadClient? = { null },
)

/** Who a shift records for, once signed in and registered (T2.5). */
data class EnrolledIdentity(val userId: String, val deviceId: String)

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

/**
 * 08 §1.8 `Preflight`: [missing] blocks Start shift, [warnings] don't. [blocking] are the onboarding
 * steps behind [missing] (T2.8); the app reopens onboarding at the first.
 */
data class Preflight(val missing: List<String>, val warnings: List<String>, val blocking: List<OnboardingStep> = emptyList()) {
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
        val config: CaptureSdkConfig,
        val onboarding: OnboardingStore,
        val uploads: Uploads,
    )

    /**
     * Room and the uploaders (T2.6). Lazy: the SQLCipher key is unwrapped on first use, on a worker or
     * the io/capture thread, never in `configure`.
     */
    internal class Uploads(app: Application, store: SessionFileStore, security: AndroidSecurity, config: CaptureSdkConfig) {
        val repo: SessionRepository by lazy {
            SessionRepository(FieldVoiceDatabase.open(app, security.database.supportFactory()), onIllegal = { Log.e(TAG, it) })
        }
        val index = RoomSessionIndex({ repo }, store) { m, t -> Log.w(TAG, m, t) }
        val uploader: SessionUploader by lazy {
            SessionUploader(
                repo, store, config.uploadClient,
                identity = { runCatching { config.enrolment() }.getOrNull()?.let { UploadIdentity(it.userId, it.deviceId) } },
                log = { Log.i(TAG, it) },
            )
        }
        val work: WorkUploadScheduler by lazy { WorkUploadScheduler.forContext(app, repo) }
    }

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
        val security = AndroidSecurity.create(app)
        val cipher: FileCipher = security.fileCipher
        val store = SessionFileStore(File(app.noBackupFilesDir, "fieldvoice"), cipher)
        val uploads = Uploads(app, store, security, config)
        val rt = Runtime(app, clock, store, cipher, LocationTrail(), identity(app, config), SessionCatalog(store), CaptureParams(maxDurationMs = config.maxRecordingMs), config.mediaButtonTrigger, config, OnboardingStore(app), uploads)
        runtime = rt
        // WorkManager's default factory creates SessionSyncWorker; it finds the uploader here (lazily, on its thread).
        SyncWorkers.graph = { SyncWorkers.Graph(uploads.uploader, uploads.work) }
        io.execute {
            // Process death left Sessions without a manifest: seal them before anything else (08 §2.6).
            val recovered = rt.catalog.recoverUnsealed(rt.trail) { id, t -> Log.w(TAG, "recover $id failed", t) }
            recovered.forEach { (id, r) -> Log.i(TAG, "recovered $id: ${r.javaClass.simpleName}") }
            // Room catches up with the packages, then everything pending gets WorkManager work (F4 fallback).
            runCatching {
                uploads.index.reconcile(recovered)
                uploads.work.kickAll()
            }.onFailure { Log.w(TAG, "upload startup", it) }
            refreshSessions()
        }
    }

    internal fun runtime(): Runtime = checkNotNull(runtime) { "CaptureSdk.configure was not called" }

    /** The onboarding state (T2.8): which 08 §8.2 step to show, and what blocks Start shift. */
    fun onboarding(ctx: Context): OnboardingPlan {
        val rt = runtime()
        return Onboarding.plan(ctx, rt.onboarding, rt.config.consentNoticeVersion, rt.config.notificationsRequired)
    }

    /** Onboarding's bookkeeping: consent, skipped steps, battery confirmation. */
    val onboardingStore: OnboardingStore get() = runtime().onboarding

    /** The worker tapped "I agree" on the notice the app shows ([CaptureSdkConfig.consentNoticeVersion]). */
    fun acceptConsentNotice(): ConsentRecord = runtime().let { it.onboarding.record(it.config.consentNoticeVersion) }

    /**
     * Start shift's gate, shared by the app button and the trampoline (tile, widget, notification):
     * the consent notice, notifications (F7, unless the MDM override) and the microphone. Location is a
     * warning only (no trail without it).
     */
    fun preflight(ctx: Context): Preflight = preflight(onboarding(ctx))

    internal fun preflight(plan: OnboardingPlan): Preflight {
        val missing = plan.blocking.flatMap { step ->
            when (step) {
                OnboardingStep.CONSENT -> listOf(MISSING_CONSENT)
                OnboardingStep.NOTIFICATIONS ->
                    if (plan.inputs.notificationsGranted) listOf(MISSING_NOTIFICATIONS_ENABLED) else listOf(Manifest.permission.POST_NOTIFICATIONS)
                else -> Onboarding.permissions(step)
            }
        }
        val warnings = if (plan.noLocation) listOf(Manifest.permission.ACCESS_FINE_LOCATION) else emptyList()
        return Preflight(missing, warnings, plan.blocking)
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

    /**
     * Sign-in or registration finished (T2.5): Sessions held for a credential, or recorded before
     * registration (`unenrolled`), can upload now.
     */
    fun onCredentialsChanged() {
        val rt = runtime ?: return
        val s = service
        if (s != null) s.uploads.onCredentialsChanged() else io.execute { runCatching { rt.uploads.work.onCredentialsChanged() } }
    }

    /** Shift end or service death: the in-service uploader's work goes to WorkManager (off the main thread). */
    internal fun handOff(uploader: InServiceUploader) {
        io.execute { runCatching { runBlocking { uploader.close() } }.onFailure { Log.w(TAG, "upload hand-off", it) } }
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
            // Replaced at each shift start by [identityForShift] with the accepted notice version.
            privacy = PrivacyDefaults.placeholder(),
            locale = Locale.getDefault().toLanguageTag(),
        )
    }

    /**
     * The identity a new shift's Sessions carry: the consent notice version is read now, so a shift
     * started after the worker accepted a new notice records that version (T2.8).
     */
    internal fun identityForShift(): CaptureIdentity {
        val rt = runtime()
        val base = rt.identity.copy(privacy = PrivacyDefaults.of(rt.onboarding.current()))
        // A broken credential store must never block a shift: record as unenrolled and upload later.
        val e = runCatching { rt.config.enrolment() }.getOrNull() ?: return base
        return base.copy(userId = e.userId, device = base.device.copy(deviceId = e.deviceId))
    }

    const val SDK_VERSION = "0.1.0"
    const val MISSING_CONSENT = "consent_notice"
    const val MISSING_NOTIFICATIONS_ENABLED = "notifications_enabled"
}
