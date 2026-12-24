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
import androidx.annotation.VisibleForTesting
import androidx.work.WorkManager
import fieldvoice.capture.sdk.bench.BenchConfig
import fieldvoice.capture.sdk.export.DiagnosticsExport
import fieldvoice.capture.sdk.kws.Listening
import fieldvoice.capture.sdk.stt.DraftStt
import fieldvoice.capture.sdk.onboarding.Onboarding
import fieldvoice.capture.sdk.onboarding.OnboardingPlan
import fieldvoice.capture.sdk.onboarding.OnboardingStep
import fieldvoice.capture.sdk.onboarding.OnboardingStore
import fieldvoice.capture.sdk.runtime.CaptureIdentity
import fieldvoice.capture.sdk.runtime.ExitKind
import fieldvoice.capture.sdk.runtime.RecoveryOutcome
import fieldvoice.capture.sdk.runtime.RoomSessionIndex
import fieldvoice.capture.sdk.runtime.SessionCatalog
import fieldvoice.capture.sdk.runtime.SnapshotStore
import fieldvoice.capture.sdk.runtime.StartupRecovery
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.trigger.EntryPoint
import fieldvoice.capture.sdk.trigger.TriggerCommand
import fieldvoice.capture.sdk.trigger.TriggerContext
import fieldvoice.capture.sdk.trigger.TriggerPolicy
import fieldvoice.capture.sdk.trigger.TriggerRoute
import fieldvoice.capture.sdk.work.MaintenanceWork
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.AudioSignal
import fieldvoice.core.audio.android.AndroidMonoClock
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.ConsentRecord
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.FileServerContact
import fieldvoice.core.security.ReadGate
import fieldvoice.core.security.ReadGateConfig
import fieldvoice.core.security.ServerContact
import fieldvoice.core.telemetry.DefaultRedactor
import fieldvoice.core.telemetry.MetricPoint
import fieldvoice.core.telemetry.Metrics
import fieldvoice.core.telemetry.MetricsResource
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.security.AndroidSecurity
import fieldvoice.security.KeyScope
import fieldvoice.security.KeystoreGateKey
import fieldvoice.security.LogcatTelemetry
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.Retention
import fieldvoice.storage.RetentionReport
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.metrics.MetricsExportScheduler
import fieldvoice.sync.metrics.MetricsExporter
import fieldvoice.sync.metrics.MetricsWorkers
import fieldvoice.sync.photos.PhotoKind
import fieldvoice.sync.photos.PhotoOutbox
import fieldvoice.sync.photos.PhotoSend
import fieldvoice.sync.photos.PhotoUploadScheduler
import fieldvoice.sync.photos.PhotoWorkers
import fieldvoice.sync.catalogue.CatalogueApi
import fieldvoice.sync.catalogue.CatalogueRepository
import fieldvoice.sync.guides.GuideApi
import fieldvoice.sync.guides.GuideRepository
import fieldvoice.sync.guides.GuideSyncScheduler
import fieldvoice.sync.guides.GuideWorkers
import fieldvoice.sync.map.OfflineMapApi
import fieldvoice.sync.map.OfflineMapRepository
import fieldvoice.sync.map.OfflineMapScheduler
import fieldvoice.sync.map.OfflineMapWorkers
import fieldvoice.storage.PhotoFiles
import fieldvoice.sync.trail.ShiftTrailPolicy
import fieldvoice.sync.config.FileSettingsCache
import fieldvoice.sync.config.VerifiedSettings
import fieldvoice.sync.state.Availability
import fieldvoice.sync.state.ScouterFacts
import fieldvoice.sync.state.ScouterStateReporter
import fieldvoice.sync.api.ScouterState
import fieldvoice.sync.api.StatePosition
import fieldvoice.capture.sdk.runtime.AndroidBatteryGauge
import fieldvoice.sync.trail.ShiftTrailUploader
import fieldvoice.sync.trust.ReceiptKeyPins
import fieldvoice.sync.trust.UploadKeyPins
import fieldvoice.sync.trust.UploadTrust
import fieldvoice.sync.result.AndroidReviewNotifier
import fieldvoice.sync.check.AndroidCheckNotifier
import fieldvoice.sync.check.CheckFetcher
import fieldvoice.sync.check.CheckWorkers
import fieldvoice.sync.check.SubmissionScheduler
import fieldvoice.sync.check.SubmissionSender
import fieldvoice.capture.sdk.review.CheckSummary
import fieldvoice.capture.sdk.review.CheckView
import fieldvoice.capture.sdk.review.ScreenCheck
import fieldvoice.core.model.drive.DriveDetector
import fieldvoice.core.model.review.TranscriptCheck
import fieldvoice.sync.result.ResultFetchScheduler
import fieldvoice.sync.result.ResultFetcher
import fieldvoice.sync.result.ResultWorkers
import fieldvoice.sync.review.AndroidConflictNotifier
import fieldvoice.sync.review.ConflictResolver
import fieldvoice.core.model.review.RevisionConflict
import fieldvoice.sync.review.RevisionOutboxScheduler
import fieldvoice.sync.review.RevisionSender
import fieldvoice.sync.review.RevisionWorkers
import fieldvoice.capture.sdk.review.AndroidPlaybackController
import fieldvoice.capture.sdk.review.QueueSnapshot
import fieldvoice.capture.sdk.review.ReviewView
import fieldvoice.capture.sdk.review.ScreenReview
import fieldvoice.capture.sdk.review.SessionAudio
import fieldvoice.capture.sdk.review.SessionPcm
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.review.PlaybackController
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.session.TrailPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import fieldvoice.sync.result.ResultEventSink
import fieldvoice.sync.result.DeviceEventListener
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import fieldvoice.sync.upload.InServiceUploader
import fieldvoice.sync.upload.SessionUploader
import fieldvoice.sync.upload.SyncWorkers
import fieldvoice.sync.upload.CancelScheduler
import fieldvoice.sync.upload.SessionCanceller
import fieldvoice.sync.upload.DiscardScheduler
import fieldvoice.sync.upload.SessionDiscarder
import fieldvoice.sync.upload.SessionTrash
import fieldvoice.sync.upload.RestoreOutcome
import fieldvoice.sync.upload.UploadIdentity
import fieldvoice.sync.upload.WorkUploadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import fieldvoice.core.telemetry.RecentLogTelemetry
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.SupportQueueState
import fieldvoice.sync.api.SupportTicket
import fieldvoice.sync.api.SupportTicketList
import fieldvoice.sync.support.SupportBundle
import fieldvoice.sync.faults.FaultRepository
import fieldvoice.sync.faults.FaultApi
import fieldvoice.sync.assets.AssetApi
import fieldvoice.sync.assets.AssetRepository
import fieldvoice.sync.crewalerts.CrewAlertApi
import fieldvoice.sync.crewalerts.CrewAlertRepository
import fieldvoice.sync.api.AckVia
import fieldvoice.sync.messages.MessageApi
import fieldvoice.sync.messages.MessageRepository
import fieldvoice.sync.messages.NewMessage
import fieldvoice.sync.messages.RefreshOutcome
import fieldvoice.sync.messages.ReplyOutcome
import fieldvoice.capture.sdk.speech.SpeechScheduler
import fieldvoice.sync.workorders.WorkOrderApi
import fieldvoice.sync.briefing.BriefingApi
import fieldvoice.sync.briefing.BriefingRepository
import fieldvoice.sync.trust.WipeOrder
import fieldvoice.sync.workorders.WorkOrderRepository
import fieldvoice.context.sensors.location.CurrentLocation
import fieldvoice.context.sensors.location.LatLon
import fieldvoice.core.faults.Position
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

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
    /** How often the shift trail goes up when the org turned `shift_trail_upload` on (SEC-29, X5). */
    val shiftTrailPeriodMs: Long = ShiftTrailUploader.PERIOD_MS,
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
    /**
     * Signs each sealed manifest with the device key and verifies the server's signed receipt against the
     * pinned org key (T5.4). Null until both exist; a sealed Session then waits before its commit.
     */
    val uploadTrust: () -> UploadTrust? = { null },
    /**
     * The read API client (T2.5 `ApiClients.read`), or null while signed out. Only the result fetch, the
     * appliance's event stream and the screens' reads use it (T4.2, plan 0.4); the capture service and the
     * uploader never see it (12 R5/R6).
     */
    val readClient: () -> ReadClient? = { null },
    /**
     * A revoked device's wipe order, from the device stream's end frame (T8.19). The app verifies it against
     * the pinned org key before anything is erased; ignore it and nothing happens.
     */
    val onWipe: (WipeOrder) -> Unit = {},
    /**
     * Logging (08 §10, T2.10): every SDK log line goes here, redacted; nothing in the SDK calls
     * `android.util.Log` itself.
     */
    val telemetry: Telemetry = LogcatTelemetry(),
    /**
     * Bench builds only (T1.10, 08 §9.4): the battery sampler's settings; null (debug, release) = no
     * sampler. While the capture service runs it logs a `bench_sample` event every 5 min.
     */
    val bench: BenchConfig? = null,
    /**
     * The tool's report type (08 §7 `ReportTypeConfig`, reduced to T3.6): its id goes into `tool.report_type_hint`
     * unless the tool sets one, and [ReportTypePreset.urgentByDefault] starts every Session with the urgent
     * hint (`via = report_type`), so it uploads at once and the server shows an unconfirmed placeholder.
     */
    val reportType: ReportTypePreset? = null,
    /**
     * Voice review (T4.4, 08 §6): during a shift, read new reports back and take "yes confirm", "change
     * location", "cancel recording". Only with the wake-word models on the device; off = screen review only.
     */
    val voiceReview: Boolean = true,
    /**
     * The read gate for content screens (T5.6, 10 §4.4, §6.6): idle timeout (default 5 min) and the
     * lock after days without server contact (default 7). Org settings; compiled defaults until managed
     * config delivers them. Capture and the voice review never consult it.
     */
    val readGate: ReadGateConfig = ReadGateConfig(),
    /**
     * On-device draft transcript of each sealed Session (T5.16, 08 `ToolConfig.draftAsr`). Only when the
     * draft STT model is on the device; off, or without the model, there is no draft and nothing else changes.
     */
    val draftStt: Boolean = true,
)

/** 08 §7 `ReportTypeConfig`, the part capture needs. [id] must exist in the server's pack, e.g. `generic.hazard@1.0.0`. */
data class ReportTypePreset(val id: String, val urgentByDefault: Boolean = false)

/** Who a shift records for, once signed in and registered (T2.5). */
data class EnrolledIdentity(val userId: String, val deviceId: String)

/** The trail's latest fix to about 11 m (4 decimals), for the scouter's state under live_positions (T7.12). */
internal fun coarse(p: TrailPoint): StatePosition = StatePosition(
    lat = Math.round(p.lat * 1e4) / 1e4, lon = Math.round(p.lon * 1e4) / 1e4, accM = p.accM?.coerceAtLeast(11.0),
    fixAt = p.fixUtcMs?.let { java.time.Instant.ofEpochMilli(it).toString() },
)

enum class UiPhase { OFF, LISTENING, RECORDING, PAUSED }

/** What the home screen shows (08 §1.9 `ShiftUiState`, T1.7 subset). */
data class ShiftUiState(
    val phase: UiPhase = UiPhase.OFF,
    val shiftId: String? = null,
    val sessionId: String? = null,
    /** `SystemClock.elapsedRealtime()` ms when recording started (for an elapsed timer). */
    val recordingSinceElapsedMs: Long? = null,
    /**
     * The worker swiped the shift notification away twice (F6): it is not re-posted, so the home screen
     * shows a banner that the shift is still on (08 §2.5 E13).
     */
    val notificationHidden: Boolean = false,
    /** Why listening is paused (`PauseReason.wire`: `user`, `phone_call`, `mic_blocked`, …). */
    val pauseReason: String? = null,
    /** `SystemClock.elapsedRealtime()` ms when a timed user pause ends. */
    val resumeAtElapsedMs: Long? = null,
    /** The report being recorded carries the urgent hint (T3.6): it uploads as it records. */
    val urgent: Boolean = false,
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
 * from a visible Activity (F11). Nothing exported, and nothing driven by the server's event stream, can start
 * capture (10 §0 item 2): see [CaptureIntents].
 */
object CaptureSdk {
    /** Where the SDK logs (08 §10): the configured [CaptureSdkConfig.telemetry], logcat before [configure]. */
    val telemetry: Telemetry get() = runtime?.config?.telemetry ?: fallbackTelemetry
    private val fallbackTelemetry: Telemetry by lazy { LogcatTelemetry() }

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
        val security: AndroidSecurity,
        /** The recovery snapshot (08 §2.6, T2.9). */
        val snapshots: SnapshotStore,
        /** The wake word's models directory, or null when they aren't on the device (T3.2). */
        val listenModels: File? = null,
        /** The models directory when the draft STT model is on the device and [CaptureSdkConfig.draftStt] is on (T5.16). */
        val draftModels: File? = null,
    ) {
        /** `Settings.Global.BOOT_COUNT`: tells the read gate whether `elapsedRealtime` still counts from the contact. */
        private fun bootCount(): Int? =
            runCatching { android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT) }.getOrNull()

        /** Nearby faults, cached in Room for offline use (T6.12). */
        val faults: FaultRepository by lazy {
            FaultRepository({ uploads.repo.faultCache() }, { config.readClient()?.let(FaultApi::of) })
        }

        /** Register assets near a report, for the review screen's asset picker (Rscribe T8.1); kept in memory only. */
        val assets: AssetRepository by lazy { AssetRepository({ config.readClient()?.let(AssetApi::of) }) }

        /** The crew's work orders and ETRs, cached in Room for the countdown offline (T6.19). */
        val workOrders: WorkOrderRepository by lazy {
            WorkOrderRepository({ uploads.repo.workOrderCache() }, { config.readClient()?.let(WorkOrderApi::of) })
        }

        /** The org's how-to guides, downloaded for offline reading (T6.18). */
        val guides: GuideRepository by lazy {
            GuideRepository(
                File(app.noBackupFilesDir, "guides"),
                { config.readClient()?.let(GuideApi::of) },
                { GuideSyncScheduler.unmetered(app) },
            )
        }
        val guideWork: GuideSyncScheduler by lazy { GuideSyncScheduler.forContext(app) }

        /** The org's lists, materials and checklists for the damage assessment, kept as one file (Rscribe T8.2). */
        val catalogue: CatalogueRepository by lazy {
            CatalogueRepository(File(app.noBackupFilesDir, "catalogue"), { config.readClient()?.let(CatalogueApi::of) })
        }

        /** The territory map kept on the phone: basemap, assets, the crew's zones (Rscribe T8.3). */
        val offlineMap: OfflineMapRepository by lazy {
            OfflineMapRepository(
                File(app.noBackupFilesDir, "map"),
                { config.readClient()?.let(OfflineMapApi::of) },
                { GuideSyncScheduler.unmetered(app) },
            )
        }
        val mapWork: OfflineMapScheduler by lazy { OfflineMapScheduler.forContext(app) }

        /** The day's briefing, the last one kept in Room for the screen offline (T6.35). */
        val briefing: BriefingRepository by lazy {
            BriefingRepository({ uploads.repo.briefingCache() }, { config.readClient()?.let(BriefingApi::of) })
        }

        /** Alerts from other crews, cached in Room until they expire (T6.15). */
        val crewAlerts: CrewAlertRepository by lazy {
            CrewAlertRepository({ uploads.repo.crewAlertCache() }, { config.readClient()?.let(CrewAlertApi::of) })
        }

        /** Dispatch messages to this scouter and their receipts (Rscribe T7.17), kept in Room for the inbox. */
        val messages: MessageRepository by lazy {
            MessageRepository(
                { uploads.repo.messages() }, { config.readClient()?.let(MessageApi::of) },
                { runCatching { config.enrolment() }.getOrNull()?.deviceId },
                log = { config.telemetry.event("messages", mapOf("detail" to it)) },
            )
        }

        /** When an authenticated API call last succeeded (10 §6.6); the app's API clients record it. */
        val serverContact: ServerContact = FileServerContact(
            File(app.noBackupFilesDir, "server_contact"),
            elapsedMs = android.os.SystemClock::elapsedRealtime,
            bootCount = ::bootCount,
        )

        /**
         * Lazy: the gate key is made on first use, off the main thread. Time offline is measured on
         * `elapsedRealtime` within a boot, so moving the wall clock back doesn't reopen it (red team).
         */
        val readGate: ReadGate by lazy {
            ReadGate(
                KeystoreGateKey(app, config.readGate.keyTimeoutSec), serverContact, { config.readGate },
                nowElapsedMs = android.os.SystemClock::elapsedRealtime,
                bootCount = ::bootCount,
            )
        }
    }

    /**
     * Room and the uploaders (T2.6). Lazy: the SQLCipher key is unwrapped on first use, on a worker or
     * the io/capture thread, never in `configure`.
     */
    internal class Uploads(app: Application, store: SessionFileStore, security: AndroidSecurity, config: CaptureSdkConfig, trail: LocationTrail) {
        val repo: SessionRepository by lazy {
            SessionRepository(
                FieldVoiceDatabase.open(app, security.database.supportFactory()),
                // Red team: in hardened mode report text, revisions, drafts and fixes are sealed to K_read.
                fields = security.fields,
                onIllegal = { config.telemetry.event("session_transition_illegal", mapOf("detail" to it)) },
            )
        }
        val index = RoomSessionIndex(
            { repo }, store,
            log = { m, t -> config.telemetry.error("session_index_failed", t, mapOf("detail" to m)) },
            // Red team: a cancel reaches the server too, and the Session's pending upload work is dropped.
            cancelOnServer = { id -> cancels.enqueue(id) },
        )
        val cancels: CancelScheduler by lazy { CancelScheduler.forContext(app) }
        val canceller: SessionCanceller by lazy {
            SessionCanceller(
                repo, config.uploadClient, log = { config.telemetry.event("session_cancel", mapOf("detail" to it)) },
                withdrawn = { runCatching { store.withdrawn(SessionId(it)) != null }.getOrDefault(true) },
            )
        }
        // Red team (round 2): a trashed sealed Session is discarded on the server with its signed manifest.
        val discards: DiscardScheduler by lazy { DiscardScheduler.forContext(app) }
        val discarder: SessionDiscarder by lazy {
            SessionDiscarder(repo, store, config.uploadClient, config.uploadTrust, log = { config.telemetry.event("session_discard", mapOf("detail" to it)) })
        }
        val trash: SessionTrash by lazy {
            SessionTrash(repo, store, cancel = { cancels.enqueue(it) }, discard = { discards.enqueue(it) },
                log = { config.telemetry.event("session_trash", mapOf("detail" to it)) })
        }
        val uploader: SessionUploader by lazy {
            SessionUploader(
                repo, store, config.uploadClient,
                trust = config.uploadTrust,
                identity = { runCatching { config.enrolment() }.getOrNull()?.let { UploadIdentity(it.userId, it.deviceId) } },
                log = { config.telemetry.event("uploader", mapOf("detail" to it)) },
                // An urgent Session's events while it records (T3.6): only the running service has them.
                liveEvents = { id -> service?.liveEvents(id) },
                // An urgent Session's lead-in (SEC-29): the in-memory trail around the hint.
                leadIn = { boot, from, to -> trail.slice(boot, MonoNanos(from), MonoNanos(to)).points },
                afterCommit = { id -> results.afterUpload(id) },
                metrics = metrics,
                // Photos taken during the recording wait for the server to know the Session (T7.7).
                afterOpen = { photoWork.kick() },
            )
        }
        // SEC-29 / X5: the trail during a shift, only when the org's signed config turns it on.
        private val enrolled = { runCatching { config.enrolment() }.getOrNull() }
        // The org's signed settings (plan 0.6, T6.25 phone): verified, bound to this device, kept for the next process.
        val settings = VerifiedSettings(
            config.readClient, config.uploadTrust, deviceId = { enrolled()?.deviceId },
            FileSettingsCache(File(app.noBackupFilesDir, "config.jws")),
            log = { config.telemetry.event("config", mapOf("detail" to it)) },
        )
        val shiftTrailPolicy = ShiftTrailPolicy(settings)
        // Where the scouter stands, for the dashboard (Rscribe T7.12); the fix only under live_positions (D1).
        private val battery = AndroidBatteryGauge(app)
        val scouterState = ScouterStateReporter(
            config.readClient, { enrolled()?.deviceId }, settings,
            battery = { battery.levelPercent() },
            fix = { trail.snapshot().lastOrNull()?.let(::coarse) },
            log = { config.telemetry.event("scouter_state", mapOf("detail" to it)) },
        )
        val shiftTrail = ShiftTrailUploader(
            config.uploadClient, { enrolled()?.deviceId }, shiftTrailPolicy, { trail.snapshot() },
            newBatchId = { UlidGenerator(System::currentTimeMillis).revision().value },
            log = { config.telemetry.event("shift_trail", mapOf("detail" to it)) },
        )
        // Metrics (T5.18): stored in Room as they happen, exported by a worker once the phone is online.
        val metricsWork: MetricsExportScheduler by lazy { MetricsExportScheduler.forContext(app) }
        private val metricsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val metrics: Metrics = Metrics { metric, value, attrs ->
            val point = MetricPoint.of(metric, value, attrs, System.currentTimeMillis()) ?: return@Metrics
            metricsScope.launch {
                runCatching { repo.metrics.add(point); metricsWork.kick() }
                    .onFailure { config.telemetry.error("metrics_store_failed", it) }
            }
        }
        val exporter: MetricsExporter by lazy {
            MetricsExporter(
                { repo.metrics }, config.uploadClient, MetricsResource(
                    runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "unknown",
                    Build.VERSION.SDK_INT,
                ),
                DefaultRedactor,
                log = { config.telemetry.event("metrics_export", mapOf("detail" to it)) },
            )
        }
        // Photos (T6.10): sealed under a key each in no_backup, queued in Room, sent by a worker once online.
        val photoWork: PhotoUploadScheduler by lazy { PhotoUploadScheduler.forContext(app) }
        val photos: PhotoOutbox by lazy {
            PhotoOutbox(
                { repo.photos() },
                PhotoFiles(File(app.noBackupFilesDir, "photos"), security.fileCipher) { security.keys.deleteKey(KeyScope.photo(it)) },
                config.uploadClient, config.uploadTrust, deviceId = { enrolled()?.deviceId },
                newId = { UlidGenerator(System::currentTimeMillis).next() },
                // A photo of a Session goes once the server accepted its open (T7.7). A Session no longer on the
                // phone went long ago (or was thrown away): the server answers for it.
                sessionOpened = { sid -> repo.get(sid)?.serverAcked ?: true },
                onQueued = { photoWork.kick() },
                log = { config.telemetry.event("photos", mapOf("detail" to it)) },
            )
        }
        val work: WorkUploadScheduler by lazy { WorkUploadScheduler.forContext(app, repo, wifiOnly = { UploadPrefs.wifiOnly(app) }) }

        // Results (T4.2): the read client stays on these workers and the event stream.
        val results: ResultFetchScheduler by lazy { ResultFetchScheduler.forContext(app, repo) }
        val fetcher: ResultFetcher by lazy {
            ResultFetcher(repo, config.readClient, log = { config.telemetry.event("result_fetch", mapOf("detail" to it)) }, metrics = metrics, checks = checkFetcher)
        }
        val notifier = AndroidReviewNotifier(app) { _shift.value.phase != UiPhase.OFF }

        // The transcript check (Rscribe T7.6): found by the result fetch, sent from its own outbox.
        val checkFetcher: CheckFetcher by lazy { CheckFetcher(repo, config.readClient, log = { config.telemetry.event("transcript_check", mapOf("detail" to it)) }) }
        val checkWork: SubmissionScheduler by lazy { SubmissionScheduler.forContext(app) { repo } }
        val checkSender: SubmissionSender by lazy {
            SubmissionSender(repo, config.readClient, log = { config.telemetry.event("transcript_check", mapOf("detail" to it)) })
        }
        val checkNotifier = AndroidCheckNotifier(app) { _driving.value }
        val checkScreen: ScreenCheck by lazy {
            ScreenCheck({ repo }, { checkWork.kick() }, newKey = { UlidGenerator(System::currentTimeMillis).next() })
        }

        // The appliance's event stream (plan 0.4; replaces FCM): the read client, in this process only.
        val events: DeviceEventListener by lazy {
            DeviceEventListener(
                config.readClient,
                ResultEventSink({ results }, { _serverChanges.tryEmit(it) }),
                log = { config.telemetry.event("device_events", mapOf("detail" to it)) },
                onWipe = config.onWipe,
            )
        }

        // The revision outbox (T4.5): the capture service writes rows; the read client sends them from the worker.
        val outbox: RevisionOutboxScheduler by lazy { RevisionOutboxScheduler.forContext(app) { repo } }
        val revisions: RevisionSender by lazy {
            RevisionSender(repo, config.readClient, log = { config.telemetry.event("revision_outbox", mapOf("detail" to it)) })
        }
        val conflicts = AndroidConflictNotifier(app)
        val resolver: ConflictResolver by lazy { ConflictResolver({ repo }, { outbox.kick(expedited = false) }) }

        // The review and queue screens (T4.6): outbox writes like the voice review's, and the evidence audio.
        val screen: ScreenReview by lazy { ScreenReview({ repo }, { store }, { outbox.kick(it) }) }
        val sessionAudio: (SessionId) -> SessionPcm? = { SessionAudio.read(store, it) }
    }

    @Volatile private var runtime: Runtime? = null

    /**
     * Device tests only (T4.7's scripted run): the microphone the next shift's service opens instead of
     * `AudioRecord`, given the runtime clock and the controller's signal sink. Null in the app.
     */
    @VisibleForTesting @Volatile internal var micForTests: ((MonoClock, (AudioSignal) -> Unit) -> AudioCapture)? = null
    @Volatile private var service: CaptureService? = null

    private val _shift = MutableStateFlow(ShiftUiState())
    val shift: StateFlow<ShiftUiState> = _shift.asStateFlow()

    /** A [serverChanges] value: the stream (re)started, so anything may have changed. */
    const val RESYNC = ResultEventSink.RESYNC
    private val _serverChanges = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * What changed on the appliance while the app is open or a shift runs (`session_result`, `report`,
     * `hazard_flag`, `crew_alert`, `work_order`, `guide`, or [RESYNC]). Results are fetched already; a screen showing
     * faults, alerts or orders refreshes its own list. Carries no ids or text: those come from the API.
     */
    val serverChanges: SharedFlow<String> = _serverChanges.asSharedFlow()
    private val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val driveLock = Any()
    private var drive = DriveDetector()
    private val _availability = MutableStateFlow<Availability>(Availability.Free)
    /** What the scouter chose (Rscribe T7.12): free, unavailable, or on the way to a work order. Back to free at shift end. */
    val availability: StateFlow<Availability> = _availability.asStateFlow()

    /** Sets [availability]; the dashboard hears it with the next state report. */
    fun setAvailability(a: Availability) {
        _availability.value = a
    }

    private val _scouterState = MutableStateFlow<ScouterState?>(null)
    /** Where the server has the scouter (T7.12): may be `on_job` or `verifying` where the phone said available. */
    val scouterState: StateFlow<ScouterState?> = _scouterState.asStateFlow()

    private val _settings = MutableStateFlow<VerifiedSettings.Snapshot?>(null)
    /** The org's verified settings (T6.25): feature flags for the screens. Null until verified (or from the cache). */
    val settings: StateFlow<VerifiedSettings.Snapshot?> = _settings.asStateFlow()

    private val stateIo = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "fv-scouter-state").also { it.isDaemon = true }
    }

    private val _driving = MutableStateFlow(false)

    /**
     * Whether the vehicle is moving (Rscribe T7.6), from the shift's GPS speed: screens show no editor
     * while it is. False with no shift running (no fixes for 2 minutes counts as parked).
     */
    val driving: StateFlow<Boolean> = _driving.asStateFlow()

    private val _speechVoice = MutableStateFlow<fieldvoice.capture.sdk.feedback.VoiceSource?>(null)

    /**
     * Which voice says the phone's lines (Rscribe T7.9): an offline system voice, the bundled one, or
     * [VoiceSource.NONE][fieldvoice.capture.sdk.feedback.VoiceSource.NONE], where lines are shown ([unspokenLines])
     * instead of said and the home screen should warn. A network voice is never used. Null until known: the shift's
     * first line, or [checkSpeechVoice].
     */
    val speechVoice: StateFlow<fieldvoice.capture.sdk.feedback.VoiceSource?> = _speechVoice.asStateFlow()

    private val _unspokenLines = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** A line the phone would have said but has no offline voice for (T7.9): show it while the app is on screen. */
    val unspokenLines: SharedFlow<String> = _unspokenLines.asSharedFlow()

    /**
     * Finds which voice the phone would use (starts the system TTS engine for a moment), for the home screen's
     * warning before a shift. Updates [speechVoice].
     */
    suspend fun checkSpeechVoice(): fieldvoice.capture.sdk.feedback.VoiceSource = withContext(Dispatchers.IO) {
        val rt = runtime()
        val source = fieldvoice.capture.sdk.feedback.VoiceChooser.probe(rt.app, File(rt.app.noBackupFilesDir, "models")) { name, fields ->
            rt.config.telemetry.event(name, fields)
        }
        onSpeechVoice(source)
        source
    }

    internal fun onSpeechVoice(source: fieldvoice.capture.sdk.feedback.VoiceSource) {
        _speechVoice.value = source
        runtime?.app?.let { fieldvoice.capture.sdk.feedback.FeedbackPrefs.setVoice(it, source) }
    }

    internal fun onUnspoken(text: String) {
        _unspokenLines.tryEmit(text)
    }

    private val _cameraRequests = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Rscribe T8.5: "take photo" was said in a report; the value is the report's session id. The app, when on
     * screen, opens the camera for it as its photo button does. Android doesn't let a background app open one.
     */
    val cameraRequests: SharedFlow<String> = _cameraRequests.asSharedFlow()

    /** False when no screen is collecting [cameraRequests] (the app isn't open). */
    internal fun requestCamera(sessionId: String): Boolean =
        _cameraRequests.subscriptionCount.value > 0 && _cameraRequests.tryEmit(sessionId)

    /** A trail fix from the capture service (monotonic time). */
    internal fun onTrailFix(atNs: Long, speedMps: Double?) {
        _driving.value = synchronized(driveLock) { drive.fix(atNs, speedMps) }
    }

    /** The capture service's periodic tick, so "parked" comes without a new fix. */
    internal fun driveTick(atNs: Long) {
        _driving.value = synchronized(driveLock) { drive.tick(atNs) }
    }

    /** The shift ended: no more fixes, so the phone counts as parked. */
    internal fun driveStopped() {
        synchronized(driveLock) { drive = DriveDetector() }
        _driving.value = false
    }

    private val _sessions = MutableStateFlow<List<SessionSummary>>(emptyList())
    val sessions: StateFlow<List<SessionSummary>> = _sessions.asStateFlow()

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fv-sdk-io").also { it.isDaemon = true } }

    /**
     * Held while recovery seals packages (startup, sweep). The capture service waits for it before its
     * first shift, so recovery never seals a package a live shift is writing (08 §2.6).
     */
    private val recoveryGate = Semaphore(1)

    private val _lastRecovery = MutableStateFlow<RecoveryOutcome?>(null)

    /**
     * The last startup or sweep recovery (08 §2.6). The app can show what the notification says when
     * notifications are off ([RecoveryOutcome.alertPosted] false, E12).
     */
    val lastRecovery: StateFlow<RecoveryOutcome?> = _lastRecovery.asStateFlow()

    @Volatile private var notificationHidden = false

    @Synchronized
    fun configure(app: Application, config: CaptureSdkConfig) {
        if (runtime != null) return
        val clock = AndroidMonoClock(app)
        // Encryption at rest (10 §4.1–4.2): one Tink StreamingAead key per Session/shift, wrapped by the
        // Keystore. Lazy: the Keystore is first touched on the io thread (recovery), not here.
        // no_backup keeps files and keys out of every backup (10 §4.6).
        // Hardened mode (10 §4.3, T5.7): on API 35+, once enrolment pinned the org's upload key, each new
        // Session key is sealed to K_read (needs the device unlocked) and to that key (the manifest's `enc`).
        val security = AndroidSecurity.create(app, uploadKey = { secrets -> UploadKeyPins(secrets, ReceiptKeyPins(secrets)).current() })
        val cipher: FileCipher = security.fileCipher
        val store = SessionFileStore(
            File(app.noBackupFilesDir, "fieldvoice"), cipher,
            encFor = { security.keys.uploadWrap(KeyScope.session(it.value)) },
            // Red team: the device key signs each manifest at the seal; finalize and discard send that JWS.
            // Null (no key or no pinned receipt key yet): the uploader signs at finalize instead.
            signManifest = { m -> config.uploadTrust()?.signManifest(m) },
        )
        val trail = LocationTrail()
        val uploads = Uploads(app, store, security, config, trail)
        val snapshots = PrefsSnapshotStore(app)
        // The wake word (T3.2) when its models are on the device; checked once per process. With it the
        // VAD drives the silence knock and stop too (CaptureParams.vad); without it, buttons only.
        val models = File(app.noBackupFilesDir, "models")
        val listening = Listening.available(models)
        val drafting = config.draftStt && DraftStt.available(models)
        // The engines each Session records (open.json and the manifest): the draft engine too when it will run (T5.17).
        val identity = identity(app, config).let { id ->
            val engines = if (listening) Listening.engines else id.engines
            id.copy(engines = engines.copy(draftAsr = DraftStt.engine.takeIf { drafting }))
        }
        val rt = Runtime(
            app, clock, store, cipher, trail, identity, SessionCatalog(store),
            CaptureParams(maxDurationMs = config.maxRecordingMs, vad = listening, urgentByDefault = config.reportType?.urgentByDefault == true),
            config.mediaButtonTrigger, config, OnboardingStore(app), uploads, security, snapshots,
            listenModels = models.takeIf { listening },
            draftModels = models.takeIf { drafting },
        )
        config.telemetry.event("wake_word", mapOf("available" to listening))
        config.telemetry.event("draft_stt", mapOf("available" to (rt.draftModels != null)))
        config.telemetry.event("hardened_mode", mapOf("capable" to security.hardened))
        runtime = rt
        _speechVoice.value = fieldvoice.capture.sdk.feedback.FeedbackPrefs.voice(app)
        // WorkManager's default factory creates SessionSyncWorker; it finds the uploader here (lazily, on its thread).
        SyncWorkers.graph = { SyncWorkers.Graph(uploads.uploader, uploads.work, uploads.canceller, uploads.discarder) }
        ResultWorkers.graph = { ResultWorkers.Graph(uploads.fetcher, uploads.results, uploads.notifier, uploads.checkNotifier) }
        CheckWorkers.graph = { CheckWorkers.Graph(uploads.checkSender, uploads.checkWork) }
        RevisionWorkers.graph = { RevisionWorkers.Graph(uploads.revisions, uploads.outbox, uploads.conflicts) }
        MetricsWorkers.exporter = { uploads.exporter }
        PhotoWorkers.outbox = { uploads.photos }
        GuideWorkers.repo = { rt.guides }
        OfflineMapWorkers.repo = { rt.offlineMap }
        // The event stream is open while the app is on screen or a shift runs.
        val gate = EventStreamGate(open = { uploads.events.start() }, close = { uploads.events.stop() })
        app.registerActivityLifecycleCallbacks(ForegroundTracker(gate::foreground))
        streamScope.launch { _shift.map { it.phase != UiPhase.OFF }.distinctUntilChanged().collect(gate::shift) }
        // Revisions a killed process left unsent go now rather than at the next sweep.
        uploads.outbox.kickIfPending()
        // Transcript checks (T7.6) a killed process left unsent.
        uploads.checkWork.kickIfPending()
        // Measurements a killed process left (T5.18) go out once the phone is online.
        uploads.metricsWork.kick()
        // Photos still queued (T6.10) go once the phone is online; the worker finds none if the queue is empty.
        uploads.photoWork.kick()
        // Guides (T6.18) sync at start, when the server says one changed, and after a reconnect.
        rt.guideWork.kick()
        streamScope.launch { serverChanges.filter { it == "guide" || it == RESYNC }.collect { rt.guideWork.kick() } }
        // The assessment's catalogue (T8.2): the copy on the phone at once, then the server's at start, when setup
        // changes and after a reconnect. A failure keeps the copy; the next of those tries again.
        streamScope.launch {
            runCatching { rt.catalogue.sync() }
            serverChanges.filter { it == "catalogue" || it == RESYNC }.collect { runCatching { rt.catalogue.sync() } }
        }
        // The offline map (T8.3): what is on the phone at once, then a sync at start, when a patrol zone changes and
        // after a reconnect. The worker holds the large downloads for Wi-Fi.
        streamScope.launch {
            runCatching { rt.offlineMap.load() }
            rt.mapWork.kick()
            serverChanges.filter { it == "patrol_zone" || it == RESYNC }.collect { rt.mapWork.kick() }
        }
        // Dispatch messages (T7.17): at start, when one is sent, and after a reconnect (which also sends the receipts
        // of steps taken offline).
        syncMessages()
        streamScope.launch { serverChanges.filter { it == "message" || it == RESYNC }.collect { syncMessages() } }
        startScouterState(rt)
        // The snapshot of the process that died is read now, before any new shift can write its own.
        val snapshot = runCatching { snapshots.load() }.getOrNull()
        recoveryGate.acquireUninterruptibly()
        io.execute {
            try {
                val exit = runCatching { ExitReasons.lastExit(app, snapshots) }.getOrDefault(ExitKind.UNKNOWN)
                val outcome = recovery(rt).run(snapshot, exit)
                outcome.sealed.forEach { (_, r) -> config.telemetry.event("recovery_sealed", mapOf("result" to r.javaClass.simpleName)) }
                if (outcome.snapshot != null) {
                    config.telemetry.event(
                        "startup_recovery",
                        mapOf("exit" to exit, "state" to outcome.snapshot.state, "alert" to outcome.plan.alert, "shift_interrupted" to outcome.plan.shiftInterrupted, "posted" to outcome.alertPosted),
                    )
                }
                _lastRecovery.value = outcome
            } catch (t: Exception) {
                config.telemetry.error("startup_recovery_failed", t)
            } finally {
                recoveryGate.release()
            }
            runCatching { MaintenanceWork.schedule(app) }.onFailure { config.telemetry.error("maintenance_schedule_failed", it) }
            // Red team: rows stored in the clear before hardened mode was on are sealed now (no unlock needed).
            runCatching { runBlocking { uploads.repo.sealPlaintext() } }
                .onSuccess { n -> if (n > 0) config.telemetry.event("db_rows_sealed", mapOf("rows" to n)) }
                .onFailure { config.telemetry.error("db_seal_failed", it) }
            refreshSessions()
        }
    }

    /**
     * 08 §2.6 `StartupRecovery` over this runtime: seal unsealed packages (JVM FLAC encoder), Room catches
     * up, every pending Session gets WorkManager work (F4 fallback), then the snapshot's shift and alert.
     */
    private fun recovery(rt: Runtime) = StartupRecovery(
        snapshots = rt.snapshots,
        recoverPackages = { rt.catalog.recoverUnsealed(rt.trail) { _, t -> rt.config.telemetry.error("recover_package_failed", t) } },
        index = rt.uploads.index,
        kickUploads = {
            rt.uploads.work.kickAll()
            // Results whose fetch was lost with the process (T4.2).
            rt.uploads.results.syncAll(expedited = false, includeReviewing = false)
        },
        alerts = { a, saved -> CaptureNotifications(rt.app).postRecoveryAlert(a, saved) },
        bootCount = { PrefsSnapshotStore.bootCount(rt.app).takeIf { it >= 0 } ?: rt.clock.bootCount() },
        monoNowNs = { rt.clock.mono().value },
        micGranted = { rt.app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
        log = { m, t -> rt.config.telemetry.error("recovery_step_failed", t, mapOf("detail" to m)) },
    )

    /**
     * Waits until startup recovery has finished (≤ [timeoutMs]); true if it has. The capture service calls
     * it on its thread before the first shift; the boot receiver before it returns.
     */
    fun awaitRecovery(timeoutMs: Long): Boolean {
        if (runtime == null) return true
        if (!recoveryGate.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) return false
        recoveryGate.release()
        return true
    }

    val isConfigured: Boolean get() = runtime != null

    /**
     * `SweepWorker` (08 §3.5, every 15 min): (c) a shift whose service is gone without its process (no
     * service here, snapshot still active, heartbeat older than 3 min) gets the recovery a cold start would
     * have run, alert included (E7); (a) pending Sessions are re-kicked; (b) Sessions still waiting for their
     * result are fetched; (e) unsent revisions are sent. Never starts capture.
     */
    internal fun sweep(nowUtcMs: Long = System.currentTimeMillis()): RecoveryOutcome? {
        val rt = runtime ?: return null
        var outcome: RecoveryOutcome? = null
        if (recoveryGate.tryAcquire(SWEEP_GATE_WAIT_S, TimeUnit.SECONDS)) {
            try {
                val snap = rt.snapshots.load()
                if (service == null && snap != null && snap.active && nowUtcMs - snap.heartbeatUtcMs >= SWEEP_STALE_MS) {
                    outcome = recovery(rt).run(snap, ExitKind.KILLED).also { _lastRecovery.value = it }
                    rt.config.telemetry.event("sweep_recovery", mapOf("alert" to outcome.plan.alert, "shift_interrupted" to outcome.plan.shiftInterrupted, "posted" to outcome.alertPosted))
                    refreshSessions()
                }
            } finally {
                recoveryGate.release()
            }
        }
        runCatching { rt.uploads.work.kickAll() }.onFailure { rt.config.telemetry.error("sweep_kick_failed", it) }
        // (b) results still missing (T4.2): a fetch that gave up, or an event missed while the stream was closed.
        runCatching { rt.uploads.results.syncAll(expedited = false, includeReviewing = false) }.onFailure { rt.config.telemetry.error("sweep_fetch_failed", it) }
        // (e) unsent revisions (T4.5): a run that is waiting for sign-in or was never started.
        runCatching { rt.uploads.outbox.kickIfPending() }.onFailure { rt.config.telemetry.error("sweep_revisions_failed", it) }
        // (e) and unsent transcript checks (T7.6).
        runCatching { rt.uploads.checkWork.kickIfPending() }.onFailure { rt.config.telemetry.error("sweep_checks_failed", it) }
        return outcome
    }

    /**
     * `RetentionWorker` (08 §3.5, every 6 h): PCM parts covered by a sealed manifest, trash past 24 h, acked
     * Sessions (verified receipt) once DONE or 24 h after the receipt (T5.5, 10 §4.10), shift logs (with
     * their location events) 12 h after the shift ended, old tombstones. Purged Sessions and shift logs are
     * crypto-shredded (10 §4.1): the data key first, then the files. Un-acked Sessions are never deleted here.
     */
    internal suspend fun runRetention(): RetentionReport? {
        val rt = runtime ?: return null
        val parts = rt.catalog.releaseSealedParts()
        val report = Retention(
            repo = rt.uploads.repo, store = rt.store,
            shredSession = { rt.security.keys.deleteKey(KeyScope.session(it.value)) },
            shredShift = { rt.security.keys.deleteKey(KeyScope.shift(it.value)) },
            liveShift = { _shift.value.shiftId },
            log = { m, t -> rt.config.telemetry.error("retention_step_failed", t, mapOf("detail" to m)) },
        ).run()
        rt.config.telemetry.event(
            "retention",
            mapOf(
                "parts" to parts, "trash_purged" to report.trashPurged.size, "acked_shredded" to report.ackedShredded.size,
                "shift_logs_deleted" to report.shiftLogsDeleted.size, "tombstones_deleted" to report.tombstonesDeleted,
            ),
        )
        if (report.trashPurged.isNotEmpty() || report.ackedShredded.isNotEmpty()) refreshSessions()
        return report
    }

    /**
     * 04 §1.2 verbose mode: earcons plus short speech (the default). False is quiet mode: earcons, and
     * speech only where a sound alone can't explain (errors, pauses).
     */
    /** The org turned on `shift_trail_upload` (verified) and this phone sends its trail during the shift: for a notice. */
    val sharesTrailDuringShift: Boolean get() = runtime?.uploads?.shiftTrailPolicy?.enabled == true

    var verboseFeedback: Boolean
        get() = runtime?.app?.let { fieldvoice.capture.sdk.feedback.FeedbackPrefs.verbose(it) } ?: true
        set(v) = fieldvoice.capture.sdk.feedback.FeedbackPrefs.setVerbose(runtime().app, v)

    /** F6: the service stopped re-posting its notification after a second swipe. */
    internal fun setNotificationHidden(hidden: Boolean) {
        notificationHidden = hidden
        _shift.value = _shift.value.copy(notificationHidden = hidden && _shift.value.phase != UiPhase.OFF)
    }

    internal fun runtime(): Runtime = checkNotNull(runtime) { "CaptureSdk.configure was not called" }

    /** The onboarding state (T2.8): which 08 §8.2 step to show, and what blocks Start shift. */
    fun onboarding(ctx: Context): OnboardingPlan {
        val rt = runtime()
        return Onboarding.plan(ctx, rt.onboarding, rt.config.consentNoticeVersion, rt.config.notificationsRequired)
    }

    /**
     * The read gate for content screens (T5.6): the report list, transcript, playback and map ask it
     * before showing anything. Its `state()` uses the Keystore: call it off the main thread.
     */
    val readGate: ReadGate get() = runtime().readGate

    /** Where the app's API clients record accepted authenticated calls (`ApiClients(contact = …)`). */
    val serverContact: ServerContact get() = runtime().serverContact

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
            telemetry.error("start_shift_failed", t)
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
        telemetry.event("trigger", mapOf("entry" to entry, "command" to command, "route" to route.javaClass.simpleName))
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
     * Before a remote wipe erases anything (T8.19, 08 `RemoteWipe`): ends the shift (waiting up to [timeoutMs]
     * for the service to stop), closes the device stream and cancels every queued job. Blocking: not on the
     * main thread.
     */
    fun haltForWipe(timeoutMs: Long = 5_000) {
        val rt = runtime ?: return
        stopShift(Trigger.SYSTEM)
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (_shift.value.phase != UiPhase.OFF && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
        rt.uploads.events.stop()
        runCatching { WorkManager.getInstance(rt.app).cancelAllWork().result.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    /**
     * Tell capture the in-app camera opened or closed (Rscribe T7.7). While it is open the report being
     * recorded doesn't end on silence (for two minutes at most); the length cap still applies, and the
     * location trail keeps running. Call it with false when the camera goes, whatever the outcome.
     */
    fun cameraOpen(open: Boolean) {
        service?.post { it.camera(open) }
    }

    /**
     * Pause listening for [forMs] (null: until [resume]); 04 §2.5 offers 15 min, 1 h and "until I
     * resume". Says how long, and resumes by itself when the time is up. Ignored without a shift.
     */
    fun pause(forMs: Long? = CaptureIntents.DEFAULT_PAUSE_MS) {
        service?.post { it.pause(forMs) }
    }

    /** Ends a pause early (also retries after a microphone fault). */
    fun resume(source: Trigger = Trigger.APP_BUTTON) {
        service?.post { it.resume(source) }
    }

    /**
     * The Hazard button (T3.6, 12 R7): starts a report with the urgent hint, or marks the one being recorded
     * urgent. Its chunks and events upload as it records, on any network, and the server shows an unconfirmed
     * hazard at once. Ignored without a shift; while paused it is refused like Record (a call, a blocked mic).
     */
    fun hazard(source: Trigger = Trigger.APP_BUTTON) {
        service?.post { it.recordNow(source, urgent = true) }
    }

    /**
     * Upload only on Wi-Fi (08 §3.5): Sessions wait for an unmetered network, except urgent ones (T3.6).
     * Takes effect for the next upload request.
     */
    var wifiOnlyUploads: Boolean
        get() = runtime?.app?.let { UploadPrefs.wifiOnly(it) } ?: false
        set(v) = UploadPrefs.setWifiOnly(runtime().app, v)

    /**
     * Sign-in or registration finished (T2.5): Sessions held for a credential, or recorded before
     * registration (`unenrolled`), can upload now.
     */
    fun onCredentialsChanged() {
        val rt = runtime ?: return
        val s = service
        if (s != null) s.uploads.onCredentialsChanged() else io.execute { runCatching { rt.uploads.work.onCredentialsChanged() } }
        rt.uploads.events.onCredentialsChanged()
        io.execute {
            runCatching {
                rt.uploads.results.syncAll(expedited = false, includeReviewing = false)
                rt.uploads.outbox.kickIfPending(replace = true)
                rt.uploads.checkWork.kickIfPending(replace = true)
            }.onFailure { rt.config.telemetry.error("result_kick_failed", it) }
        }
    }

    /**
     * Review revisions the server's changes stopped (T4.5, 08 §6.5): the app shows both values and lets
     * the worker pick ([resolveConflict]). Empty before [configure].
     */
    fun revisionConflicts(): Flow<List<RevisionConflict>> {
        val rt = runtime ?: return flowOf(emptyList())
        // The repository opens the encrypted database: never on the caller's (main) thread.
        return flow { emitAll(rt.uploads.resolver.observe()) }.flowOn(Dispatchers.IO)
    }

    /** The worker keeps their revision ([keepMine]: sent again on top of the server's version) or takes the server's. */
    fun resolveConflict(revisionId: String, keepMine: Boolean) {
        val rt = runtime ?: return
        io.execute {
            runCatching { runBlocking { if (keepMine) rt.uploads.resolver.keepMine(revisionId) else rt.uploads.resolver.takeTheirs(revisionId) } }
                .onFailure { rt.config.telemetry.error("conflict_resolve_failed", it) }
        }
    }

    /**
     * The queue screen (T4.6, 04 §2.4): every Session with its report and stage, and when the phone last
     * synced. Empty before [configure].
     */
    fun reviewQueue(): Flow<QueueSnapshot> {
        val rt = runtime ?: return flowOf(QueueSnapshot(emptyList(), null))
        return flow { emitAll(rt.uploads.screen.queue()) }.flowOn(Dispatchers.IO)
    }

    /**
     * "Report a problem" (T6.21): the worker's [description], app and Android versions, the newest redacted
     * log lines (when [CaptureSdkConfig.telemetry] is a [RecentLogTelemetry]) and
     * upload-queue counts, posted with the read client. Never audio, transcripts or locations.
     */
    suspend fun reportProblem(description: String): ApiResult<SupportTicket> {
        val rt = runtime ?: return ApiFailure.NoCredential
        return withContext(Dispatchers.IO) {
            val c = rt.uploads.repo.queueCounts()
            val now = System.currentTimeMillis()
            val queue = SupportQueueState(
                c.sessions, c.chunks, c.revisions, c.metrics,
                c.oldestPendingUtcMs?.let { ((now - it) / 1000).coerceAtLeast(0) },
            )
            val lines = (rt.config.telemetry as? RecentLogTelemetry)?.recent().orEmpty()
            val body = SupportBundle.build(
                description, rt.config.tool.version, android.os.Build.VERSION.SDK_INT, lines, queue,
                DefaultRedactor,
            )
            val api = rt.config.readClient() ?: return@withContext ApiFailure.NoCredential
            api.postSupportTicket(body)
        }
    }

    /** Faults near the worker (plan 14 T6.12, T6.13): null before [configure]. */
    val faults: FaultRepository? get() = runtime?.faults

    /** Assets near a report for the review screen's picker (Rscribe T8.1); null before [configure]. */
    val assets: AssetRepository? get() = runtime?.assets

    /** Roadblocks and flooding other crews reported nearby (T6.15); null before [configure]. */
    val crewAlerts: CrewAlertRepository? get() = runtime?.crewAlerts

    /** Dispatch messages to this scouter (Rscribe T7.17); null before [configure]. */
    val messages: MessageRepository? get() = runtime?.messages

    private val messageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _incomingMessages = MutableSharedFlow<NewMessage>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Messages just fetched and not yet said or acknowledged: a running shift speaks them (T7.17). */
    internal val incomingMessages: SharedFlow<NewMessage> = _incomingMessages.asSharedFlow()

    /** Fetches new messages, sends waiting receipts and prunes week-old ones. Any thread; returns at once. */
    fun syncMessages() {
        val repo = messages ?: return
        messageScope.launch {
            runCatching {
                val r = repo.refresh()
                if (r is RefreshOutcome.Fetched) r.fresh.forEach { _incomingMessages.tryEmit(it) }
                repo.sendReceipts()
                repo.prune()
            }.onFailure { telemetry.error("messages_sync_failed", it) }
        }
    }

    /** The shift said message [id] in full (T7.17). Any thread. */
    internal fun messageSpoken(id: String) = messageStep { it.spoken(id) }

    /** "Copy that" in the window after the shift said message [id] (T7.17). Any thread. */
    internal fun messageAckedByVoice(id: String) = messageStep { it.acknowledge(id, AckVia.VOICE) }

    /**
     * The inbox button (T7.17): false when it was already acknowledged. A line still waiting to be said is
     * withdrawn: the scouter has read it.
     */
    suspend fun acknowledgeMessage(id: String, via: AckVia = AckVia.BUTTON): Boolean {
        val repo = messages ?: return false
        service?.post { it.withdrawSpeech(SpeechScheduler.messageTag(id)) }
        return withContext(Dispatchers.IO) { repo.acknowledge(id, via) }.also { if (it) messageStep { true } }
    }

    /** The one typed reply to message [id], after the acknowledgment (T7.17). */
    suspend fun replyToMessage(id: String, text: String): ReplyOutcome {
        val repo = messages ?: return ReplyOutcome.Refused
        return withContext(Dispatchers.IO) { repo.reply(id, text) }.also { if (it == ReplyOutcome.Queued) messageStep { true } }
    }

    /** Records a step (when [step] wrote one) and sends the receipts, off the caller's thread. */
    private fun messageStep(step: suspend (MessageRepository) -> Boolean) {
        val repo = messages ?: return
        messageScope.launch {
            runCatching { if (step(repo)) repo.sendReceipts() }.onFailure { telemetry.error("message_receipt_failed", it) }
        }
    }

    /** The day's briefing around the crew's work (T6.35); null before [configure]. */
    val briefing: BriefingRepository? get() = runtime?.briefing

    /** The crew's work orders and their ETRs (T6.19); null before [configure]. */
    val workOrders: WorkOrderRepository? get() = runtime?.workOrders

    /** The org's catalogue for the damage assessment (Rscribe T8.2); null before [configure]. */
    val catalogue: CatalogueRepository? get() = runtime?.catalogue

    /** The org's how-to guides kept on the phone (T6.18); null before [configure]. */
    val guides: GuideRepository? get() = runtime?.guides

    /** The offline territory map (Rscribe T8.3); null before [configure]. */
    val offlineMap: OfflineMapRepository? get() = runtime?.offlineMap

    /** Syncs the offline map now (the map screen's Refresh); large downloads still wait for Wi-Fi. */
    fun syncOfflineMap() {
        runtime?.mapWork?.kick()
    }

    /** One fresh position for the fault screen; null without permission or a fix within [timeoutMs]. */
    suspend fun currentPosition(context: android.content.Context, timeoutMs: Long = 15_000): Position? =
        fix(context, timeoutMs)?.let { Position(it.lat, it.lon, System.currentTimeMillis()) }

    private suspend fun fix(context: android.content.Context, timeoutMs: Long): LatLon? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<LatLon?> { cont ->
                val cancel = CurrentLocation.request(context.applicationContext) { if (cont.isActive) cont.resume(it) }
                cont.invokeOnCancellation { cancel() }
            }
        }

    /** What [savePhoto] did. */
    sealed interface PhotoSaved {
        /** Sealed and queued; it goes to the server once online. */
        data class Queued(val id: String) : PhotoSaved
        /** No position: the server places every photo, so it isn't kept. */
        data object NoLocation : PhotoSaved
        data object NotReady : PhotoSaved
    }

    /**
     * Keeps a photo of a fault ([flagId], plan 14 T6.10), of a report ([sessionId], Rscribe T7.7), or both:
     * [jpeg] is sealed to disk under its own key at once and queued. Time is when it was taken; place is a
     * fresh fix (the server checks it against the trail, never EXIF). A report's photo goes once the server
     * has the report's Session. Give at least one of the two.
     */
    suspend fun savePhoto(
        context: android.content.Context, flagId: String?, kind: PhotoKind, jpeg: ByteArray, takenAtUtcMs: Long,
        sessionId: String? = null,
    ): PhotoSaved {
        require(flagId != null || sessionId != null) { "a photo belongs to a fault, a report or both" }
        val rt = runtime ?: return PhotoSaved.NotReady
        val at = fix(context, 15_000) ?: return PhotoSaved.NoLocation
        return withContext(Dispatchers.IO) {
            PhotoSaved.Queued(
                rt.uploads.photos.add(jpeg, kind, flagId, sessionId, takenAtUtcMs = takenAtUtcMs, lat = at.lat, lon = at.lon, accM = at.accM),
            )
        }
    }

    /**
     * Queues the marks drawn over [photoId] (plan 14 T6.11) as a transparent [png] layer the server keeps beside
     * the untouched photo. It goes after its photo. Null when there is no such photo on this phone.
     */
    suspend fun saveDrawing(photoId: String, png: ByteArray): String? {
        val rt = runtime ?: return null
        return withContext(Dispatchers.IO) { rt.uploads.photos.addDrawing(photoId, png) }
    }

    /** Tries to send [photoId] now (with any photo queued ahead of it), for "Mark fixed". */
    suspend fun sendPhoto(photoId: String): PhotoSend {
        val rt = runtime ?: return PhotoSend.WaitForSignIn
        return withContext(Dispatchers.IO) { rt.uploads.photos.sendNow(photoId) }
    }

    /** Whether an after photo of [flagId] from this phone reached the server ("Mark fixed" needs one). */
    suspend fun hasSentAfterPhoto(flagId: String): Boolean {
        val rt = runtime ?: return false
        return withContext(Dispatchers.IO) { rt.uploads.photos.hasSentAfter(flagId) }
    }

    /** The worker's support tickets with status and support's replies (T6.21). */
    suspend fun supportTickets(): ApiResult<SupportTicketList> {
        val rt = runtime ?: return ApiFailure.NoCredential
        return withContext(Dispatchers.IO) {
            rt.config.readClient()?.listSupportTickets() ?: ApiFailure.NoCredential
        }
    }

    /** One report for the review screen, with the worker's unsent edits on it; null once it is gone. */
    fun review(reportId: String): Flow<ReviewView?> {
        val rt = runtime ?: return flowOf(null)
        return flow { emitAll(rt.uploads.screen.observe(reportId)) }.flowOn(Dispatchers.IO)
    }

    /** Transcripts waiting for the scouter's check (Rscribe T7.6), soonest due first. Empty before [configure]. */
    fun checks(): Flow<List<CheckSummary>> {
        val rt = runtime ?: return flowOf(emptyList())
        return flow { emitAll(rt.uploads.checkScreen.open()) }.flowOn(Dispatchers.IO)
    }

    /** One Session's transcript check for the "Check transcript" screen; null before [configure]. */
    fun check(sessionId: String): Flow<CheckView?> {
        val rt = runtime ?: return flowOf(null)
        return flow { emitAll(rt.uploads.checkScreen.observe(sessionId)) }.flowOn(Dispatchers.IO)
    }

    /**
     * The scouter's [check] of [sessionId] with the photos they kept into the outbox (T7.6); it goes once
     * online. False when the check no longer waits (sent already, or the server stopped waiting).
     */
    suspend fun submitCheck(sessionId: String, check: TranscriptCheck, keepPhotos: List<String>): Boolean {
        val rt = runtime ?: return false
        return withContext(Dispatchers.IO) {
            runCatching { rt.uploads.checkScreen.submit(sessionId, check, keepPhotos) }
                .onFailure { rt.config.telemetry.error("check_submit_failed", it) }
                .getOrDefault(false)
        }
    }

    /** A revision from the review screen (08 §6.4) into the outbox; never blocks on the network. */
    fun submitReview(revision: Revision) {
        val rt = runtime ?: return
        io.execute {
            runCatching { runBlocking { rt.uploads.screen.submit(revision) } }
                .onFailure { rt.config.telemetry.error("screen_review_failed", it, mapOf("kind" to revision.javaClass.simpleName)) }
        }
    }

    /** A new revision id (ULID): the outbox's Idempotency-Key. */
    fun newRevisionId(): RevisionId = runtime().let { UlidGenerator(it.clock).revision() }

    /** The worker's track around Session [session]'s recording, for the review map (04 §2.3). */
    suspend fun reviewTrail(session: SessionId): List<TrailPoint> {
        val rt = runtime ?: return emptyList()
        return withContext(Dispatchers.IO) { rt.uploads.screen.trail(session) }
    }

    /** A player for one review screen's evidence audio; [PlaybackController.release] it when the screen goes. */
    fun playback(): PlaybackController = AndroidPlaybackController { id -> runtime?.uploads?.sessionAudio?.invoke(id) }

    /** Shift end or service death: the in-service uploader's work goes to WorkManager (off the main thread). */
    internal fun handOff(uploader: InServiceUploader) {
        io.execute { runCatching { runBlocking { uploader.close() } }.onFailure { telemetry.error("upload_handoff_failed", it) } }
    }

    /**
     * Debug and bench builds only (T1.10): the decrypted Sessions and shift logs as a zip. Release code
     * never calls it (R8 drops it there); the app's `DevTools` shares the file. Blocking: not on main.
     */
    fun diagnosticsExport(): DiagnosticsExport = DiagnosticsExport(runtime().store)

    /**
     * Throws away a Session capture already closed (sealed, uploading, uploaded, in review or failed): it goes
     * to the trash, and the server is told (red team): a sealed Session is discarded there with its signed
     * manifest, an older one cancelled. False if it isn't one of those. Off the caller's thread.
     */
    suspend fun trashSession(id: SessionId): Boolean {
        val rt = runtime ?: return false
        return withContext(Dispatchers.IO) {
            runCatching { rt.uploads.trash.trash(id.value) }
                .onFailure { rt.config.telemetry.error("session_trash_failed", it) }
                .getOrDefault(false)
        }
    }

    /**
     * Takes a Session out of the trash (within 24 h). One the server was already told to cancel or discard is
     * kept on this phone only ([RestoreOutcome.KeptOnPhone]: it can't be sent again); any other goes back to
     * the upload queue. Off the caller's thread.
     */
    suspend fun restoreSession(id: SessionId): RestoreOutcome {
        val rt = runtime ?: return RestoreOutcome.Refused("Not ready yet.")
        return withContext(Dispatchers.IO) {
            runCatching { rt.uploads.trash.restore(id.value) }
                .onFailure { rt.config.telemetry.error("session_restore_failed", it) }
                .getOrDefault(RestoreOutcome.Refused("Restoring failed; try again."))
                .also { if (it == RestoreOutcome.Restored) rt.uploads.work.kick(id.value, urgent = false) }
        }
    }

    /** Re-reads the sealed Sessions (off the caller's thread). */
    fun refreshSessions() {
        val rt = runtime ?: return
        io.execute {
            _sessions.value = runCatching { rt.catalog.sealed() }.onFailure { rt.config.telemetry.error("list_sessions_failed", it) }.getOrDefault(emptyList())
        }
    }

    internal fun attach(s: CaptureService) {
        service = s
    }

    internal fun detach(s: CaptureService) {
        if (service === s) service = null
        notificationHidden = false
        if (_shift.value.phase != UiPhase.OFF) {
            _shift.value = ShiftUiState()
            onPhaseChanged(UiPhase.OFF)
        }
    }

    /**
     * The scouter's state reports (Rscribe T7.12): the shift, the open Session, the scouter's choice and the
     * check queue make the facts; a change is sent at once, and a tick every [STATE_TICK_MS] sends the minute's
     * heartbeat or retries. The org's settings are read from the cache first, then asked at each shift start.
     */
    private fun startScouterState(rt: Runtime) {
        val reporter = rt.uploads.scouterState
        val settings = rt.uploads.settings
        fun tick() = runCatching { reporter.tick() }.onFailure { rt.config.telemetry.error("scouter_state_failed", it) }
        stateIo.execute { runCatching { settings.loadCached() } }
        streamScope.launch { settings.state.collect { _settings.value = it } }
        streamScope.launch { reporter.server.collect { _scouterState.value = it } }
        streamScope.launch {
            _shift.map { it.phase != UiPhase.OFF }.distinctUntilChanged().collect { on ->
                if (on) stateIo.execute { runCatching { settings.refresh(force = true) } } else _availability.value = Availability.Free
            }
        }
        streamScope.launch {
            combine(_shift, checks(), _availability) { shift, checks, a ->
                ScouterFacts(
                    onShift = shift.phase != UiPhase.OFF, shiftId = shift.shiftId,
                    sessionId = shift.sessionId.takeIf { shift.phase == UiPhase.RECORDING },
                    checkWaiting = checks.firstOrNull()?.sessionId, availability = a,
                )
            }.distinctUntilChanged().collect { facts -> if (reporter.update(facts)) stateIo.execute { tick() } }
        }
        streamScope.launch { serverChanges.filter { it == RESYNC }.collect { stateIo.execute { tick() } } }
        stateIo.scheduleWithFixedDelay({ tick() }, STATE_TICK_MS, STATE_TICK_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    internal fun publish(model: CaptureModel) {
        val shift = model.shift?.id?.value
        val before = _shift.value.phase
        _shift.value = when (val s = model.state) {
            CaptureState.Off -> ShiftUiState()
            is CaptureState.Recording -> ShiftUiState(UiPhase.RECORDING, shift, s.session.value, s.startedAt.value / 1_000_000, urgent = s.urgentHint)
            is CaptureState.Closing -> ShiftUiState(UiPhase.RECORDING, shift, s.rec.session.value, s.rec.startedAt.value / 1_000_000, urgent = s.rec.urgentHint)
            is CaptureState.Paused -> ShiftUiState(
                UiPhase.PAUSED, shift, pauseReason = s.reason.wire, resumeAtElapsedMs = s.resumeAt?.let { it.value / 1_000_000 },
            )
            is CaptureState.Starting, is CaptureState.Idle, is CaptureState.Finalizing, is CaptureState.Stopping ->
                ShiftUiState(UiPhase.LISTENING, shift)
        }.let { if (it.phase == UiPhase.OFF) it.also { notificationHidden = false } else it.copy(notificationHidden = notificationHidden) }
        if (_shift.value.phase != before) onPhaseChanged(_shift.value.phase)
    }

    /** The tile redraws itself. (The recovery snapshot replaced T2.7's shift marker: the controller writes it.) */
    @Suppress("UNUSED_PARAMETER")
    private fun onPhaseChanged(phase: UiPhase) {
        val app = runtime?.app ?: return
        ShiftTileService.requestUpdate(app)
    }

    private fun identity(app: Application, config: CaptureSdkConfig): CaptureIdentity {
        val pi = app.packageManager.getPackageInfo(app.packageName, 0)
        val versionCode = pi.longVersionCode.toInt()
        return CaptureIdentity(
            tool = config.reportType?.let { rt -> config.tool.copy(reportTypeHint = config.tool.reportTypeHint ?: rt.id) } ?: config.tool,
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
    /** 08 §3.5 sweep (c): a heartbeat older than this with no service means the shift died. */
    const val SWEEP_STALE_MS = 3 * 60_000L
    private const val SWEEP_GATE_WAIT_S = 30L
    /** The scouter state tick: retries and the minute heartbeat (T7.12); a change goes at once. */
    private const val STATE_TICK_MS = 15_000L
    const val MISSING_CONSENT = "consent_notice"
    const val MISSING_NOTIFICATIONS_ENABLED = "notifications_enabled"
}
