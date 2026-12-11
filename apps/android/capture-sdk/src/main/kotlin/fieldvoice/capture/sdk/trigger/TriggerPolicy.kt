package fieldvoice.capture.sdk.trigger

import fieldvoice.capture.sdk.UiPhase
import fieldvoice.core.model.session.Trigger

/** Where a user's press came from (08 §8.3). [trigger] is what the reducer and the event log see. */
enum class EntryPoint(val trigger: Trigger) {
    APP_BUTTON(Trigger.APP_BUTTON),
    NOTIFICATION(Trigger.NOTIFICATION),
    WIDGET(Trigger.WIDGET),
    TILE(Trigger.TILE),
    MEDIA_BUTTON(Trigger.MEDIA_BUTTON),
    /** `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`: never a press, never a start (F12). */
    BOOT(Trigger.SYSTEM),
}

enum class TriggerCommand { START_SHIFT, STOP_SHIFT, RECORD, STOP_RECORDING, TOGGLE_SHIFT, TOGGLE_RECORDING }

/** What the entry point must do with a command. */
sealed interface TriggerRoute {
    /** The caller is a resumed Activity: start the service from it (`CaptureSdk.startShift`). */
    data object StartFromVisibleActivity : TriggerRoute

    /** Open `StartShiftTrampolineActivity`, which is visible and starts the shift (F11). */
    data object OpenTrampoline : TriggerRoute

    /** A shift is running: hand [command] to the service; it becomes a reducer event. */
    data class Deliver(val command: TriggerCommand) : TriggerRoute

    /** Post the "Start shift" notification; the user's tap starts the shift (F12). */
    data object PostStartShiftPrompt : TriggerRoute

    data class Ignore(val reason: String) : TriggerRoute
}

/** The state an entry point sees when it is pressed. */
data class TriggerContext(
    val phase: UiPhase,
    /** 10 §3 T3, `media_button_trigger_allowed`: **off by default** (12 open question 2). */
    val mediaButtonEnabled: Boolean = false,
    /** The media-button trigger only counts while a headset is the active route (10 §3). */
    val headsetActive: Boolean = false,
)

/**
 * Which entry point may do what, as data (08 §8.3, F11, F12, 10 §0 item 2). Pure, so the table is
 * tested on the JVM; the Android components (tile, widget, receiver, trampoline, media session) only
 * carry out the [TriggerRoute] it returns.
 *
 * - A shift is started only from something visible: the app's own screen, or the trampoline activity
 *   (tile, widget, notification). The trampoline also shows the permission screen when preflight
 *   fails, which a background start couldn't.
 * - Nothing starts the service just to deliver Record or Stop: with no shift these are ignored.
 * - Boot only posts a prompt. The media button never starts or stops a shift, only toggles recording,
 *   and only when enabled and a headset is the route.
 */
object TriggerPolicy {
    const val SHIFT_RUNNING = "shift_running"
    const val NO_SHIFT = "no_shift"
    const val MEDIA_BUTTON_DISABLED = "media_button_disabled"
    const val NO_HEADSET = "no_headset"
    const val MEDIA_BUTTON_SHIFT = "media_button_cannot_start_or_stop_shift"
    const val BOOT_ONLY_PROMPTS = "boot_only_prompts"

    fun route(entry: EntryPoint, command: TriggerCommand, ctx: TriggerContext): TriggerRoute {
        val off = ctx.phase == UiPhase.OFF
        val cmd = when (command) {
            TriggerCommand.TOGGLE_SHIFT -> if (off) TriggerCommand.START_SHIFT else TriggerCommand.STOP_SHIFT
            TriggerCommand.TOGGLE_RECORDING -> if (ctx.phase == UiPhase.RECORDING) TriggerCommand.STOP_RECORDING else TriggerCommand.RECORD
            else -> command
        }
        when (entry) {
            EntryPoint.BOOT ->
                return if (cmd == TriggerCommand.START_SHIFT && off) TriggerRoute.PostStartShiftPrompt
                else TriggerRoute.Ignore(BOOT_ONLY_PROMPTS)
            EntryPoint.MEDIA_BUTTON -> when {
                !ctx.mediaButtonEnabled -> return TriggerRoute.Ignore(MEDIA_BUTTON_DISABLED)
                cmd == TriggerCommand.START_SHIFT || cmd == TriggerCommand.STOP_SHIFT -> return TriggerRoute.Ignore(MEDIA_BUTTON_SHIFT)
                !ctx.headsetActive -> return TriggerRoute.Ignore(NO_HEADSET)
            }
            else -> Unit
        }
        if (cmd == TriggerCommand.START_SHIFT) {
            if (!off) return TriggerRoute.Ignore(SHIFT_RUNNING)
            return when (entry) {
                EntryPoint.APP_BUTTON -> TriggerRoute.StartFromVisibleActivity
                EntryPoint.TILE, EntryPoint.WIDGET, EntryPoint.NOTIFICATION -> TriggerRoute.OpenTrampoline
                EntryPoint.MEDIA_BUTTON, EntryPoint.BOOT -> error("handled above")
            }
        }
        return if (off) TriggerRoute.Ignore(NO_SHIFT) else TriggerRoute.Deliver(cmd)
    }
}

/**
 * Double press (10 §3 T3): a single injected or accidental media key does nothing. The second press
 * must come within [windowMs] of the first; a third press starts a new pair.
 */
class DoublePressDetector(private val windowMs: Long = DEFAULT_WINDOW_MS) {
    private var firstAt: Long? = null

    /** Returns true when [atMs] completes a double press. */
    fun onPress(atMs: Long): Boolean {
        val first = firstAt
        return if (first != null && atMs - first in 0..windowMs) {
            firstAt = null
            true
        } else {
            firstAt = atMs
            false
        }
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 500L
    }
}
