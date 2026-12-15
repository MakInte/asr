package fieldvoice.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.onboarding.BatteryItem
import fieldvoice.capture.sdk.onboarding.BatteryItemState
import fieldvoice.capture.sdk.onboarding.OemBatteryChecklist
import fieldvoice.capture.sdk.onboarding.OnboardingPlan
import fieldvoice.capture.sdk.onboarding.OnboardingStep
import fieldvoice.capture.sdk.onboarding.StepState
import fieldvoice.ui.components.R

/** The consent and location notice. The app owns the text (legal review, 07 §7) and its version. */
data class ConsentNoticeText(val title: String, val paragraphs: List<String>, val agree: String)

/** What the worker did on a step; the Activity carries it out (permission prompts, settings screens). */
sealed interface OnboardingAction {
    data object AcceptNotice : OnboardingAction

    /** Ask for [step]'s runtime permissions, or open its settings screen if it has none. */
    data class Request(val step: OnboardingStep) : OnboardingAction

    /** A permission was denied for good, or notifications are off: open the app's settings. */
    data class OpenSettings(val step: OnboardingStep) : OnboardingAction

    data class Skip(val step: OnboardingStep) : OnboardingAction

    data class OpenBatteryItem(val item: BatteryItem) : OnboardingAction

    data object ConfirmBatteryChecklist : OnboardingAction
}

/**
 * One onboarding step at a time, in the order of [OnboardingPlan] (consent, then 08 §8.2). Required
 * steps (consent, notifications, microphone) have no Skip: Start shift stays blocked without them.
 * [denied] is true once the system prompt for this step came back denied, so the screen offers App
 * settings (the prompt won't show again after a second denial).
 */
@Composable
fun OnboardingScreen(
    plan: OnboardingPlan,
    step: OnboardingStep,
    notice: ConsentNoticeText,
    battery: List<BatteryItemState>,
    denied: Boolean,
    onAction: (OnboardingAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shown = plan.steps.filter { it.state != StepState.NOT_APPLICABLE }.map { it.step }
    val index = shown.indexOf(step) + 1
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.fv_onb_progress, index, shown.size), style = MaterialTheme.typography.labelMedium)
        if (step == OnboardingStep.CONSENT) {
            Notice(notice, onAction, Modifier.weight(1f))
            return@Column
        }
        val copy = copyFor(step, plan)
        Text(copy.title, style = MaterialTheme.typography.headlineSmall)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(copy.body, style = MaterialTheme.typography.bodyLarge)
            if (step == OnboardingStep.BATTERY) battery.forEach { BatteryRow(it, onAction) }
        }
        val primary = Modifier.fillMaxWidth().heightIn(min = 56.dp)
        when {
            step == OnboardingStep.BATTERY -> {
                if (battery.any { it.done == null }) {
                    Button({ onAction(OnboardingAction.ConfirmBatteryChecklist) }, primary) { Text(stringResource(R.string.fv_onb_battery_confirm)) }
                }
            }
            denied || (step == OnboardingStep.NOTIFICATIONS && plan.inputs.notificationsGranted) ->
                Button({ onAction(OnboardingAction.OpenSettings(step)) }, primary) { Text(stringResource(R.string.fv_onb_open_settings)) }
            else -> Button({ onAction(OnboardingAction.Request(step)) }, primary) { Text(copy.action) }
        }
        if (step.required) {
            Text(stringResource(R.string.fv_onb_required), style = MaterialTheme.typography.bodySmall)
        } else {
            TextButton({ onAction(OnboardingAction.Skip(step)) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.fv_onb_skip)) }
        }
    }
}

@Composable
private fun Notice(notice: ConsentNoticeText, onAction: (OnboardingAction) -> Unit, modifier: Modifier) {
    Text(notice.title, style = MaterialTheme.typography.headlineSmall)
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        notice.paragraphs.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
    }
    // An affirmative tap; leaving the screen is not consent (10 §5.4).
    Button({ onAction(OnboardingAction.AcceptNotice) }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(notice.agree) }
}

@Composable
private fun BatteryRow(s: BatteryItemState, onAction: (OnboardingAction) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(batteryTitle(s.item.id), style = MaterialTheme.typography.titleSmall)
                Text(batteryHint(s.item.id), style = MaterialTheme.typography.bodySmall)
                if (s.done == true) Text(stringResource(R.string.fv_onb_battery_ok), style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.padding(4.dp))
            OutlinedButton({ onAction(OnboardingAction.OpenBatteryItem(s.item)) }) { Text(stringResource(R.string.fv_onb_open)) }
        }
    }
}

private data class StepCopy(val title: String, val body: String, val action: String)

@Composable
private fun copyFor(step: OnboardingStep, plan: OnboardingPlan): StepCopy = when (step) {
    OnboardingStep.NOTIFICATIONS -> StepCopy(
        stringResource(R.string.fv_onb_notifications_title), stringResource(R.string.fv_onb_notifications_body),
        stringResource(if (plan.inputs.notificationsGranted) R.string.fv_onb_open_settings else R.string.fv_onb_allow),
    )
    OnboardingStep.MICROPHONE -> StepCopy(stringResource(R.string.fv_onb_mic_title), stringResource(R.string.fv_onb_mic_body), stringResource(R.string.fv_onb_allow))
    OnboardingStep.LOCATION -> StepCopy(stringResource(R.string.fv_onb_location_title), stringResource(R.string.fv_onb_location_body), stringResource(R.string.fv_onb_allow))
    OnboardingStep.ACTIVITY_RECOGNITION -> StepCopy(stringResource(R.string.fv_onb_activity_title), stringResource(R.string.fv_onb_activity_body), stringResource(R.string.fv_onb_allow))
    OnboardingStep.BLUETOOTH -> StepCopy(stringResource(R.string.fv_onb_bluetooth_title), stringResource(R.string.fv_onb_bluetooth_body), stringResource(R.string.fv_onb_allow))
    OnboardingStep.BATTERY -> StepCopy(stringResource(R.string.fv_onb_battery_title), stringResource(R.string.fv_onb_battery_body), stringResource(R.string.fv_onb_battery_confirm))
    OnboardingStep.LIVE_UPDATES -> StepCopy(stringResource(R.string.fv_onb_live_title), stringResource(R.string.fv_onb_live_body), stringResource(R.string.fv_onb_open_settings))
    OnboardingStep.QS_TILE -> StepCopy(stringResource(R.string.fv_onb_tile_title), stringResource(R.string.fv_onb_tile_body), stringResource(R.string.fv_onb_tile_add))
    OnboardingStep.CONSENT -> error("the notice has its own layout")
}

@Composable
private fun batteryTitle(id: String): String = stringResource(
    when (id) {
        OemBatteryChecklist.ITEM_UNRESTRICTED -> R.string.fv_onb_battery_unrestricted
        OemBatteryChecklist.ITEM_KEEP_PERMISSIONS -> R.string.fv_onb_battery_keep_permissions
        OemBatteryChecklist.ITEM_SAMSUNG_NEVER_SLEEPING -> R.string.fv_onb_battery_samsung
        else -> R.string.fv_onb_battery_oem_guide
    },
)

@Composable
private fun batteryHint(id: String): String = stringResource(
    when (id) {
        OemBatteryChecklist.ITEM_UNRESTRICTED -> R.string.fv_onb_battery_unrestricted_hint
        OemBatteryChecklist.ITEM_KEEP_PERMISSIONS -> R.string.fv_onb_battery_keep_permissions_hint
        OemBatteryChecklist.ITEM_SAMSUNG_NEVER_SLEEPING -> R.string.fv_onb_battery_samsung_hint
        else -> R.string.fv_onb_battery_oem_guide_hint
    },
)
