package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.runtime.RecoveryAlert.PERMISSION_LOST
import fieldvoice.capture.sdk.runtime.RecoveryAlert.RECORDING_INTERRUPTED
import fieldvoice.capture.sdk.runtime.RecoveryAlert.RESTART
import fieldvoice.capture.sdk.runtime.RecoveryAlert.TAP_TO_RESUME
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 08 §2.6's per-state table, as [RecoveryRules] encodes it, and the F6 dismissal rule. */
class RecoveryRulesTest {
    private fun snap(state: String, autoResume: Boolean = false) =
        RecoverySnapshot(state, "01JF3Y0A1B2C3D4E5F6G7H8J9K", autoResume = autoResume, boot = 3, savedUtcMs = 1, savedMonoNs = 1)

    private fun plan(state: String?, exit: ExitKind = ExitKind.KILLED, rebooted: Boolean = false, mic: Boolean = true, autoResume: Boolean = false) =
        RecoveryRules.plan(state?.let { snap(it, autoResume) }, exit, rebooted, mic)

    @Test fun `08 section 2_6 table`() {
        // state, exit, rebooted, mic, autoResume -> shift interrupted?, alert
        val rows = listOf(
            listOf(null, ExitKind.KILLED, false, true, false) to RecoveryPlan.NOTHING,
            listOf("off", ExitKind.KILLED, false, true, false) to RecoveryPlan.NOTHING,
            listOf("starting", ExitKind.KILLED, false, true, false) to RecoveryPlan(true, TAP_TO_RESUME),
            listOf("idle", ExitKind.KILLED, false, true, false) to RecoveryPlan(true, TAP_TO_RESUME),
            listOf("idle", ExitKind.CRASHED, false, true, false) to RecoveryPlan(true, TAP_TO_RESUME),
            listOf("idle", ExitKind.UNKNOWN, false, true, false) to RecoveryPlan(true, TAP_TO_RESUME),
            listOf("idle", ExitKind.USER_STOP, false, true, false) to RecoveryPlan(false, null),
            listOf("recording", ExitKind.KILLED, false, true, false) to RecoveryPlan(true, RECORDING_INTERRUPTED),
            listOf("recording", ExitKind.USER_STOP, false, true, false) to RecoveryPlan(false, null),
            listOf("recording", ExitKind.KILLED, true, true, false) to RecoveryPlan(true, RECORDING_INTERRUPTED),
            listOf("closing", ExitKind.KILLED, false, true, false) to RecoveryPlan(true, TAP_TO_RESUME),
            listOf("finalizing", ExitKind.KILLED, false, true, false) to RecoveryPlan(true, TAP_TO_RESUME),
            listOf("paused", ExitKind.KILLED, false, true, true) to RecoveryPlan(true, TAP_TO_RESUME),
            listOf("paused", ExitKind.KILLED, false, true, false) to RecoveryPlan(true, null),
            listOf("stopping", ExitKind.KILLED, false, true, false) to RecoveryPlan(false, null),
            listOf("idle", ExitKind.KILLED, true, true, false) to RecoveryPlan(true, RESTART),
            listOf("idle", ExitKind.UPDATED, false, true, false) to RecoveryPlan(true, RESTART),
            listOf("idle", ExitKind.PERMISSION_CHANGE, false, false, false) to RecoveryPlan(true, PERMISSION_LOST),
            listOf("recording", ExitKind.PERMISSION_CHANGE, false, false, false) to RecoveryPlan(true, PERMISSION_LOST),
            // A location revoke also kills the process; the mic is still granted, so resuming works.
            listOf("idle", ExitKind.PERMISSION_CHANGE, false, true, false) to RecoveryPlan(true, TAP_TO_RESUME),
        )
        for ((r, want) in rows) {
            val got = plan(r[0] as String?, r[1] as ExitKind, r[2] as Boolean, r[3] as Boolean, r[4] as Boolean)
            assertEquals(want, got, "row $r")
        }
    }

    @Test fun `no outcome ever restarts listening`() {
        // RecoveryPlan has no "start" member: at most a notification whose tap opens a visible screen.
        assertEquals(setOf("shiftInterrupted", "alert"), RecoveryPlan::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet())
    }

    @Test fun `first swipe re-posts a compact notification, the second is respected`() {
        val d = NotificationDismissals()
        assertEquals(NotificationDismissals.Action.REPOST_COMPACT, d.onDismissed())
        assertTrue(!d.hidden)
        assertEquals(NotificationDismissals.Action.HIDE, d.onDismissed())
        assertTrue(d.hidden)
        assertEquals(NotificationDismissals.Action.HIDE, d.onDismissed())
    }
}
