package fieldvoice.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.Preflight
import fieldvoice.capture.sdk.SessionSummary
import fieldvoice.capture.sdk.ShiftUiState
import fieldvoice.core.model.review.RevisionConflict
import fieldvoice.ui.review.ConflictLabels
import fieldvoice.ui.review.RevisionConflictCard
import fieldvoice.capture.sdk.UiPhase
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
 * T1.7 home screen (08 §1.9 `ShiftHome`, reduced): the shift's state and its buttons first (Start
 * shift / Record / Stop recording / Stop shift), then [afterActions], then the recordings the app
 * passes in [sessions] (those still waiting to send) and the settings. Touch targets ≥ 72 dp primary, 56 dp secondary (08 §1.10).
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
    wifiOnly: Boolean = false,
    onWifiOnly: (Boolean) -> Unit = {},
    /** T4.5: review revisions the server's changes stopped; the worker picks a side. Hidden without labels. */
    conflicts: List<RevisionConflict> = emptyList(),
    conflictLabels: ConflictLabels? = null,
    onKeepMine: (revisionId: String) -> Unit = {},
    onTakeTheirs: (revisionId: String) -> Unit = {},
    /** Sessions marked urgent (the queue knows; a [SessionSummary] doesn't). */
    urgentSessions: Set<String> = emptySet(),
    /** Right under the shift buttons: the app's way to its reports, sign-in. */
    afterActions: @Composable ColumnScope.() -> Unit = {},
    /** At the bottom, after the settings (debug tools). */
    footer: @Composable ColumnScope.() -> Unit = {},
    highContrast: Boolean = false,
    onHighContrast: (Boolean) -> Unit = {},
) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val title = when (state.phase) {
            UiPhase.OFF -> labels.off
            UiPhase.LISTENING -> labels.listening
            UiPhase.PAUSED -> labels.paused
            UiPhase.RECORDING -> labels.recording + (state.recordingSinceElapsedMs?.let { " " + timer(it, elapsedRealtimeMs) } ?: "")
        }
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        if (state.notificationHidden && labels.notificationHidden.isNotEmpty()) {
            Text(labels.notificationHidden, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        val primary = Modifier.fillMaxWidth().heightIn(min = 72.dp)
        val secondary = Modifier.fillMaxWidth().heightIn(min = 56.dp)
        val cs = MaterialTheme.colorScheme
        // Red means hazard or urgent, nothing else on this screen.
        val hazardColors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError)
        val big = MaterialTheme.typography.titleMedium
        var confirmStop by remember { mutableStateOf(false) }
        val askStop = { if (labels.stopShiftTitle.isEmpty()) onStopShift() else confirmStop = true }
        when (state.phase) {
            UiPhase.OFF -> {
                if (!preflight.canStart) {
                    Text(labels.missingPrefix + " " + ShiftHomeText.missing(preflight.missing, labels), style = MaterialTheme.typography.bodyLarge)
                    Button(onGrantPermissions, secondary) { Text(labels.grantPermissions) }
                } else if (preflight.warnings.isNotEmpty()) {
                    Text(labels.locationWarning, style = MaterialTheme.typography.bodySmall)
                }
                Button(onStartShift, primary, enabled = preflight.canStart) { Text(labels.startShift, style = big) }
            }
            // A press overrides most pauses (08 §2.4 row 58); the SDK says no for a call or a blocked mic.
            UiPhase.LISTENING -> {
                Button(onRecord, primary) { Text(labels.record, style = big) }
                if (labels.hazard.isNotEmpty()) Button(onHazard, primary, colors = hazardColors) { Text(labels.hazard, style = big) }
                if (labels.pause.isNotEmpty()) OutlinedButton(onPause, secondary) { Text(labels.pause) }
                StopShift(labels.stopShift, askStop, secondary)
            }
            UiPhase.PAUSED -> {
                labels.pausedBecause[state.pauseReason]?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                // A user pause or a mic fault waits for a tap; the others resume by themselves.
                if (labels.resume.isNotEmpty() && (state.pauseReason == "user" || state.pauseReason == "audio_fault")) {
                    Button(onResume, primary) { Text(labels.resume, style = big) }
                }
                Button(onRecord, secondary) { Text(labels.record) }
                if (labels.hazard.isNotEmpty()) Button(onHazard, secondary, colors = hazardColors) { Text(labels.hazard) }
                StopShift(labels.stopShift, askStop, secondary)
            }
            UiPhase.RECORDING -> {
                // Dark with a stop square: stopping is not an alarm.
                Button(
                    onStopRecording, primary.testTag(ShiftHomeTags.STOP_RECORDING),
                    colors = ButtonDefaults.buttonColors(containerColor = cs.onSurface, contentColor = cs.surface),
                ) {
                    Box(Modifier.size(18.dp).background(LocalContentColor.current, RoundedCornerShape(2.dp)))
                    Spacer(Modifier.width(12.dp))
                    Text(labels.stopRecording, style = big)
                }
                if (state.urgent && labels.urgent.isNotEmpty()) {
                    Text(labels.urgent, style = MaterialTheme.typography.titleMedium, color = cs.error)
                } else if (!state.urgent && labels.markUrgent.isNotEmpty()) {
                    OutlinedButton(
                        onHazard, secondary,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
                        border = BorderStroke(2.dp, cs.error),
                    ) { Text(labels.markUrgent) }
                }
                StopShift(labels.stopShift, askStop, secondary)
            }
        }
        if (confirmStop) {
            AlertDialog(
                onDismissRequest = { confirmStop = false },
                title = { Text(labels.stopShiftTitle) },
                text = { Text(labels.stopShiftBody, style = MaterialTheme.typography.bodyLarge) },
                confirmButton = {
                    TextButton({ confirmStop = false; onStopShift() }, Modifier.heightIn(min = 56.dp).testTag(ShiftHomeTags.STOP_SHIFT_CONFIRM)) {
                        Text(labels.stopShift)
                    }
                },
                dismissButton = {
                    Button({ confirmStop = false }, Modifier.heightIn(min = 56.dp)) { Text(labels.keepListening) }
                },
            )
        }
        afterActions()
        if (conflictLabels != null) {
            conflicts.forEach { c ->
                RevisionConflictCard(c, conflictLabels, onKeepMine = { onKeepMine(c.revisionId) }, onTakeTheirs = { onTakeTheirs(c.revisionId) })
            }
        }
        Text(labels.sessionsTitle, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp).semantics { heading() })
        if (sessions.isEmpty()) Text(labels.noSessions, style = MaterialTheme.typography.bodyMedium)
        sessions.forEach { key(it.id) { SessionRow(it, labels, urgent = it.id in urgentSessions) } }
        if (labels.wifiOnly.isNotEmpty()) SettingRow(labels.wifiOnly, wifiOnly, onWifiOnly)
        if (labels.highContrast.isNotEmpty()) SettingRow(labels.highContrast, highContrast, onHighContrast, Modifier.testTag(ShiftHomeTags.HIGH_CONTRAST))
        footer()
    }
}

/**
 * Stop shift, set apart from the buttons above it by space and a rule so a glove aiming at Mark urgent
 * or Pause doesn't land on it.
 */
@Composable
private fun StopShift(label: String, onClick: () -> Unit, modifier: Modifier) {
    Column {
        Spacer(Modifier.height(12.dp))
        HorizontalDivider()
        Spacer(Modifier.height(20.dp))
        OutlinedButton(onClick, modifier.testTag(ShiftHomeTags.STOP_SHIFT)) { Text(label) }
    }
}

/** A setting with a switch; the whole row toggles (a glove can't hit the switch's own 32 dp). */
@Composable
private fun SettingRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

object ShiftHomeTags {
    const val HIGH_CONTRAST = "home_high_contrast"
    const val STOP_SHIFT = "home_stop_shift"
    const val STOP_SHIFT_CONFIRM = "home_stop_shift_confirm"
    const val STOP_RECORDING = "home_stop_recording"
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

@Composable
private fun SessionRow(s: SessionSummary, labels: ShiftHomeLabels, urgent: Boolean) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(s.createdUtcMs))
            Text("$time · " + labels.duration(s.durationMs / 1000), style = MaterialTheme.typography.titleMedium)
            val how = ShiftHomeText.howItWent(s, labels)
            if (how.isNotEmpty()) Text(how, style = MaterialTheme.typography.bodyLarge)
            if (urgent && labels.urgentSession.isNotEmpty()) {
                Text(labels.urgentSession, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
