package fieldvoice.ui.security

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import fieldvoice.core.security.GateState
import fieldvoice.ui.review.PRIMARY_TARGET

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
        modifier.fillMaxSize().padding(24.dp).testTag(ReadGateTags.LOCKED),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(labels.title, style = MaterialTheme.typography.headlineSmall)
        val target = Modifier.fillMaxWidth().heightIn(min = PRIMARY_TARGET)
        when (state) {
            GateState.Open -> Unit
            is GateState.NeedsAuth -> {
                Text(if (state.reenrolled) labels.reenrolled else labels.needsAuth, style = MaterialTheme.typography.bodyLarge)
                Button(onUnlock, target.testTag(ReadGateTags.UNLOCK)) { Text(labels.unlock) }
            }
            GateState.NoLockScreen -> {
                Text(labels.noLockScreen, style = MaterialTheme.typography.bodyLarge)
                Button(onSetScreenLock, target.testTag(ReadGateTags.SET_LOCK)) { Text(labels.setScreenLock) }
            }
            is GateState.Offline -> {
                Text(labels.offline(state.sinceMs / DAY_MS), style = MaterialTheme.typography.bodyLarge)
                if (labels.offlineWhy.isNotEmpty()) Text(labels.offlineWhy, style = MaterialTheme.typography.bodyMedium)
                Button(onTryNow, target.testTag(ReadGateTags.TRY_NOW), enabled = !busy) { Text(labels.tryNow) }
            }
        }
        Text(labels.captureContinues, style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onBack, target.testTag(ReadGateTags.BACK)) { Text(labels.back) }
    }
}

private const val DAY_MS = 24 * 60 * 60_000L
