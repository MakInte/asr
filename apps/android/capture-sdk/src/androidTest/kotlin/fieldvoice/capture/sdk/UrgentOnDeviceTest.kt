package fieldvoice.capture.sdk

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T3.6 on a device: the real service, recorder, Room and notification.
 *
 * - The Hazard button starts a report with the urgent hint: `open.json` and the Room row say so at once,
 *   the open Session's events (with `urgent_hint`) are readable while it records (the encrypted log
 *   isn't), and the sealed manifest keeps the hint.
 * - A plain report shows "Mark urgent" on its notification; tapping it marks the report urgent, the
 *   row is unacknowledged again (the next upload run re-opens it with the hint), and the notification
 *   then says it is sending instead of offering the action.
 *
 * The server side (the late hint, partial events) runs against the API's own tests and the JVM
 * uploader tests; this process has no upload client.
 */
@RunWith(AndroidJUnit4::class)
class UrgentOnDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before fun startShift() {
        CaptureSdk.configure(app, CaptureSdkConfig(SessionManifest.Tool("test", "0", "utility.v1"), consentNoticeVersion = "test-notice"))
        val start = Intent(app, CaptureService::class.java)
            .setAction(CaptureIntents.ACTION_START_SHIFT)
            .putExtra(CaptureIntents.EXTRA_TRIGGER, Trigger.APP_BUTTON.name)
            .putExtra(CaptureIntents.EXTRA_FROM_VISIBLE_UI, true)
        app.startForegroundService(start)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
    }

    @After fun stopShift() {
        CaptureSdk.stopShift()
        waitFor { CaptureSdk.shift.value.phase == UiPhase.OFF }
    }

    @Test fun theHazardButtonRecordsAnUrgentReport() {
        CaptureSdk.hazard()
        waitFor { CaptureSdk.shift.value.phase == UiPhase.RECORDING }
        val shift = CaptureSdk.shift.value
        assertTrue("the home screen shows it is urgent", shift.urgent)
        val sid = SessionId(checkNotNull(shift.sessionId))
        val rt = CaptureSdk.runtime()
        assertEquals(true, rt.store.readOpen(sid)?.urgentHint)
        waitFor { row(sid.value)?.urgentHint == true }

        Thread.sleep(1_500)
        val live = String(checkNotNull(serviceLive(sid.value)) { "no live events while recording" })
        assertTrue("urgent_hint in the live events: $live", "\"type\":\"urgent_hint\"" in live)
        assertTrue("session_start in the live events", "\"type\":\"session_start\"" in live)

        waitFor { notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == app.getString(R.string.fv_notif_urgent_text) }
        assertFalse("no Mark urgent once urgent", actionTitles().contains(app.getString(R.string.fv_action_mark_urgent)))

        CaptureSdk.stopRecording()
        waitFor { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
        waitFor { rt.store.readManifest(sid) != null }
        assertEquals(true, rt.store.readManifest(sid)?.urgentHint)
        assertEquals(null, serviceLive(sid.value))
    }

    @Test fun markUrgentOnTheNotificationMarksThePlainReport() {
        CaptureSdk.recordNow(Trigger.APP_BUTTON)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.RECORDING }
        val sid = checkNotNull(CaptureSdk.shift.value.sessionId)
        assertFalse(CaptureSdk.shift.value.urgent)
        waitFor { actionTitles().contains(app.getString(R.string.fv_action_mark_urgent)) }

        val n = checkNotNull(notification())
        val mark = n.actions.single { it.title.toString() == app.getString(R.string.fv_action_mark_urgent) }
        mark.actionIntent.send()
        waitFor { CaptureSdk.shift.value.urgent }
        waitFor { row(sid)?.urgentHint == true }
        assertFalse("the next upload run re-opens with the hint", row(sid)!!.serverAcked)
        waitFor { !actionTitles().contains(app.getString(R.string.fv_action_mark_urgent)) }

        CaptureSdk.stopRecording()
        waitFor { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
        val m = CaptureSdk.runtime().store.let { s -> waitFor { s.readManifest(SessionId(sid)) != null }; s.readManifest(SessionId(sid)) }
        assertNotNull(m)
        assertEquals(true, m!!.urgentHint)
    }

    private fun row(id: String) = runBlocking { CaptureSdk.runtime().uploads.repo.get(id) }

    /** The running service's in-memory copy of a Session's events (what the uploader sends). */
    private fun serviceLive(id: String): ByteArray? {
        val f = CaptureSdk::class.java.getDeclaredField("service").apply { isAccessible = true }
        return (f.get(CaptureSdk) as? CaptureService)?.liveEvents(id)
    }

    private fun notification(): Notification? =
        app.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == CaptureNotifications.NOTIFICATION_ID }?.notification

    private fun actionTitles(): List<String> = notification()?.actions.orEmpty().map { it.title.toString() }

    private fun waitFor(timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            assertTrue("timed out; shift=${CaptureSdk.shift.value}", System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }
}
