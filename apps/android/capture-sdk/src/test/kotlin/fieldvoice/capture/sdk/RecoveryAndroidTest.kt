package fieldvoice.capture.sdk

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.runtime.CaptureController
import fieldvoice.capture.sdk.runtime.ExitKind
import fieldvoice.capture.sdk.runtime.RecoveryAlert
import fieldvoice.capture.sdk.runtime.RecoverySnapshot
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.PauseReason
import fieldvoice.capture.sdk.state.ShiftCtx
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.Trigger
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowActivityManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Android half of T2.9 under Robolectric: the SharedPreferences snapshot, `ApplicationExitInfo`
 * classification (F8), the recovery notifications (their taps open a visible screen, never the
 * service), and the ongoing notification's delete intent and compact re-post (F6).
 */
@RunWith(RobolectricTestRunner::class)
class RecoveryAndroidTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val am get() = app.getSystemService(ActivityManager::class.java)

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test fun `the snapshot survives a new store instance, heartbeats, and clears only its own save`() {
        val s = RecoverySnapshot("recording", "01JF3Y0A1B2C3D4E5F6G7H8J9K", "01JF3Z8Q4K7M2N5P8R1S3T6V9W", boot = 7, savedUtcMs = 10, savedMonoNs = 20)
        PrefsSnapshotStore(app).save(s)
        PrefsSnapshotStore(app).heartbeat(30, 40)
        val loaded = PrefsSnapshotStore(app).load()!!
        assertEquals(s.copy(heartbeatUtcMs = 30, heartbeatMonoNs = 40), loaded)
        assertFalse(PrefsSnapshotStore(app).clearIf(s.copy(savedUtcMs = 11)), "a newer save stays")
        assertTrue(PrefsSnapshotStore(app).clearIf(s))
        assertNull(PrefsSnapshotStore(app).load())
        PrefsSnapshotStore(app).heartbeat(50, 60)
        assertNull(PrefsSnapshotStore(app).load(), "a heartbeat never creates a snapshot")
    }

    @Test fun `snapshot of a model`() {
        val m = CaptureModel(CaptureState.Paused(fieldvoice.capture.sdk.state.PauseReason.PhoneCall, MonoNanos(5), autoResume = true), shift = ShiftCtx(ShiftId("01JF3Y0A1B2C3D4E5F6G7H8J9K"), MonoNanos(1)))
        val s = RecoverySnapshot.of(m, boot = 3, utcMs = 9, monoNs = 8)
        assertEquals("paused", s.state)
        assertTrue(s.autoResume)
        assertEquals("phone_call", s.pauseReason)
        assertEquals("01JF3Y0A1B2C3D4E5F6G7H8J9K", s.shiftId)
    }

    private fun exit(reason: Int, ts: Long) = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
        .setProcessName(app.packageName).setReason(reason).setTimestamp(ts).build()

    @Test fun `ApplicationExitInfo - Task Manager stop is a user stop (F8), each record handled once`() {
        val store = PrefsSnapshotStore(app)
        assertEquals(ExitKind.UNKNOWN, ExitReasons.lastExit(app, store), "no record")
        shadowOf(am).addApplicationExitInfo(exit(ApplicationExitInfo.REASON_LOW_MEMORY, 1_000))
        shadowOf(am).addApplicationExitInfo(exit(ApplicationExitInfo.REASON_USER_REQUESTED, 2_000))
        assertEquals(ExitKind.USER_STOP, ExitReasons.lastExit(app, store), "the newest record")
        assertEquals(ExitKind.UNKNOWN, ExitReasons.lastExit(app, store), "already handled")
        shadowOf(am).addApplicationExitInfo(exit(ApplicationExitInfo.REASON_PERMISSION_CHANGE, 3_000))
        assertEquals(ExitKind.PERMISSION_CHANGE, ExitReasons.lastExit(app, store))
    }

    @Test fun `exit reasons are classified as 08 section 2_6 step 1`() {
        assertEquals(ExitKind.USER_STOP, ExitReasons.classify(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertEquals(ExitKind.USER_STOP, ExitReasons.classify(ApplicationExitInfo.REASON_USER_STOPPED))
        assertEquals(ExitKind.PERMISSION_CHANGE, ExitReasons.classify(ApplicationExitInfo.REASON_PERMISSION_CHANGE))
        for (r in listOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_OTHER, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE)) {
            assertEquals(ExitKind.KILLED, ExitReasons.classify(r))
        }
        for (r in listOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR)) {
            assertEquals(ExitKind.CRASHED, ExitReasons.classify(r))
        }
        assertEquals(ExitKind.UPDATED, ExitReasons.classify(16))
    }

    @Test fun `tap to resume and recording interrupted open the visible trampoline, never the service`() {
        val n = CaptureNotifications(app)
        assertTrue(n.postRecoveryAlert(RecoveryAlert.RECORDING_INTERRUPTED, 42_300))
        val posted = shadowOf(nm).allNotifications.single()
        assertEquals(CaptureNotifications.CHANNEL_ALERTS, posted.channelId)
        assertEquals("Recording interrupted — saved 0:42 of audio", shadowOf(posted).contentTitle.toString())
        val tap = shadowOf(posted.contentIntent)
        assertTrue(tap.isActivityIntent && tap.isImmutable)
        assertEquals(ComponentName(app, StartShiftTrampolineActivity::class.java), tap.savedIntent.component)
        assertEquals(Trigger.NOTIFICATION, CaptureIntents.trampolineSource(tap.savedIntent))
        assertNull(shadowOf(app).nextStartedService, "recovery starts nothing")

        assertTrue(n.postRecoveryAlert(RecoveryAlert.TAP_TO_RESUME, null))
        assertEquals("Listening stopped", shadowOf(shadowOf(nm).allNotifications.single()).contentTitle.toString(), "one alert at a time")
        assertTrue(n.postRecoveryAlert(RecoveryAlert.RESTART, null))
        assertNotNull(shadowOf(nm).getNotification(CaptureNotifications.PROMPT_ID))
        assertTrue(n.postRecoveryAlert(RecoveryAlert.PERMISSION_LOST, null))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun `alerts are not shown when notifications are off`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(CaptureNotifications(app).postRecoveryAlert(RecoveryAlert.TAP_TO_RESUME, null))
        assertEquals(0, shadowOf(nm).allNotifications.size)
    }

    @Test fun `the ongoing notification reports a swipe, and the compact re-post keeps only Stop shift (F6)`() {
        val n = CaptureNotifications(app).also { it.ensureChannel() }
        val idle = CaptureModel(CaptureState.Idle(MonoNanos(1)), shift = ShiftCtx(ShiftId("01JF3Y0A1B2C3D4E5F6G7H8J9K"), MonoNanos(1)))
        val full = n.build(idle, 0, 0)
        val del = shadowOf(full.deleteIntent)
        assertTrue(del.isServiceIntent && del.isImmutable)
        assertEquals(CaptureIntents.ACTION_NOTIFICATION_DISMISSED, del.savedIntent.action)
        assertEquals(
            listOf(CaptureIntents.ACTION_RECORD, CaptureIntents.ACTION_PAUSE, CaptureIntents.ACTION_STOP_SHIFT),
            full.actions.map { shadowOf(it.actionIntent).savedIntent.action },
        )
        val compact = n.build(idle, 0, 0, compact = true)
        assertEquals(listOf(CaptureIntents.ACTION_STOP_SHIFT), compact.actions.map { shadowOf(it.actionIntent).savedIntent.action })
        assertNotNull(compact.deleteIntent)
        assertTrue(CaptureIntents.ACTION_START_SHIFT !in CaptureIntents.NOTIFICATION_ACTIONS)
    }

    @Test fun `a paused notification says why, and offers Resume only where a tap resumes (T3_5)`() {
        val n = CaptureNotifications(app).also { it.ensureChannel() }
        val shift = ShiftCtx(ShiftId("01JF3Y0A1B2C3D4E5F6G7H8J9K"), MonoNanos(1))
        fun actions(p: CaptureState.Paused) = n.build(CaptureModel(p, shift = shift), 0, 0).actions.map { shadowOf(it.actionIntent).savedIntent.action }
        fun text(p: CaptureState.Paused) = n.build(CaptureModel(p, shift = shift), 0, 0).extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
        val user = CaptureState.Paused(PauseReason.User(MonoNanos(15 * 60_000_000_000L)), MonoNanos(0), MonoNanos(15 * 60_000_000_000L), autoResume = true)
        val call = CaptureState.Paused(PauseReason.PhoneCall, MonoNanos(0), autoResume = true)
        assertEquals(listOf(CaptureIntents.ACTION_RESUME, CaptureIntents.ACTION_RECORD, CaptureIntents.ACTION_STOP_SHIFT), actions(user))
        assertEquals(listOf(CaptureIntents.ACTION_RECORD, CaptureIntents.ACTION_STOP_SHIFT), actions(call))
        assertTrue(text(user)!!.startsWith("Resumes at "), text(user))
        assertEquals("Paused for a call. Resumes when it ends.", text(call))
        val resume = shadowOf(n.build(CaptureModel(user, shift = shift), 0, 0).actions[0].actionIntent)
        assertTrue(resume.isServiceIntent && resume.isImmutable)
    }

    @Test fun `in-shift alerts open the app and can be cancelled`() {
        val n = CaptureNotifications(app)
        assertTrue(n.postShiftAlert(fieldvoice.capture.sdk.state.AlertKind.MIC_BLOCKED, cancel = false))
        assertEquals(1, shadowOf(nm).allNotifications.size)
        assertTrue(n.postShiftAlert(fieldvoice.capture.sdk.state.AlertKind.MIC_BLOCKED, cancel = true))
        assertEquals(0, shadowOf(nm).allNotifications.size)
        @Suppress("UNUSED_VARIABLE") val unused: Class<CaptureController> = CaptureController::class.java
    }
}
