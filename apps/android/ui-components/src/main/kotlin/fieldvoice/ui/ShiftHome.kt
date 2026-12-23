package fieldvoice.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.PriorityHigh
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.Preflight
import fieldvoice.capture.sdk.SessionSummary
import fieldvoice.capture.sdk.ShiftUiState
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.core.model.review.RevisionConflict
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.CountBadge
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldGroup
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.GroupDivider
import fieldvoice.ui.components.SectionHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.components.SwitchRow
import fieldvoice.ui.review.ConflictLabels
import fieldvoice.ui.review.RevisionConflictCard
import fieldvoice.ui.theme.MonoSmall
import fieldvoice.ui.theme.MonoTimer
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/** Labels come from the app (strings.xml), so the SDK carries no UI copy. */
data class ShiftHomeLabels(
    val off: String, val listening: String, val recording: String, val paused: String,
    val startShift: String, val stopShift: String, val record: String, val stopRecording: String,
    val grantPermissions: String, val missingPrefix: String, val locationWarning: String,
    val sessionsTitle: String, val noSessions: String,
    /** Banner when the shift notification was swiped away twice (F6, 08 §2.5 E13). */
    val notificationHidden: String = "",
    /** T3.5: pause for 15 minutes / resume, and why a pause happened (keyed by `ShiftUiState.pauseReason`). */
    val pause: String = "",
    val resume: String = "",
    val pausedBecause: Map<String, String> = emptyMap(),
    /**
     * T3.6: Hazard starts an urgent report; Mark urgent turns the one recording urgent; [urgent] says it is;
     * [wifiOnly] labels the upload switch. Empty hides each.
     */
    val hazard: String = "",
    val markUrgent: String = "",
    val urgent: String = "",
    val wifiOnly: String = "",
    /** Rscribe T7.7: take a photo for the report being recorded. Empty hides it. */
    val photo: String = "",
    /**
     * A recording's row in words: how it started (keyed by `SessionSummary.trigger`, [startedOther] for
     * any other) and how it ended (keyed by `endReason`; none shown for an unknown one), its length from
     * whole seconds, and [urgentSession] on an urgent one.
     */
    val startedBy: Map<String, String> = emptyMap(),
    val startedOther: String = "",
    val endedBy: Map<String, String> = emptyMap(),
    val duration: (seconds: Long) -> String = { "%d:%02d".format(it / 60, it % 60) },
    val urgentSession: String = "",
    /**
     * What blocks a shift, in words, keyed by `Preflight.missing` (Android permission names and the SDK's
     * `consent_notice` / `notifications_enabled`); anything else reads [permissionOther].
     */
    val permissionNames: Map<String, String> = emptyMap(),
    val permissionOther: String = "",
    /** Stop shift asks first (a gloved mis-tap ends listening). Empty [stopShiftTitle] stops at once. */
    val stopShiftTitle: String = "",
    val stopShiftBody: String = "",
    val keepListening: String = "",
    /** The high-contrast setting (04 §2.1, for bright sunlight). Empty hides it. */
    val highContrast: String = "",
    /**
     * The Field Crew design's frame. [appTitle] heads the screen beside the shift's state badge (empty:
     * the state is the heading); the detail lines sit under it in the shift card, by phase (a pause shows
     * its reason instead of [detailPaused] when [pausedBecause] has one). The section titles and
     * [sessionsNote] are hidden when empty.
     */
    val appTitle: String = "",
    val detailOff: String = "",
    val detailListening: String = "",
    val detailRecording: String = "",
    val detailPaused: String = "",
    val conflictsTitle: String = "",
    val actionNeeded: String = "",
    val sessionsNote: String = "",
    val navigateTitle: String = "",
    val settingsTitle: String = "",
    /**
     * Rscribe T7.9: shown in the settings when the phone has no offline voice (the SDK's
     * `speechVoice` is NONE), so spoken prompts arrive as tones and on-screen text. Empty hides it.
     */
    val voiceWarning: String = "",
)

/** The words the home screen shows for the SDK's values; pure, so they can be tested on their own. */
object ShiftHomeText {
    /** "You pressed Record · You stopped it": never the wire names (`app_button`, `user_stop`…). */
    fun howItWent(s: SessionSummary, labels: ShiftHomeLabels): String =
        listOfNotNull((labels.startedBy[s.trigger] ?: labels.startedOther).ifEmpty { null }, labels.endedBy[s.endReason])
            .joinToString(" · ")

    /** "Microphone, Notifications": each missing item once (fine and coarse location are one "Location"). */
    fun missing(missing: List<String>, labels: ShiftHomeLabels): String =
        missing.map { labels.permissionNames[it] ?: labels.permissionOther }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
}

/**
 * T1.7 home screen (08 §1.9 `ShiftHome`), laid out as the Field Crew design's Home: the app's name
 * with the shift's state badge; the shift card with its timer and buttons (Start shift / Record,
 * Hazard / Stop recording, Mark urgent / Pause / Stop shift); what blocks or weakens the shift; review
 * conflicts; the recordings the app passes in [sessions] (those still waiting to send); then
 * [afterActions] (the app's way to its reports, faults and support), the settings and [footer].
 * Touch targets ≥ 72 dp primary, 56 dp secondary (08 §1.10), larger than the design's 48 for gloves.
 * [elapsedRealtimeMs] supplies `SystemClock.elapsedRealtime()` for the recording timer.
 */
@Composable
fun ShiftHome(
    state: ShiftUiState,
    sessions: List<SessionSummary>,
    preflight: Preflight,
    labels: ShiftHomeLabels,
    elapsedRealtimeMs: () -> Long,
    onGrantPermissions: () -> Unit,
    onStartShift: () -> Unit,
    onRecord: () -> Unit,
    onStopRecording: () -> Unit,
    onStopShift: () -> Unit,
    modifier: Modifier = Modifier,
    onPause: () -> Unit = {},
    onResume: () -> Unit = {},
    onHazard: () -> Unit = {},
    /** Rscribe T7.7: the camera, for a photo that goes with the report being recorded. */
    onPhoto: () -> Unit = {},
    wifiOnly: Boolean = false,
    onWifiOnly: (Boolean) -> Unit = {},
    /** T4.5: review revisions the server's changes stopped; the worker picks a side. Hidden without labels. */
    conflicts: List<RevisionConflict> = emptyList(),
    conflictLabels: ConflictLabels? = null,
    onKeepMine: (revisionId: String) -> Unit = {},
    onTakeTheirs: (revisionId: String) -> Unit = {},
    /** Sessions marked urgent (the queue knows; a [SessionSummary] doesn't). */
    urgentSessions: Set<String> = emptySet(),
    /** Under "Navigate": the app's way to its reports, faults, sign-in and support. */
    afterActions: @Composable ColumnScope.() -> Unit = {},
    /** At the bottom, after the settings (debug tools). */
    footer: @Composable ColumnScope.() -> Unit = {},
    highContrast: Boolean = false,
    onHighContrast: (Boolean) -> Unit = {},
    /** T7.9: no offline voice; [ShiftHomeLabels.voiceWarning] shows in the settings. */
    noVoice: Boolean = false,
) {
    var confirmStop by remember { mutableStateOf(false) }
    val askStop = { if (labels.stopShiftTitle.isEmpty()) onStopShift() else confirmStop = true }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = FieldSpacing.page, vertical = FieldSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.section),
    ) {
        Header(state, labels)
        ShiftCard(state, preflight, labels, elapsedRealtimeMs, onGrantPermissions, onStartShift, onRecord, onStopRecording, askStop, onPause, onResume, onHazard, onPhoto)
        Warnings(state, preflight, labels, onGrantPermissions)
        if (conflictLabels != null && conflicts.isNotEmpty()) {
            Section {
                if (labels.conflictsTitle.isNotEmpty()) {
                    SectionHeader(labels.conflictsTitle) {
                        if (labels.actionNeeded.isNotEmpty()) {
                            Text(labels.actionNeeded, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                        }
                    }
                }
                conflicts.forEach { c ->
                    key(c.revisionId) {
                        RevisionConflictCard(c, conflictLabels, onKeepMine = { onKeepMine(c.revisionId) }, onTakeTheirs = { onTakeTheirs(c.revisionId) })
                    }
                }
            }
        }
        Section {
            SectionHeader(labels.sessionsTitle) { if (sessions.isNotEmpty()) CountBadge(sessions.size) }
            if (labels.sessionsNote.isNotEmpty()) {
                Text(labels.sessionsNote, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (sessions.isEmpty()) {
                Text(labels.noSessions, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            sessions.forEach { key(it.id) { SessionRow(it, labels, urgent = it.id in urgentSessions) } }
        }
        Section {
            if (labels.navigateTitle.isNotEmpty()) SectionHeader(labels.navigateTitle)
            afterActions()
        }
        val voiceWarning = noVoice && labels.voiceWarning.isNotEmpty()
        if (labels.wifiOnly.isNotEmpty() || labels.highContrast.isNotEmpty() || voiceWarning) {
            Section {
                if (labels.settingsTitle.isNotEmpty()) SectionHeader(labels.settingsTitle)
                if (voiceWarning) {
                    FieldBanner(
                        labels.voiceWarning, icon = Icons.AutoMirrored.Outlined.VolumeOff, tone = BannerTone.Attention,
                        modifier = Modifier.testTag(ShiftHomeTags.VOICE_WARNING),
                    )
                }
                if (labels.wifiOnly.isNotEmpty() || labels.highContrast.isNotEmpty()) FieldGroup {
                    if (labels.wifiOnly.isNotEmpty()) SwitchRow(labels.wifiOnly, wifiOnly, onWifiOnly)
                    if (labels.wifiOnly.isNotEmpty() && labels.highContrast.isNotEmpty()) GroupDivider()
                    if (labels.highContrast.isNotEmpty()) {
                        SwitchRow(labels.highContrast, highContrast, onHighContrast, Modifier.testTag(ShiftHomeTags.HIGH_CONTRAST))
                    }
                }
            }
        }
        footer()
    }
    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(labels.stopShiftTitle) },
            text = { Text(labels.stopShiftBody, style = MaterialTheme.typography.bodyLarge) },
            confirmButton = {
                TextButton(
                    { confirmStop = false; onStopShift() },
                    Modifier.heightIn(min = 56.dp).testTag(ShiftHomeTags.STOP_SHIFT_CONFIRM),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(labels.stopShift) }
            },
            dismissButton = {
                Button({ confirmStop = false }, Modifier.heightIn(min = 56.dp)) { Text(labels.keepListening) }
            },
        )
    }
}

@Composable
private fun Section(content: @Composable ColumnScope.() -> Unit) =
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm), content = content)

/** The phase as a word, for the badge (and the heading when the app gives no title). */
private fun phaseLabel(phase: UiPhase, labels: ShiftHomeLabels) = when (phase) {
    UiPhase.OFF -> labels.off
    UiPhase.LISTENING -> labels.listening
    UiPhase.PAUSED -> labels.paused
    UiPhase.RECORDING -> labels.recording
}

@Composable
private fun Header(state: ShiftUiState, labels: ShiftHomeLabels) {
    val phase = phaseLabel(state.phase, labels)
    val tone = when (state.phase) {
        UiPhase.OFF -> BadgeTone.Neutral
        UiPhase.LISTENING -> BadgeTone.Success
        UiPhase.PAUSED -> BadgeTone.Attention
        UiPhase.RECORDING -> BadgeTone.Error
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            labels.appTitle.ifEmpty { phase }, style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (labels.appTitle.isNotEmpty()) StatusBadge(phase, tone)
    }
}

/** The shift card: what the shift is doing, the recording timer, and the buttons for this phase. */
@Composable
private fun ShiftCard(
    state: ShiftUiState,
    preflight: Preflight,
    labels: ShiftHomeLabels,
    elapsedRealtimeMs: () -> Long,
    onGrantPermissions: () -> Unit,
    onStartShift: () -> Unit,
    onRecord: () -> Unit,
    onStopRecording: () -> Unit,
    askStop: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onHazard: () -> Unit,
    onPhoto: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    FieldCard(verticalSpacing = FieldSpacing.lg) {
        val detail = when (state.phase) {
            UiPhase.OFF -> labels.detailOff
            UiPhase.LISTENING -> labels.detailListening
            UiPhase.RECORDING -> labels.detailRecording
            UiPhase.PAUSED -> labels.pausedBecause[state.pauseReason] ?: labels.detailPaused
        }
        val since = state.recordingSinceElapsedMs.takeIf { state.phase == UiPhase.RECORDING }
        if (detail.isNotEmpty() || since != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Text(detail, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (since != null) {
                    Spacer(Modifier.width(FieldSpacing.md))
                    Text(timer(since, elapsedRealtimeMs), style = MonoTimer, color = cs.error)
                }
            }
        }
        // Red means recording, hazard or a stop; amber means look at this (urgent).
        val primaryColors = ButtonDefaults.buttonColors()
        val hazardColors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError)
        val attentionColors = ButtonDefaults.buttonColors(containerColor = cs.secondaryContainer, contentColor = cs.onSecondaryContainer)
        when (state.phase) {
            UiPhase.OFF -> {
                // What blocks the shift is in the warnings below the card.
                ActionButton(labels.startShift, Icons.Outlined.PlayCircle, onStartShift, primaryColors, big = true, enabled = preflight.canStart)
            }
            // A press overrides most pauses (08 §2.4 row 58); the SDK says no for a call or a blocked mic.
            UiPhase.LISTENING -> {
                Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    ActionButton(labels.record, Icons.Outlined.Mic, onRecord, primaryColors, big = true)
                    if (labels.hazard.isNotEmpty()) ActionButton(labels.hazard, Icons.Outlined.Bolt, onHazard, hazardColors, big = true)
                }
                if (labels.pause.isNotEmpty()) ActionButton(labels.pause, Icons.Outlined.Pause, onPause, tonalColors(), big = false)
                StopShift(labels.stopShift, askStop)
            }
            UiPhase.PAUSED -> {
                // A user pause or a mic fault waits for a tap; the others resume by themselves.
                if (labels.resume.isNotEmpty() && (state.pauseReason == "user" || state.pauseReason == "audio_fault")) {
                    ActionButton(labels.resume, Icons.Outlined.PlayArrow, onResume, primaryColors, big = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    ActionButton(labels.record, Icons.Outlined.Mic, onRecord, tonalColors(), big = false)
                    if (labels.hazard.isNotEmpty()) ActionButton(labels.hazard, Icons.Outlined.Bolt, onHazard, hazardColors, big = false)
                }
                StopShift(labels.stopShift, askStop)
            }
            UiPhase.RECORDING -> {
                Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    ActionButton(
                        labels.stopRecording, Icons.Outlined.StopCircle, onStopRecording, hazardColors, big = true,
                        modifier = Modifier.testTag(ShiftHomeTags.STOP_RECORDING),
                    )
                    if (!state.urgent && labels.markUrgent.isNotEmpty()) {
                        ActionButton(labels.markUrgent, Icons.Outlined.PriorityHigh, onHazard, attentionColors, big = true)
                    }
                }
                // T7.7: recording goes on while the camera is open; the photo carries its own time and place.
                if (labels.photo.isNotEmpty()) {
                    ActionButton(
                        labels.photo, Icons.Outlined.PhotoCamera, onPhoto, tonalColors(), big = false,
                        modifier = Modifier.testTag(ShiftHomeTags.PHOTO),
                    )
                }
                if (state.urgent && labels.urgent.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                        Icon(Icons.Outlined.PriorityHigh, null, Modifier.size(20.dp), tint = cs.secondary)
                        Text(labels.urgent, style = MaterialTheme.typography.titleMedium, color = cs.secondary)
                    }
                }
                StopShift(labels.stopShift, askStop)
            }
        }
    }
}

/** What stops or weakens a shift: missing permissions, no location, the hidden shift notification. */
@Composable
private fun Warnings(state: ShiftUiState, preflight: Preflight, labels: ShiftHomeLabels, onGrantPermissions: () -> Unit) {
    val missing = state.phase == UiPhase.OFF && !preflight.canStart
    val noLocation = state.phase == UiPhase.OFF && preflight.canStart && preflight.warnings.isNotEmpty()
    val hidden = state.notificationHidden && labels.notificationHidden.isNotEmpty()
    if (!missing && !noLocation && !hidden) return
    Section {
        if (missing) {
            FieldBanner(
                title = labels.missingPrefix + " " + ShiftHomeText.missing(preflight.missing, labels),
                icon = Icons.Outlined.AdminPanelSettings,
                tone = BannerTone.Error,
            )
            Button(
                onGrantPermissions, Modifier.fillMaxWidth().heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            ) { Text(labels.grantPermissions) }
        }
        if (noLocation) FieldBanner(labels.locationWarning, icon = Icons.Outlined.LocationOff, tone = BannerTone.Attention)
        if (hidden) FieldBanner(labels.notificationHidden, icon = Icons.Outlined.NotificationsOff, tone = BannerTone.Attention)
    }
}

@Composable
private fun tonalColors(): ButtonColors = ButtonDefaults.buttonColors(
    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface,
)

/** A pill with an icon: 72 dp when [big] (the shift's main actions), 56 dp otherwise. */
@Composable
private fun RowScope.ActionButton(
    label: String, icon: ImageVector, onClick: () -> Unit, colors: ButtonColors, big: Boolean,
    modifier: Modifier = Modifier, enabled: Boolean = true,
) = ActionButtonImpl(label, icon, onClick, colors, big, modifier.weight(1f), enabled)

@Composable
private fun ColumnScope.ActionButton(
    label: String, icon: ImageVector, onClick: () -> Unit, colors: ButtonColors, big: Boolean,
    modifier: Modifier = Modifier, enabled: Boolean = true,
) = ActionButtonImpl(label, icon, onClick, colors, big, modifier.fillMaxWidth(), enabled)

@Composable
private fun ActionButtonImpl(
    label: String, icon: ImageVector, onClick: () -> Unit, colors: ButtonColors, big: Boolean, modifier: Modifier, enabled: Boolean,
) {
    Button(onClick, modifier.heightIn(min = if (big) 72.dp else 56.dp), enabled = enabled, colors = colors) {
        Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(FieldSpacing.sm))
        Text(label, style = if (big) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

/**
 * Stop shift, set apart from the buttons above it by space and a rule so a glove aiming at Mark urgent
 * or Pause doesn't land on it.
 */
@Composable
private fun StopShift(label: String, onClick: () -> Unit) {
    Column {
        Spacer(Modifier.height(FieldSpacing.xs))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(FieldSpacing.lg))
        Button(
            onClick, Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(ShiftHomeTags.STOP_SHIFT),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.error),
        ) {
            Icon(Icons.Outlined.PowerSettingsNew, null, Modifier.size(18.dp))
            Spacer(Modifier.width(FieldSpacing.sm))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

object ShiftHomeTags {
    const val HIGH_CONTRAST = "home_high_contrast"
    const val STOP_SHIFT = "home_stop_shift"
    const val STOP_SHIFT_CONFIRM = "home_stop_shift_confirm"
    const val STOP_RECORDING = "home_stop_recording"
    const val PHOTO = "home_photo"
    const val VOICE_WARNING = "home_voice_warning"
}

@Composable
private fun timer(sinceMs: Long, now: () -> Long): String {
    var t by remember { mutableLongStateOf(now()) }
    LaunchedEffect(sinceMs) {
        while (true) {
            t = now()
            delay(500)
        }
    }
    val s = ((t - sinceMs) / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

/** A recording still on the phone: when and how long (monospace, so rows line up), how it went, urgent. */
@Composable
private fun SessionRow(s: SessionSummary, labels: ShiftHomeLabels, urgent: Boolean) {
    FieldCard(verticalSpacing = FieldSpacing.xs) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(s.createdUtcMs))
            Text("$time · " + labels.duration(s.durationMs / 1000), style = MonoSmall, modifier = Modifier.weight(1f))
            if (urgent && labels.urgentSession.isNotEmpty()) {
                StatusBadge(labels.urgentSession, BadgeTone.Error, icon = Icons.Outlined.PriorityHigh)
            }
        }
        val how = ShiftHomeText.howItWent(s, labels)
        if (how.isNotEmpty()) Text(how, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
