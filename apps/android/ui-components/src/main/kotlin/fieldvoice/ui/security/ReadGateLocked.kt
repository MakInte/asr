package fieldvoice.ui.security

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.ScreenLockPortrait
import androidx.compose.material.icons.outlined.ScreenshotMonitor
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import fieldvoice.core.security.GateState
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.IconDisc
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.review.PRIMARY_TARGET
import fieldvoice.ui.theme.FieldVoice

/** The locked screen's text; the app supplies it from its resources. */
data class ReadGateLabels(
    val title: String,
    /** Under the title while waiting for the PIN or fingerprint. */
    val needsAuth: String,
    /** The fingerprints or screen lock changed, so the key was replaced (10 §4.5). */
    val reenrolled: String,
    val unlock: String,
    /** No secure lock screen. */
    val noLockScreen: String,
    val setScreenLock: String,
    /** Offline for this many whole days. */
    val offline: (days: Long) -> String,
    val tryNow: String,
    /** Under every state: recording goes on. */
    val captureContinues: String,
    val back: String,
    /** Under the offline reason: why the phone locks at all (it isn't a fault). Empty hides it. */
    val offlineWhy: String = "",
    /** Heading over [offlineWhy]. Empty shows the explanation without a heading. */
    val whyTitle: String = "",
    /** A card saying the content is kept out of screenshots and Recents (SecureScreen). Empty hides it. */
    val captureBlockedTitle: String = "",
    val captureBlockedBody: String = "",
)

object ReadGateTags {
    const val LOCKED = "read_gate_locked"
    const val UNLOCK = "read_gate_unlock"
    const val SET_LOCK = "read_gate_set_lock"
    const val TRY_NOW = "read_gate_try_now"
    const val BACK = "read_gate_back"
}

/**
 * What a content screen shows while the read gate is closed (T5.6, 10 §4.4, §6.6): nothing of the
 * content, the reason, the one action that can open it, and that capture carries on.
 */
@Composable
fun ReadGateLocked(
    state: GateState,
    labels: ReadGateLabels,
    onUnlock: () -> Unit,
    onSetScreenLock: () -> Unit,
    onTryNow: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** A check-in is running ("Try now"). */
    busy: Boolean = false,
) {
    Column(
        modifier.fillMaxSize().testTag(ReadGateTags.LOCKED).verticalScroll(rememberScrollState()).padding(FieldSpacing.page),
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg),
    ) {
        ScreenHeader(labels.title)
        val target = Modifier.fillMaxWidth().heightIn(min = PRIMARY_TARGET)
        FieldCard(Modifier.fillMaxWidth(), verticalSpacing = FieldSpacing.lg) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                IconDisc(
                    stateIcon(state), size = 72.dp,
                    container = MaterialTheme.colorScheme.surfaceContainerHigh, tint = MaterialTheme.colorScheme.primary,
                )
                val reason = when (state) {
                    GateState.Open -> null
                    is GateState.NeedsAuth -> if (state.reenrolled) labels.reenrolled else labels.needsAuth
                    GateState.NoLockScreen -> labels.noLockScreen
                    is GateState.Offline -> labels.offline(state.sinceMs / DAY_MS)
                }
                if (reason != null) Text(reason, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            }
            if (state is GateState.Offline && labels.offlineWhy.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(12.dp)).padding(FieldSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs),
                ) {
                    if (labels.whyTitle.isNotEmpty()) Text(labels.whyTitle, style = MaterialTheme.typography.titleSmall)
                    Text(labels.offlineWhy, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            when (state) {
                GateState.Open -> Unit
                is GateState.NeedsAuth -> Button(onUnlock, target.testTag(ReadGateTags.UNLOCK)) { Text(labels.unlock) }
                GateState.NoLockScreen -> Button(onSetScreenLock, target.testTag(ReadGateTags.SET_LOCK)) { Text(labels.setScreenLock) }
                is GateState.Offline -> Button(onTryNow, target.testTag(ReadGateTags.TRY_NOW), enabled = !busy) { Text(labels.tryNow) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Icon(Icons.Outlined.CheckCircle, null, Modifier.size(20.dp), tint = FieldVoice.colors.success)
            Text(labels.captureContinues, style = MaterialTheme.typography.bodyMedium)
        }
        if (labels.captureBlockedTitle.isNotEmpty()) {
            FieldCard(Modifier.fillMaxWidth(), container = MaterialTheme.colorScheme.surfaceContainerLow, border = false) {
                Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                    Icon(Icons.Outlined.ScreenshotMonitor, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                        Text(labels.captureBlockedTitle, style = MaterialTheme.typography.titleSmall)
                        if (labels.captureBlockedBody.isNotEmpty()) {
                            Text(labels.captureBlockedBody, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        OutlinedButton(onBack, target.testTag(ReadGateTags.BACK)) { Text(labels.back) }
    }
}

private fun stateIcon(state: GateState): ImageVector = when (state) {
    is GateState.NeedsAuth -> if (state.reenrolled) Icons.Outlined.Password else Icons.Outlined.Fingerprint
    GateState.NoLockScreen -> Icons.Outlined.ScreenLockPortrait
    is GateState.Offline -> Icons.Outlined.CloudOff
    GateState.Open -> Icons.Outlined.Fingerprint
}

private const val DAY_MS = 24 * 60 * 60_000L
