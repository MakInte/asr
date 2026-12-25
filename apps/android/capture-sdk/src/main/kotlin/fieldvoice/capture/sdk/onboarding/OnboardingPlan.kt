package fieldvoice.capture.sdk.onboarding

/**
 * Onboarding steps in the order they are offered (T2.8). [CONSENT] comes first because Play's User
 * Data policy wants the prominent disclosure before the microphone and location prompts (10 §5.4);
 * the rest is 08 §8.2 in order.
 */
enum class OnboardingStep(val required: Boolean) {
    /** Consent and location notice; its version is recorded by `ConsentRecorder`. */
    CONSENT(required = true),

    /** 08 §8.2 step 1: `POST_NOTIFICATIONS` on 33+, and notifications switched on (F7). */
    NOTIFICATIONS(required = true),

    /** Step 2: `RECORD_AUDIO`. */
    MICROPHONE(required = true),

    /** Step 3: fine location (approximate is accepted with a warning, E11). */
    LOCATION(required = false),

    /** Step 4: `ACTIVITY_RECOGNITION`, only once a feature uses it (none does yet). */
    ACTIVITY_RECOGNITION(required = false),

    /** Step 5: `BLUETOOTH_CONNECT`, only if "record via earbud" is on. */
    BLUETOOTH(required = false),

    /** Step 6: battery optimisation settings and the OEM checklist ([OemBatteryChecklist]). */
    BATTERY(required = false),

    /** Step 7: Live Updates promotion (36+), only once the app promotes its notification (F10). */
    LIVE_UPDATES(required = false),

    /** Step 8: offer the Quick Settings tile (`requestAddTileService`, 33+). */
    QS_TILE(required = false),
}

enum class StepState {
    DONE,
    PENDING,

    /** An optional step the worker chose to skip; offered again only from Settings. */
    SKIPPED,

    /** Not offered on this device or with this configuration. */
    NOT_APPLICABLE,
}

/** What onboarding needs to know, read from the platform and the onboarding store. */
data class OnboardingInputs(
    val sdkInt: Int,
    /** The notice version the app shows now, and the one the worker last accepted. */
    val noticeVersion: String,
    val acceptedNoticeVersion: String?,
    /** `POST_NOTIFICATIONS` granted (always true below 33) and notifications enabled for the app. */
    val notificationsGranted: Boolean,
    val notificationsEnabled: Boolean,
    /** False only with the MDM admin override (F7). */
    val notificationsRequired: Boolean = true,
    val microphoneGranted: Boolean,
    val fineLocationGranted: Boolean,
    val coarseLocationGranted: Boolean,
    val activityRecognitionWanted: Boolean = false,
    val activityRecognitionGranted: Boolean = false,
    val earbudMode: Boolean = false,
    val bluetoothGranted: Boolean = false,
    /** [OemBatteryChecklist.isDone] for this device. */
    val batteryDone: Boolean,
    val liveUpdatesWanted: Boolean = false,
    val canPostPromotedNotifications: Boolean = false,
    val tileOffered: Boolean = false,
    val skipped: Set<OnboardingStep> = emptySet(),
    /** The worker reached the end once; afterwards only a blocking step reopens onboarding. */
    val finished: Boolean = false,
)

data class StepStatus(val step: OnboardingStep, val state: StepState) {
    val blocking: Boolean get() = step.required && state == StepState.PENDING
}

/**
 * The onboarding state for one set of [OnboardingInputs]. Pure, so the order and the Start shift gate
 * are tested on the JVM. `CaptureSdk.preflight` uses [blocking]: Start shift (app button, tile, widget
 * and notification, all through the trampoline) stays blocked while a required step is pending.
 */
class OnboardingPlan(val inputs: OnboardingInputs) {
    val steps: List<StepStatus> = OnboardingStep.entries.map { StepStatus(it, stateOf(it)) }

    /** Required steps still pending: these block Start shift. */
    val blocking: List<OnboardingStep> = steps.filter { it.blocking }.map { it.step }

    /**
     * The step to show now: the first pending step on the first run, and afterwards only a blocking
     * one (a revoked permission). Null means show the home screen.
     */
    val current: OnboardingStep? = steps.firstOrNull { it.state == StepState.PENDING && (!inputs.finished || it.step.required) }?.step

    /** Approximate location only: the shift runs, but reports get a coarse position (E11). */
    val approximateLocationOnly: Boolean get() = !inputs.fineLocationGranted && inputs.coarseLocationGranted

    /** No location at all: the shift runs as `microphone` only, without a trail. */
    val noLocation: Boolean get() = !inputs.fineLocationGranted && !inputs.coarseLocationGranted

    fun state(step: OnboardingStep): StepState = steps.first { it.step == step }.state

    private fun stateOf(step: OnboardingStep): StepState {
        val i = inputs
        val applicable = when (step) {
            OnboardingStep.ACTIVITY_RECOGNITION -> i.activityRecognitionWanted && i.sdkInt >= 29
            OnboardingStep.BLUETOOTH -> i.earbudMode && i.sdkInt >= 31
            OnboardingStep.LIVE_UPDATES -> i.liveUpdatesWanted && i.sdkInt >= 36
            OnboardingStep.QS_TILE -> i.sdkInt >= 33
            OnboardingStep.NOTIFICATIONS -> i.notificationsRequired
            else -> true
        }
        if (!applicable) return StepState.NOT_APPLICABLE
        val done = when (step) {
            OnboardingStep.CONSENT -> i.acceptedNoticeVersion == i.noticeVersion
            OnboardingStep.NOTIFICATIONS -> i.notificationsGranted && i.notificationsEnabled
            OnboardingStep.MICROPHONE -> i.microphoneGranted
            // Approximate is a choice the system dialog offers; the home screen warns about it.
            OnboardingStep.LOCATION -> i.fineLocationGranted || i.coarseLocationGranted
            OnboardingStep.ACTIVITY_RECOGNITION -> i.activityRecognitionGranted
            OnboardingStep.BLUETOOTH -> i.bluetoothGranted
            OnboardingStep.BATTERY -> i.batteryDone
            OnboardingStep.LIVE_UPDATES -> i.canPostPromotedNotifications
            OnboardingStep.QS_TILE -> i.tileOffered
        }
        return when {
            done -> StepState.DONE
            !step.required && step in i.skipped -> StepState.SKIPPED
            else -> StepState.PENDING
        }
    }
}
