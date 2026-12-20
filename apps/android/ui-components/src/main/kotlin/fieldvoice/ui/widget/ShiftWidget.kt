package fieldvoice.ui.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.glance.Button
import androidx.glance.ButtonDefaults
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.width
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.capture.sdk.trigger.EntryPoint
import fieldvoice.capture.sdk.trigger.TriggerCommand
import fieldvoice.capture.sdk.trigger.TriggerContext
import fieldvoice.capture.sdk.trigger.TriggerPolicy
import fieldvoice.capture.sdk.trigger.TriggerRoute
import fieldvoice.core.model.session.Trigger
import fieldvoice.ui.components.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Home-screen widget (Glance, 08 §8.1, §8.3): the shift status and its buttons.
 *
 * - No shift: **Start shift** opens the SDK's visible trampoline activity (a widget tap may start a
 *   microphone FGS, F11, but the trampoline can also show the permission screen if preflight fails).
 * - In a shift: Record / Stop recording / Stop shift run [ShiftWidgetAction] in the app process, which
 *   hands the command to the running service through [CaptureSdk.handle] (the reducer). Nothing here
 *   starts the service.
 */
class ShiftWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            val shift by CaptureSdk.shift.collectAsState()
            Content(shift.phase)
        }
    }

    @Composable
    private fun Content(phase: UiPhase) {
        val ctx = LocalContext.current
        Column(
            modifier = GlanceModifier.fillMaxSize().background(SURFACE).cornerRadius(20.dp).padding(16.dp),
            verticalAlignment = Alignment.Vertical.CenterVertically,
        ) {
            Text(
                text = ctx.getString(
                    when (phase) {
                        UiPhase.OFF -> R.string.fv_widget_off
                        UiPhase.LISTENING -> R.string.fv_widget_listening
                        UiPhase.RECORDING -> R.string.fv_widget_recording
                        UiPhase.PAUSED -> R.string.fv_widget_paused
                    },
                ),
                style = TextStyle(
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = if (phase == UiPhase.RECORDING) ERROR else ON_SURFACE,
                ),
            )
            Spacer(GlanceModifier.height(12.dp))
            Row(GlanceModifier.fillMaxWidth()) {
                buttons(ctx, phase).forEachIndexed { i, (label, action) ->
                    if (i > 0) Spacer(GlanceModifier.width(8.dp))
                    // Stop shift is the quiet, red-text button; the phase's main action is filled.
                    val stopShift = label == R.string.fv_widget_stop_shift
                    Button(
                        text = ctx.getString(label),
                        onClick = action,
                        modifier = GlanceModifier.defaultWeight().height(48.dp),
                        colors = ButtonDefaults.buttonColors(
                            backgroundColor = if (stopShift) SURFACE_LOWEST else PRIMARY,
                            contentColor = if (stopShift) ERROR else ON_PRIMARY,
                        ),
                    )
                }
            }
        }
    }

    companion object {
        // Field Crew design tokens, light and dark (the widget follows the launcher's night mode).
        private val SURFACE = ColorProvider(day = Color(0xFFE5E9E7), night = Color(0xFF262B2A))
        private val SURFACE_LOWEST = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF0B0F0E))
        private val ON_SURFACE = ColorProvider(day = Color(0xFF181C1C), night = Color(0xFFE0E3E1))
        private val PRIMARY = ColorProvider(day = Color(0xFF005C55), night = Color(0xFF80D5CB))
        private val ON_PRIMARY = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF003733))
        private val ERROR = ColorProvider(day = Color(0xFFBA1A1A), night = Color(0xFFFFB4AB))

        /** The buttons for [phase], each routed by [TriggerPolicy] as the widget entry point. */
        internal fun buttons(context: Context, phase: UiPhase): List<Pair<Int, Action>> = buildList {
            val ctx = TriggerContext(phase)
            fun add(label: Int, command: TriggerCommand) {
                when (TriggerPolicy.route(EntryPoint.WIDGET, command, ctx)) {
                    TriggerRoute.OpenTrampoline -> add(label to actionStartActivity(CaptureSdk.startShiftIntent(context, Trigger.WIDGET)))
                    is TriggerRoute.Deliver -> add(label to actionRunCallback<ShiftWidgetAction>(actionParametersOf(ShiftWidgetAction.COMMAND to command.name)))
                    else -> Unit
                }
            }
            when (phase) {
                UiPhase.OFF -> add(R.string.fv_widget_start_shift, TriggerCommand.START_SHIFT)
                UiPhase.RECORDING -> add(R.string.fv_widget_stop_recording, TriggerCommand.STOP_RECORDING)
                UiPhase.LISTENING, UiPhase.PAUSED -> add(R.string.fv_widget_record, TriggerCommand.RECORD)
            }
            if (phase != UiPhase.OFF) add(R.string.fv_widget_stop_shift, TriggerCommand.STOP_SHIFT)
        }
    }
}

/** A widget button in a running shift: into the service and the reducer, as `trigger = widget`. */
class ShiftWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val command = parameters[COMMAND]?.let { n -> TriggerCommand.entries.firstOrNull { it.name == n } } ?: return
        // Start shift never comes here (it is an activity action), so an OpenTrampoline route is dropped:
        // a background broadcast may not open an activity.
        CaptureSdk.handle(EntryPoint.WIDGET, command)
    }

    companion object {
        val COMMAND = ActionParameters.Key<String>("fieldvoice.widget.command")
    }
}

/** Declared in the manifest; the system binds it for widget updates. */
class ShiftWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ShiftWidget()
}

/** Redraws every placed widget when the shift phase changes. Call once from `Application.onCreate`. */
object ShiftWidgetUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var installed = false

    @Synchronized
    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        scope.launch {
            CaptureSdk.shift.map { it.phase }.distinctUntilChanged().collect {
                runCatching { ShiftWidget().updateAll(app) }
            }
        }
    }
}
