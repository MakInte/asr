package fieldvoice.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DirectionsWalk
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.onboarding.BatteryItem
import fieldvoice.capture.sdk.onboarding.BatteryItemState
import fieldvoice.capture.sdk.onboarding.OemBatteryChecklist
import fieldvoice.capture.sdk.onboarding.OnboardingPlan
import fieldvoice.capture.sdk.onboarding.OnboardingStep
import fieldvoice.capture.sdk.onboarding.StepState
import fieldvoice.capture.sdk.onboarding.StepStatus
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.R
import fieldvoice.ui.components.SectionHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.theme.FieldVoice
import fieldvoice.ui.theme.MonoSmall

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
 *
 * The Field Crew design: a step counter, the current step in a card, then every step the phone offers
 * in two groups (required, optional) with where each stands; the step's buttons stay at the bottom.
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
    val shown = plan.steps.filter { it.state != StepState.NOT_APPLICABLE }
    val index = shown.indexOfFirst { it.step == step } + 1
    Column(modifier.padding(horizontal = FieldSpacing.page, vertical = FieldSpacing.xl), verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg)) {
        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(if (step.required) R.string.fv_onb_progress_required else R.string.fv_onb_progress_optional, index, shown.size),
                    style = MonoSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f),
                )
                if (step.required) {
                    Text(stringResource(R.string.fv_onb_reopens), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(stringResource(R.string.fv_onb_header), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg)) {
            if (step == OnboardingStep.CONSENT) {
                FieldCard {
                    StepTitle(iconFor(step), notice.title)
                    notice.paragraphs.forEach { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            } else {
                val copy = copyFor(step, plan)
                FieldCard {
                    StepTitle(iconFor(step), copy.title)
                    Text(copy.body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (step == OnboardingStep.BATTERY) {
                    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) { battery.forEach { BatteryRow(it, onAction) } }
                }
            }
            StepList(shown, step)
        }
        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            val primary = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            when {
                // An affirmative tap; leaving the screen is not consent (10 §5.4).
                step == OnboardingStep.CONSENT -> Button({ onAction(OnboardingAction.AcceptNotice) }, primary) { Text(notice.agree) }
                step == OnboardingStep.BATTERY -> {
                    if (battery.any { it.done == null }) {
                        Button({ onAction(OnboardingAction.ConfirmBatteryChecklist) }, primary) { Text(stringResource(R.string.fv_onb_battery_confirm)) }
                    }
                }
                denied || (step == OnboardingStep.NOTIFICATIONS && plan.inputs.notificationsGranted) ->
                    Button({ onAction(OnboardingAction.OpenSettings(step)) }, primary) { Text(stringResource(R.string.fv_onb_open_settings)) }
                else -> Button({ onAction(OnboardingAction.Request(step)) }, primary) { Text(copyFor(step, plan).action) }
            }
            if (step == OnboardingStep.CONSENT) {
                // The notice's own button says it all.
            } else if (step.required) {
                Text(
                    stringResource(R.string.fv_onb_required), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                )
            } else {
                FilledTonalButton(
                    { onAction(OnboardingAction.Skip(step)) }, primary,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) { Text(stringResource(R.string.fv_onb_skip)) }
            }
        }
    }
}

@Composable
private fun StepTitle(icon: ImageVector, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
        Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    }
}

/** Every step this phone offers, required ones first, each with where it stands. */
@Composable
private fun StepList(shown: List<StepStatus>, current: OnboardingStep) {
    val numbered = shown.mapIndexed { i, s -> i + 1 to s }
    val (required, optional) = numbered.partition { it.second.step.required }
    listOf(R.string.fv_onb_required_first to required, R.string.fv_onb_optional_steps to optional).forEach { (title, group) ->
        if (group.isEmpty()) return@forEach
        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            SectionHeader(stringResource(title))
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.padding(FieldSpacing.md), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    group.forEach { (n, s) -> StepListRow(n, s, s.step == current) }
                }
            }
        }
    }
}

@Composable
private fun StepListRow(n: Int, s: StepStatus, current: Boolean) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
        Icon(iconFor(s.step), null, Modifier.size(18.dp), tint = cs.primary)
        Text(
            titleFor(s.step), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
            fontWeight = if (current) FontWeight.SemiBold else null,
        )
        when {
            current -> Text(stringResource(R.string.fv_onb_state_now), style = MaterialTheme.typography.labelMedium, color = cs.primary)
            s.state == StepState.DONE -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                Icon(Icons.Outlined.CheckCircle, null, Modifier.size(16.dp), tint = FieldVoice.colors.success)
                Text(stringResource(R.string.fv_onb_state_done), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            }
            s.state == StepState.SKIPPED -> Text(stringResource(R.string.fv_onb_state_skipped), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            else -> Text(stringResource(R.string.fv_onb_state_step, n), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        }
    }
}

private fun iconFor(step: OnboardingStep): ImageVector = when (step) {
    OnboardingStep.CONSENT -> Icons.Outlined.Policy
    OnboardingStep.NOTIFICATIONS -> Icons.Outlined.Notifications
    OnboardingStep.MICROPHONE -> Icons.Outlined.Mic
    OnboardingStep.LOCATION -> Icons.Outlined.LocationOn
    OnboardingStep.ACTIVITY_RECOGNITION -> Icons.AutoMirrored.Outlined.DirectionsWalk
    OnboardingStep.BLUETOOTH -> Icons.Outlined.Bluetooth
    OnboardingStep.BATTERY -> Icons.Outlined.BatterySaver
    OnboardingStep.LIVE_UPDATES -> Icons.Outlined.Sensors
    OnboardingStep.QS_TILE -> Icons.Outlined.Tune
}

@Composable
private fun titleFor(step: OnboardingStep): String = stringResource(
    when (step) {
        OnboardingStep.CONSENT -> R.string.fv_onb_consent_title
        OnboardingStep.NOTIFICATIONS -> R.string.fv_onb_notifications_title
        OnboardingStep.MICROPHONE -> R.string.fv_onb_mic_title
        OnboardingStep.LOCATION -> R.string.fv_onb_location_title
        OnboardingStep.ACTIVITY_RECOGNITION -> R.string.fv_onb_activity_title
        OnboardingStep.BLUETOOTH -> R.string.fv_onb_bluetooth_title
        OnboardingStep.BATTERY -> R.string.fv_onb_battery_title
        OnboardingStep.LIVE_UPDATES -> R.string.fv_onb_live_title
        OnboardingStep.QS_TILE -> R.string.fv_onb_tile_title
    },
)

@Composable
private fun BatteryRow(s: BatteryItemState, onAction: (OnboardingAction) -> Unit) {
    FieldCard(verticalSpacing = FieldSpacing.xs) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(batteryTitle(s.item.id), style = MaterialTheme.typography.titleSmall)
                Text(batteryHint(s.item.id), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (s.done == true) StatusBadge(stringResource(R.string.fv_onb_battery_ok), BadgeTone.Success, icon = Icons.Outlined.CheckCircle)
            }
            Spacer(Modifier.width(FieldSpacing.md))
            OutlinedButton({ onAction(OnboardingAction.OpenBatteryItem(s.item)) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.fv_onb_open)) }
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
