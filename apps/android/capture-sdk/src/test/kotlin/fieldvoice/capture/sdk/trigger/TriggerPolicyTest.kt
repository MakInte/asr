package fieldvoice.capture.sdk.trigger

import fieldvoice.capture.sdk.UiPhase
import fieldvoice.capture.sdk.state.CaptureEvent
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.ReducerFixtures
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.session.ButtonAction
import fieldvoice.core.model.session.ButtonSource
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.Trigger
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import fieldvoice.capture.sdk.trigger.TriggerCommand.RECORD
import fieldvoice.capture.sdk.trigger.TriggerCommand.START_SHIFT
import fieldvoice.capture.sdk.trigger.TriggerCommand.STOP_RECORDING
import fieldvoice.capture.sdk.trigger.TriggerCommand.STOP_SHIFT
import fieldvoice.capture.sdk.trigger.TriggerCommand.TOGGLE_RECORDING
import fieldvoice.capture.sdk.trigger.TriggerCommand.TOGGLE_SHIFT
import fieldvoice.capture.sdk.trigger.TriggerRoute.Deliver
import fieldvoice.capture.sdk.trigger.TriggerRoute.Ignore
import fieldvoice.capture.sdk.trigger.TriggerRoute.OpenTrampoline
import fieldvoice.capture.sdk.trigger.TriggerRoute.PostStartShiftPrompt
import fieldvoice.capture.sdk.trigger.TriggerRoute.StartFromVisibleActivity

/** 08 §8.3 as a table: each entry point × command × shift phase (T2.7). */
class TriggerPolicyTest {
    private val off = TriggerContext(UiPhase.OFF)
    private val idle = TriggerContext(UiPhase.LISTENING)
    private val rec = TriggerContext(UiPhase.RECORDING)
    private val paused = TriggerContext(UiPhase.PAUSED)
    private fun media(phase: UiPhase, enabled: Boolean = true, headset: Boolean = true) = TriggerContext(phase, enabled, headset)

    private fun route(e: EntryPoint, c: TriggerCommand, ctx: TriggerContext) = TriggerPolicy.route(e, c, ctx)

    @Test fun `start shift goes through something visible`() {
        assertEquals(StartFromVisibleActivity, route(EntryPoint.APP_BUTTON, START_SHIFT, off))
        // F11: the tile isn't exempt; widget and notification could be, but share the trampoline for preflight.
        for (e in listOf(EntryPoint.TILE, EntryPoint.WIDGET, EntryPoint.NOTIFICATION)) {
            assertEquals(OpenTrampoline, route(e, START_SHIFT, off), "$e")
            assertEquals(OpenTrampoline, route(e, TOGGLE_SHIFT, off), "$e toggle")
        }
    }

    @Test fun `boot only ever posts the start-shift prompt`() {
        assertEquals(PostStartShiftPrompt, route(EntryPoint.BOOT, START_SHIFT, off))
        for (c in TriggerCommand.entries) for (ctx in listOf(off, idle, rec, paused)) {
            val r = route(EntryPoint.BOOT, c, ctx)
            if (c == START_SHIFT && ctx == off || c == TOGGLE_SHIFT && ctx == off) assertEquals(PostStartShiftPrompt, r)
            else assertEquals(Ignore(TriggerPolicy.BOOT_ONLY_PROMPTS), r, "$c $ctx")
        }
    }

    @Test fun `with no shift nothing but start is routed, so nothing starts the service to deliver a press`() {
        for (e in EntryPoint.entries) for (c in listOf(RECORD, STOP_RECORDING, STOP_SHIFT, TOGGLE_RECORDING)) {
            val r = route(e, c, off.copy(mediaButtonEnabled = true, headsetActive = true))
            assertIs<Ignore>(r, "$e $c")
        }
    }

    @Test fun `in a shift presses are delivered to the running service`() {
        for (e in listOf(EntryPoint.APP_BUTTON, EntryPoint.NOTIFICATION, EntryPoint.WIDGET, EntryPoint.TILE)) {
            for (ctx in listOf(idle, paused, rec)) {
                assertEquals(Deliver(RECORD), route(e, RECORD, ctx))
                assertEquals(Deliver(STOP_RECORDING), route(e, STOP_RECORDING, ctx))
                assertEquals(Deliver(STOP_SHIFT), route(e, STOP_SHIFT, ctx))
                assertEquals(Deliver(STOP_SHIFT), route(e, TOGGLE_SHIFT, ctx), "tile toggles the shift off")
                assertEquals(Ignore(TriggerPolicy.SHIFT_RUNNING), route(e, START_SHIFT, ctx))
            }
            assertEquals(Deliver(RECORD), route(e, TOGGLE_RECORDING, idle))
            assertEquals(Deliver(STOP_RECORDING), route(e, TOGGLE_RECORDING, rec))
        }
    }

    @Test fun `media button is off by default`() {
        assertFalse(TriggerContext(UiPhase.LISTENING).mediaButtonEnabled)
        assertFalse(fieldvoice.capture.sdk.CaptureSdkConfig(fieldvoice.core.model.session.SessionManifest.Tool("t", "0", "x"), consentNoticeVersion = "n1").mediaButtonTrigger)
        for (c in TriggerCommand.entries) for (p in UiPhase.entries) {
            assertEquals(Ignore(TriggerPolicy.MEDIA_BUTTON_DISABLED), route(EntryPoint.MEDIA_BUTTON, c, media(p, enabled = false)), "$c $p")
        }
    }

    @Test fun `media button, when enabled, only toggles recording, with a headset, in a shift`() {
        assertEquals(Deliver(RECORD), route(EntryPoint.MEDIA_BUTTON, TOGGLE_RECORDING, media(UiPhase.LISTENING)))
        assertEquals(Deliver(STOP_RECORDING), route(EntryPoint.MEDIA_BUTTON, TOGGLE_RECORDING, media(UiPhase.RECORDING)))
        assertEquals(Ignore(TriggerPolicy.NO_HEADSET), route(EntryPoint.MEDIA_BUTTON, TOGGLE_RECORDING, media(UiPhase.LISTENING, headset = false)))
        assertEquals(Ignore(TriggerPolicy.NO_SHIFT), route(EntryPoint.MEDIA_BUTTON, TOGGLE_RECORDING, media(UiPhase.OFF)))
        for (c in listOf(START_SHIFT, STOP_SHIFT, TOGGLE_SHIFT)) for (p in UiPhase.entries) {
            assertEquals(Ignore(TriggerPolicy.MEDIA_BUTTON_SHIFT), route(EntryPoint.MEDIA_BUTTON, c, media(p)), "$c $p")
        }
    }

    @Test fun `double press detector`() {
        val d = DoublePressDetector(500)
        assertFalse(d.onPress(1_000))
        assertTrue(d.onPress(1_400))
        assertFalse(d.onPress(1_500), "a third press starts a new pair")
        assertFalse(d.onPress(2_100), "too slow")
        assertTrue(d.onPress(2_600))
        assertFalse(d.onPress(3_000))
        assertFalse(d.onPress(2_900), "clock going backwards is not a double press")
    }

    // ---- the routes, fed to the T2.1 reducer ------------------------------------------------------

    private val reducer = CaptureReducer(CaptureParams(), ReducerFixtures.FixedIds())

    /** What the service sees for a start that came through [route] from [entry]. */
    private fun startEvent(entry: EntryPoint, route: TriggerRoute) = CaptureEvent.StartShift(
        ReducerFixtures.T, entry.trigger,
        fromVisibleUi = route == StartFromVisibleActivity || route == OpenTrampoline,
    )

    @Test fun `every allowed start reaches Starting in the reducer, with its own trigger`() {
        for (e in listOf(EntryPoint.APP_BUTTON, EntryPoint.TILE, EntryPoint.WIDGET, EntryPoint.NOTIFICATION)) {
            val t = reducer.reduce(CaptureModel(), startEvent(e, route(e, START_SHIFT, off)))
            val s = assertIs<CaptureState.Starting>(t.model.state, "$e")
            assertEquals(e.trigger, s.source)
            assertTrue(t.effects.any { it is Effect.StartForeground }, "$e")
        }
    }

    @Test fun `the reducer refuses a tile start that skipped the trampoline, and any media button or boot start`() {
        // Defence in depth (08 §2.4 rows 1–2): even if a path reached the service, these don't start a shift.
        val bad = listOf(
            CaptureEvent.StartShift(ReducerFixtures.T, Trigger.TILE, fromVisibleUi = false),
            CaptureEvent.StartShift(ReducerFixtures.T, Trigger.MEDIA_BUTTON, fromVisibleUi = false),
            CaptureEvent.StartShift(ReducerFixtures.T, Trigger.SYSTEM, fromVisibleUi = false),
        )
        for (e in bad) {
            val t = reducer.reduce(CaptureModel(), e)
            assertEquals(CaptureState.Off, t.model.state, "$e")
            assertTrue(Effect.StopSelf in t.effects, "$e")
            assertTrue(t.effects.none { it is Effect.StartForeground }, "$e")
        }
    }

    @Test fun `delivered presses become reducer events logged with their entry point`() {
        val idleModel = ReducerFixtures.model("idle")
        val sources = mapOf(
            EntryPoint.APP_BUTTON to ButtonSource.APP, EntryPoint.NOTIFICATION to ButtonSource.NOTIFICATION,
            EntryPoint.WIDGET to ButtonSource.WIDGET, EntryPoint.TILE to ButtonSource.TILE,
            EntryPoint.MEDIA_BUTTON to ButtonSource.MEDIA_BUTTON,
        )
        for ((e, src) in sources) {
            val r = route(e, TOGGLE_RECORDING, media(UiPhase.LISTENING))
            assertEquals(Deliver(RECORD), r, "$e")
            val t = reducer.reduce(idleModel, CaptureEvent.RecordNow(ReducerFixtures.T, e.trigger, FramePos(ReducerFixtures.WRITE_POS)))
            assertIs<CaptureState.Recording>(t.model.state, "$e")
            assertTrue(t.effects.contains(Effect.Log(EventBody.Button(src, ButtonAction.RECORD))), "$e: ${t.effects}")
        }
    }
}
