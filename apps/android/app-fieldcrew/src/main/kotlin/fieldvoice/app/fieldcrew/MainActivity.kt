package fieldvoice.app.fieldcrew

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import kotlinx.coroutines.flow.flowOf
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveable
import fieldvoice.capture.sdk.review.QueueSnapshot
import fieldvoice.capture.sdk.review.QueueStage
import fieldvoice.ui.map.LocalMapStyleUrl
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.content.ContextCompat
import fieldvoice.sync.photos.PhotoKind
import fieldvoice.sync.photos.PhotoSend
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import fieldvoice.capture.sdk.feedback.VoiceSource
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Spellcheck
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material3.MaterialTheme
import fieldvoice.ui.components.NavCard
import dagger.hilt.android.AndroidEntryPoint
import fieldvoice.app.fieldcrew.auth.SignInPrompt
import fieldvoice.app.fieldcrew.auth.AuthGraph
import fieldvoice.app.fieldcrew.update.UpdateCard
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.app.fieldcrew.devtools.DevTools
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.StartResult
import fieldvoice.sync.check.AndroidCheckNotifier
import fieldvoice.core.security.GateState
import fieldvoice.capture.sdk.onboarding.Onboarding
import fieldvoice.capture.sdk.onboarding.OnboardingPlan
import fieldvoice.capture.sdk.onboarding.OnboardingStep
import fieldvoice.ui.ShiftHome
import fieldvoice.ui.review.ConflictLabels
import fieldvoice.ui.ShiftHomeLabels
import fieldvoice.ui.onboarding.ConsentNoticeText
import fieldvoice.ui.onboarding.OnboardingAction
import fieldvoice.ui.security.SecureScreen
import fieldvoice.ui.review.AssetChoice
import fieldvoice.ui.review.AssetChoices
import fieldvoice.ui.review.AssetFinder
import fieldvoice.ui.review.LocalAssetFinder
import fieldvoice.ui.review.LocalCatalogue
import kotlinx.coroutines.flow.MutableStateFlow
import fieldvoice.ui.onboarding.OnboardingScreen

/**
 * Onboarding (T2.8) until the required steps are done, then the shift screen. Onboarding shows the
 * consent and location notice, then the 08 §8.2 permission order; it reopens by itself whenever a
 * required step is missing again (a revoked permission, a new notice version), which is also where
 * the trampoline sends a tile/widget/notification start that preflight blocked.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    /** Bumped on resume and after each onboarding action: re-read the platform state. */
    private val refresh = mutableIntStateOf(0)

    /** The step whose system prompt came back denied: offer App settings instead. */
    private val denied = mutableStateOf<OnboardingStep?>(null)

    /** The worker's high-contrast setting (kept in [uiPrefs]). */
    private val highContrast = mutableStateOf(false)

    private fun uiPrefs() = getSharedPreferences(UI_PREFS, MODE_PRIVATE)

    /** A dev-tools command (debug/bench only, T1.10), run once the Activity is visible. */
    private var devIntent: Intent? = null

    /** A tapped "transcript ready" notification (T7.6): the Session whose check to open. */
    private val openCheck = mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        devIntent = intent
        intent.getStringExtra(AndroidCheckNotifier.EXTRA_CHECK)?.let { openCheck.value = it }
    }

    override fun onResume() {
        super.onResume()
        refresh.intValue++
        CaptureSdk.refreshSessions()
        devIntent?.let { DevTools.handle(this, it) }
        devIntent = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Content screen: no screenshots, recording or Recents thumbnail (SEC-12, T2.10).
        SecureScreen.apply(this)
        devIntent = intent
        if (savedInstanceState == null) intent.getStringExtra(AndroidCheckNotifier.EXTRA_CHECK)?.let { openCheck.value = it }
        highContrast.value = uiPrefs().getBoolean(PREF_HIGH_CONTRAST, false)
        // T7.9: with no offline voice the phone's lines are shown instead of said, while the app is on screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CaptureSdk.unspokenLines.collect { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
            }
        }
        enableEdgeToEdge()
        setContent {
            // 04 §2.1: high contrast for sunlight when the worker turns it on (home screen); otherwise
            // the system's dark mode picks light or dark.
            val contrast = when {
                highContrast.value -> FieldVoiceContrast.HIGH
                isSystemInDarkTheme() -> FieldVoiceContrast.DARK
                else -> FieldVoiceContrast.LIGHT
            }
            // The damage assessment's catalogue (T8.2): null, and no assessment offered, until it has synced once.
            val catalogue by remember { CaptureSdk.catalogue?.current ?: MutableStateFlow(null) }.collectAsState()
            // T8.3: the review maps draw the offline basemap once it is on the phone; the configured URL until then.
            val offlineMap by remember { CaptureSdk.offlineMap?.current ?: MutableStateFlow(null) }.collectAsState()
            val mapStyle = remember(offlineMap, contrast) { offlineMap?.basemapStyle(dark = contrast == FieldVoiceContrast.DARK) }
            FieldVoiceTheme(contrast) {
                CompositionLocalProvider(
                    LocalMapStyleUrl provides (mapStyle ?: BuildConfig.MAP_STYLE_URL.ifEmpty { null }),
                    LocalAssetFinder provides ASSET_FINDER,
                    LocalCatalogue provides catalogue,
                ) {
                    Scaffold { padding -> Root(Modifier.fillMaxSize().padding(padding)) }
                }
            }
        }
    }

    @Composable
    private fun Root(modifier: Modifier) {
        val plan = remember(refresh.intValue) { CaptureSdk.onboarding(this) }
        val step = plan.current
        LaunchedEffect(step) {
            // Ran to the end once: from now on only a required step reopens onboarding.
            if (step == null && !plan.inputs.finished) CaptureSdk.onboardingStore.finished = true
        }
        if (step == null) {
            // T4.6: the queue and review screens; home otherwise.
            var routeKey by rememberSaveable { mutableStateOf(Route.encode(Route.Home)) }
            val go: (Route) -> Unit = { routeKey = Route.encode(it) }
            val tapped = openCheck.value
            LaunchedEffect(tapped) {
                if (tapped != null) {
                    go(Route.Check(tapped))
                    openCheck.value = null
                }
            }
            when (val route = Route.decode(routeKey)) {
                // T5.6: the report list, transcript, playback and map are behind the read gate.
                Route.Queue -> ContentGate(refresh.intValue, onBack = { go(Route.Home) }, modifier) { QueueRoute(go, it) }
                is Route.Review -> ContentGate(refresh.intValue, onBack = { go(Route.Home) }, modifier) { ReviewRoute(route, go, it) }
                // T7.6: a transcript is a recording's content, behind the read gate like the review.
                is Route.Check -> ContentGate(refresh.intValue, onBack = { go(Route.Home) }, modifier) { CheckRoute(route, go, it) }
                // The shift and its buttons first, then the way to the reports (T4.6).
                // T6.21: not behind the read gate, so a worker locked out by a fault can still report it.
                Route.Support -> SupportRoute(go, modifier)
                // T6.12: faults are org-wide work data, not the worker's recordings: outside the read gate.
                Route.Faults -> FaultsRoute(go, modifier)
                // T6.18: the org's how-to guides, reference documents rather than recordings: outside the read gate.
                Route.Guides -> GuidesRoute(go, modifier)
                // T6.35: the pre-job briefing is org work data too: outside the read gate.
                Route.Briefing -> BriefingRoute(go, modifier)
                // T7.17: dispatch messages are org work data too: outside the read gate.
                Route.Messages -> MessagesRoute(go, modifier)
                // T8.3: the territory map shows faults and the crew's zone, org work data: outside the read gate.
                Route.Map -> MapRoute(go, modifier)
                Route.Home -> Home(
                    modifier, onReports = { go(Route.Queue) }, onCheck = { go(Route.Check(it)) }, onSupport = { go(Route.Support) },
                    onFaults = { go(Route.Faults) }, onGuides = { go(Route.Guides) }, onBriefing = { go(Route.Briefing) },
                    onMessages = { go(Route.Messages) }, onMap = { go(Route.Map) },
                )
            }
        } else {
            Onboard(plan, step, modifier)
        }
    }

    @Composable
    private fun Onboard(plan: OnboardingPlan, step: OnboardingStep, modifier: Modifier) {
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val after = CaptureSdk.onboarding(this)
            denied.value = step.takeIf { after.state(step) == plan.state(step) }
            refresh.intValue++
        }
        val store = CaptureSdk.onboardingStore
        OnboardingScreen(
            plan = plan,
            step = step,
            notice = ConsentNoticeText(
                title = stringResource(R.string.consent_notice_title),
                paragraphs = NOTICE_PARAGRAPHS.map { stringResource(it) },
                agree = stringResource(R.string.consent_notice_agree),
            ),
            battery = remember(refresh.intValue) { Onboarding.batteryItems(this) },
            denied = denied.value == step,
            onAction = { action ->
                when (action) {
                    OnboardingAction.AcceptNotice -> CaptureSdk.acceptConsentNotice()
                    is OnboardingAction.Request -> {
                        val perms = Onboarding.permissions(action.step)
                        when {
                            perms.isNotEmpty() -> ask.launch(perms.toTypedArray())
                            action.step == OnboardingStep.NOTIFICATIONS -> open(Onboarding.notificationSettings(this))
                            action.step == OnboardingStep.LIVE_UPDATES -> Onboarding.liveUpdateSettings(this)?.let(::open)
                            action.step == OnboardingStep.QS_TILE -> Onboarding.requestAddTile(this) {
                                store.tileOffered = true
                                refresh.intValue++
                            }
                            else -> Unit
                        }
                    }
                    is OnboardingAction.OpenSettings -> open(
                        if (action.step == OnboardingStep.NOTIFICATIONS) Onboarding.notificationSettings(this) else Onboarding.appDetails(this),
                    )
                    is OnboardingAction.Skip -> store.skip(action.step)
                    is OnboardingAction.OpenBatteryItem -> open(Onboarding.intentFor(this, action.item) ?: Onboarding.appDetails(this))
                    OnboardingAction.ConfirmBatteryChecklist -> store.batteryConfirmed = true
                }
                refresh.intValue++
            },
            modifier = modifier,
        )
    }

    private companion object {
        const val TAG = "FieldCrew"
        const val UI_PREFS = "field_crew_ui"
        const val PREF_HIGH_CONTRAST = "high_contrast"

        /** Queue stages of a recording not yet with the server. */
        val WAITING = setOf(QueueStage.RECORDED, QueueStage.UPLOADING, QueueStage.FAILED)

        /** The notice, in order; versioned by R.string.consent_notice_version. */
        val NOTICE_PARAGRAPHS = listOf(
            R.string.consent_notice_p1, R.string.consent_notice_p2, R.string.consent_notice_p3,
            R.string.consent_notice_p4, R.string.consent_notice_p5, R.string.consent_notice_p6,
        )
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            startActivity(Onboarding.appDetails(this))
        }
    }

    /** The way into the queue (04 §2.4), with [n] waiting for review. */
    @Composable
    private fun ReportsCard(n: Int, onClick: () -> Unit) {
        NavCard(
            title = stringResource(R.string.reports),
            subtitle = if (n > 0) pluralStringResource(R.plurals.home_reports_to_review, n, n) else stringResource(R.string.home_reports_none),
            icon = Icons.AutoMirrored.Outlined.Assignment,
            badge = n,
            onClick = onClick,
        )
    }

    /** Dispatch messages (Rscribe T7.17), with [n] not yet acknowledged. */
    @Composable
    private fun MessagesCard(n: Int, onClick: () -> Unit) {
        NavCard(
            title = stringResource(R.string.messages_title),
            subtitle = if (n > 0) pluralStringResource(R.plurals.home_messages_unread, n, n) else stringResource(R.string.home_messages_sub),
            icon = Icons.Outlined.Forum,
            badge = n,
            onClick = onClick,
        )
    }

    /** Transcripts waiting for the scouter's check (Rscribe T7.6). */
    @Composable
    private fun ChecksCard(n: Int, driving: Boolean, onClick: () -> Unit) {
        NavCard(
            title = pluralStringResource(R.plurals.home_checks, n, n),
            subtitle = stringResource(if (driving) R.string.home_checks_sub_parked else R.string.home_checks_sub),
            icon = Icons.Outlined.Spellcheck,
            badge = n,
            onClick = onClick,
        )
    }

    /**
     * T7.7: a photo taken during recording [sid]. Sealed and queued first, so it is never lost; it is sent
     * once the server has the Session, and the scouter picks which to keep when checking the transcript.
     */
    private suspend fun saveRecordingPhoto(sid: String, shot: TakenPhoto) {
        val saved = CaptureSdk.savePhoto(this, null, PhotoKind.DURING, shot.jpeg, shot.takenAtUtcMs, sessionId = sid)
        val message = when (saved) {
            is CaptureSdk.PhotoSaved.Queued -> when (CaptureSdk.sendPhoto(saved.id)) {
                PhotoSend.Sent -> R.string.record_photo_sent
                is PhotoSend.Refused -> R.string.photo_refused
                is PhotoSend.Retry, PhotoSend.WaitForSignIn -> R.string.record_photo_saved
            }
            CaptureSdk.PhotoSaved.NoLocation -> R.string.photo_no_location
            else -> R.string.photo_failed
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    @Composable
    private fun Home(modifier: Modifier, onReports: () -> Unit, onCheck: (String) -> Unit, onSupport: () -> Unit, onFaults: () -> Unit, onGuides: () -> Unit, onBriefing: () -> Unit, onMessages: () -> Unit, onMap: () -> Unit) {
        val shift by CaptureSdk.shift.collectAsState()
        val sessions by CaptureSdk.sessions.collectAsState()
        val preflight = remember(refresh.intValue) { CaptureSdk.preflight(this) }
        var wifiOnly by remember { mutableStateOf(CaptureSdk.wifiOnlyUploads) }
        val conflicts by remember { CaptureSdk.revisionConflicts() }.collectAsState(emptyList())
        val queue by remember { CaptureSdk.reviewQueue() }.collectAsState(QueueSnapshot(emptyList(), null))
        val checks by remember { CaptureSdk.checks() }.collectAsState(emptyList())
        val driving by CaptureSdk.driving.collectAsState()
        val unreadMessages by remember { CaptureSdk.messages?.unread() ?: flowOf(0) }.collectAsState(0)
        // T7.9: which voice says the phone's lines. Checked until one is found (a voice installed while the app
        // was away shows on return); NONE warns in the settings.
        val voice by CaptureSdk.speechVoice.collectAsState()
        // T8.11: a newer build on the appliance (asked at most every 12 h; offline keeps what it knew).
        val updates = remember(refresh.intValue) { AuthGraph.get(this)?.updates }
        LaunchedEffect(updates) { runCatching { updates?.check() } }
        LaunchedEffect(refresh.intValue) {
            if (voice != VoiceSource.SYSTEM && voice != VoiceSource.BUNDLED) runCatching { CaptureSdk.checkSpeechVoice() }
        }
        // The conflict cards show report fields: only while the read gate is open (T5.6).
        val gate by rememberGateState(refresh.intValue)
        // Uploaded recordings are in Reports; home lists only those still on their way (or not yet known
        // to the queue).
        val stages = queue.items.associate { it.sessionId to it.stage }
        val waiting = sessions.filter { s -> stages[s.id]?.let { it in WAITING } ?: true }
        val scope = rememberCoroutineScope()
        // T7.7: the recording the camera is open for, and the one waiting on the camera permission.
        var photoFor by remember { mutableStateOf<String?>(null) }
        var askingPhoto by remember { mutableStateOf<String?>(null) }
        val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) photoFor = askingPhoto
            else Toast.makeText(this, R.string.photo_camera_denied, Toast.LENGTH_LONG).show()
            askingPhoto = null
        }
        val openCamera: (String) -> Unit = { sid ->
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                photoFor = sid
            } else {
                askingPhoto = sid
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        }
        // Rscribe T8.5: "take photo" said in a report opens the camera for it, as the photo button does.
        LaunchedEffect(Unit) { CaptureSdk.cameraRequests.collect { sid -> if (photoFor == null) openCamera(sid) } }
        photoFor?.let { sid ->
            // While the camera is open the scouter isn't speaking: hold the silence stop (up to 2 min).
            DisposableEffect(sid) {
                CaptureSdk.cameraOpen(true)
                onDispose { CaptureSdk.cameraOpen(false) }
            }
            PhotoCapture(
                title = stringResource(R.string.record_photo_title),
                hint = stringResource(R.string.record_photo_hint),
                onUse = { shot ->
                    photoFor = null
                    scope.launch { saveRecordingPhoto(sid, shot) }
                },
                onCancel = { photoFor = null },
                modifier = modifier,
            )
            return
        }
        ShiftHome(
            state = shift,
            sessions = waiting,
            preflight = preflight,
            labels = ShiftHomeLabels(
                off = stringResource(R.string.shift_off),
                listening = stringResource(R.string.shift_on),
                recording = stringResource(R.string.recording),
                paused = stringResource(R.string.paused),
                startShift = stringResource(R.string.start_shift),
                stopShift = stringResource(R.string.stop_shift),
                record = stringResource(R.string.record),
                stopRecording = stringResource(R.string.stop_recording),
                grantPermissions = stringResource(R.string.grant_permissions),
                missingPrefix = stringResource(R.string.missing_permissions),
                locationWarning = stringResource(R.string.location_warning),
                sessionsTitle = stringResource(R.string.sessions_title),
                noSessions = stringResource(R.string.no_sessions),
                notificationHidden = stringResource(R.string.notification_hidden),
                pause = stringResource(R.string.pause_15),
                resume = stringResource(R.string.resume),
                pausedBecause = mapOf(
                    "phone_call" to stringResource(R.string.paused_call),
                    "mic_in_use" to stringResource(R.string.paused_mic_in_use),
                    "mic_blocked" to stringResource(R.string.paused_mic_blocked),
                    "audio_fault" to stringResource(R.string.paused_fault),
                    "storage_full" to stringResource(R.string.paused_storage),
                    "low_battery" to stringResource(R.string.paused_battery),
                    "thermal" to stringResource(R.string.paused_thermal),
                ),
                hazard = stringResource(R.string.hazard),
                markUrgent = stringResource(R.string.mark_urgent),
                urgent = stringResource(R.string.urgent_recording),
                wifiOnly = stringResource(R.string.wifi_only),
                startedBy = mapOf(
                    "app_button" to stringResource(R.string.started_app_button),
                    "notification" to stringResource(R.string.started_notification),
                    "widget" to stringResource(R.string.started_widget),
                    "tile" to stringResource(R.string.started_tile),
                    "media_button" to stringResource(R.string.started_media_button),
                    "wake_word" to stringResource(R.string.started_wake_word),
                    "voice_command" to stringResource(R.string.started_voice_command),
                ),
                startedOther = stringResource(R.string.started_other),
                endedBy = mapOf(
                    "end_phrase" to stringResource(R.string.ended_end_phrase),
                    "silence_timeout" to stringResource(R.string.ended_silence_timeout),
                    "max_duration" to stringResource(R.string.ended_max_duration),
                    "button" to stringResource(R.string.ended_button),
                    "cancelled" to stringResource(R.string.ended_cancelled),
                    "phone_call" to stringResource(R.string.ended_phone_call),
                    "mic_lost" to stringResource(R.string.ended_mic_lost),
                    "storage" to stringResource(R.string.ended_storage),
                    "battery" to stringResource(R.string.ended_battery),
                    "thermal" to stringResource(R.string.ended_thermal),
                    "pause" to stringResource(R.string.ended_pause),
                    "shift_stop" to stringResource(R.string.ended_shift_stop),
                    "process_death" to stringResource(R.string.ended_process_death),
                ),
                duration = { s -> if (s >= 60) getString(R.string.duration_min_sec, s / 60, s % 60) else getString(R.string.duration_sec, s) },
                urgentSession = stringResource(R.string.session_urgent),
                permissionNames = mapOf(
                    Manifest.permission.RECORD_AUDIO to stringResource(R.string.permission_microphone),
                    Manifest.permission.POST_NOTIFICATIONS to stringResource(R.string.permission_notifications),
                    CaptureSdk.MISSING_NOTIFICATIONS_ENABLED to stringResource(R.string.permission_notifications),
                    Manifest.permission.ACCESS_FINE_LOCATION to stringResource(R.string.permission_location),
                    Manifest.permission.ACCESS_COARSE_LOCATION to stringResource(R.string.permission_location),
                    Manifest.permission.BLUETOOTH_CONNECT to stringResource(R.string.permission_nearby),
                    Manifest.permission.ACTIVITY_RECOGNITION to stringResource(R.string.permission_activity),
                    CaptureSdk.MISSING_CONSENT to stringResource(R.string.permission_notice),
                ),
                permissionOther = stringResource(R.string.permission_other),
                stopShiftTitle = stringResource(R.string.stop_shift_title),
                stopShiftBody = stringResource(R.string.stop_shift_body),
                keepListening = stringResource(R.string.keep_listening),
                highContrast = stringResource(R.string.high_contrast),
                appTitle = stringResource(R.string.app_name),
                detailOff = stringResource(R.string.home_detail_off),
                detailListening = stringResource(R.string.home_detail_listening),
                detailRecording = stringResource(R.string.home_detail_recording),
                detailPaused = stringResource(R.string.home_detail_paused),
                conflictsTitle = stringResource(R.string.home_conflicts_title),
                actionNeeded = stringResource(R.string.home_action_needed),
                sessionsNote = stringResource(R.string.home_sessions_note),
                navigateTitle = stringResource(R.string.home_navigate),
                settingsTitle = stringResource(R.string.home_settings),
                voiceWarning = stringResource(R.string.home_no_voice),
                photo = stringResource(R.string.record_photo),
            ),
            urgentSessions = queue.items.filter { it.urgent }.mapTo(HashSet()) { it.sessionId },
            elapsedRealtimeMs = SystemClock::elapsedRealtime,
            // A blocked preflight reopens onboarding on the next refresh.
            onGrantPermissions = { refresh.intValue++ },
            onStartShift = {
                when (val r = CaptureSdk.startShift(this)) {
                    StartResult.Started -> Unit
                    is StartResult.Blocked -> refresh.intValue++
                    is StartResult.Failed -> {
                        // The exception's text is for the log, not the worker.
                        CaptureSdk.telemetry.error("start_shift_failed", r.error)
                        Toast.makeText(this, R.string.start_failed, Toast.LENGTH_LONG).show()
                    }
                }
            },
            onRecord = { CaptureSdk.recordNow() },
            onStopRecording = { CaptureSdk.stopRecording() },
            onStopShift = { CaptureSdk.stopShift() },
            onPause = { CaptureSdk.pause() },
            onResume = { CaptureSdk.resume() },
            onHazard = { CaptureSdk.hazard() },
            onPhoto = { shift.sessionId?.let(openCamera) },
            wifiOnly = wifiOnly,
            onWifiOnly = { wifiOnly = it; CaptureSdk.wifiOnlyUploads = it },
            conflicts = if (gate == GateState.Open) conflicts else emptyList(),
            conflictLabels = ConflictLabels(
                title = stringResource(R.string.conflict_title),
                yours = stringResource(R.string.conflict_yours),
                theirs = stringResource(R.string.conflict_theirs),
                keepMine = stringResource(R.string.conflict_keep_mine),
                useTheirs = stringResource(R.string.conflict_use_theirs),
                none = stringResource(R.string.conflict_none),
                keys = mapOf(
                    "/review_state" to stringResource(R.string.conflict_key_status),
                    "/type" to stringResource(R.string.conflict_key_type),
                    "/severity" to stringResource(R.string.conflict_key_severity),
                    "/title" to stringResource(R.string.conflict_key_title),
                    "/location" to stringResource(R.string.conflict_key_location),
                ),
                kinds = mapOf(
                    "confirm" to stringResource(R.string.conflict_kind_confirm),
                    "escalate" to stringResource(R.string.conflict_kind_escalate),
                    "discard" to stringResource(R.string.conflict_kind_discard),
                ),
            ),
            onKeepMine = { CaptureSdk.resolveConflict(it, keepMine = true) },
            onTakeTheirs = { CaptureSdk.resolveConflict(it, keepMine = false) },
            afterActions = {
                ScouterStatusCard() // T7.12: during a shift only
                updates?.let { UpdateCard(it, onShift = shift.phase != UiPhase.OFF) }
                // T7.6: the soonest due first; a count only, so it can show outside the read gate.
                checks.firstOrNull()?.let { first -> ChecksCard(checks.size, driving) { onCheck(first.sessionId) } }
                ReportsCard(queue.needsReview.size, onReports)
                MessagesCard(unreadMessages, onMessages) // T7.17: a count only, outside the read gate
                NavCard(
                    title = stringResource(R.string.briefing_title),
                    subtitle = stringResource(R.string.home_briefing_sub),
                    icon = Icons.Outlined.Campaign,
                    onClick = onBriefing,
                )
                NavCard(
                    title = stringResource(R.string.faults_open),
                    subtitle = stringResource(R.string.home_faults_sub),
                    icon = Icons.Outlined.Radar,
                    onClick = onFaults,
                )
                NavCard(
                    title = stringResource(fieldvoice.ui.components.R.string.map_title),
                    subtitle = stringResource(R.string.home_map_sub),
                    icon = Icons.Outlined.Map,
                    onClick = onMap,
                )
                NavCard(
                    title = stringResource(R.string.guides_title),
                    subtitle = stringResource(R.string.home_guides_sub),
                    icon = Icons.AutoMirrored.Outlined.MenuBook,
                    onClick = onGuides,
                )
                SignInPrompt(refreshKey = refresh.intValue) // T2.5: until signed in and registered
                NavCard(
                    title = stringResource(R.string.support_open),
                    subtitle = stringResource(R.string.home_support_sub),
                    icon = Icons.Outlined.SupportAgent,
                    iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = onSupport,
                )
            },
            highContrast = highContrast.value,
            noVoice = voice == VoiceSource.NONE,
            onHighContrast = { on ->
                highContrast.value = on
                uiPrefs().edit().putBoolean(PREF_HIGH_CONTRAST, on).apply()
            },
            footer = { DevTools.HomeTools() }, // debug and bench builds only (T1.10); nothing in release
            modifier = modifier,
        )
    }
}

/** The review screen's asset picker reads the register through the SDK (Rscribe T8.1). */
private val ASSET_FINDER = AssetFinder { lat, lon, preferType ->
    val near = CaptureSdk.assets?.nearby(lat, lon, preferType)
    AssetChoices(
        near?.assets.orEmpty().map { AssetChoice(it.externalId, it.assetType, it.name, it.distanceM) },
        near?.attributions.orEmpty(),
        fresh = near?.fresh ?: false,
    )
}
