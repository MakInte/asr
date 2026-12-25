package fieldvoice.app.fieldcrew

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.sync.api.ScouterStateName
import fieldvoice.sync.state.Availability
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.StatusBadge

/**
 * Rscribe T7.12: what the dashboard sees for this scouter, and the break toggle.
 *
 * The badge shows the state the server last applied (so a scouter sees what dispatch sees); until the first
 * answer it shows the phone's own choice. Shown only during a shift: off shift there is nothing to report.
 */
@Composable
fun ScouterStatusCard() {
    val shift by CaptureSdk.shift.collectAsState()
    val availability by CaptureSdk.availability.collectAsState()
    val server by CaptureSdk.scouterState.collectAsState()
    if (shift.phase == UiPhase.OFF) return

    val onBreak = availability is Availability.Unavailable
    val shown = server?.state ?: when (availability) {
        Availability.Free -> ScouterStateName.AVAILABLE
        is Availability.Unavailable -> ScouterStateName.UNAVAILABLE
        is Availability.EnRoute -> ScouterStateName.EN_ROUTE
    }
    FieldCard {
        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                Text(stringResource(R.string.scouter_status_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                StatusBadge(stringResource(label(shown)), tone(shown))
            }
            if (server == null) {
                Text(
                    stringResource(R.string.scouter_status_not_sent),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = { CaptureSdk.setAvailability(if (onBreak) Availability.Free else Availability.Unavailable("break")) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(if (onBreak) R.string.scouter_status_back else R.string.scouter_status_break))
            }
        }
    }
}

private fun label(s: ScouterStateName): Int = when (s) {
    ScouterStateName.OFF_SHIFT -> R.string.scouter_state_off_shift
    ScouterStateName.AVAILABLE -> R.string.scouter_state_available
    ScouterStateName.REPORTING -> R.string.scouter_state_reporting
    ScouterStateName.VERIFYING -> R.string.scouter_state_verifying
    ScouterStateName.EN_ROUTE -> R.string.scouter_state_en_route
    ScouterStateName.ON_JOB -> R.string.scouter_state_on_job
    ScouterStateName.UNAVAILABLE -> R.string.scouter_state_unavailable
}

private fun tone(s: ScouterStateName): BadgeTone = when (s) {
    ScouterStateName.AVAILABLE -> BadgeTone.Success
    ScouterStateName.UNAVAILABLE, ScouterStateName.OFF_SHIFT -> BadgeTone.Neutral
    ScouterStateName.VERIFYING -> BadgeTone.Attention
    else -> BadgeTone.Primary
}
