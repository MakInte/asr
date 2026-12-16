package fieldvoice.capture.sdk

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.runtime.RecoveryAlert
import fieldvoice.capture.sdk.state.AlertKind
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.PauseReason
import fieldvoice.capture.sdk.state.ShiftCtx
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.model.ShiftId
import fieldvoice.security.LogcatTelemetry
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T2.10 under Robolectric: every alert is private on the lock screen with a generic public version
 * (10 §2.6, SEC-13); the ongoing status notification stays public (fixed status text, Stop actions);
 * `LogcatTelemetry` writes redacted lines and never hands a raw throwable to `Log`.
 */
@RunWith(RobolectricTestRunner::class)
class LoggingAndLockScreenTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = app.getSystemService(NotificationManager::class.java)

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowLog.clear()
    }

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun assertLockScreenSafe(n: Notification) {
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility, "alert '${n.title()}' must be private on the lock screen")
        val pub = assertNotNull(n.publicVersion, "alert '${n.title()}' needs a public version")
        assertEquals("FieldVoice", pub.title())
        assertEquals("Unlock to see details", pub.text())
        assertTrue(pub.actions.isNullOrEmpty())
        assertNull(pub.contentIntent)
    }

    @Test fun `every alert shows only generic text on the lock screen`() {
        val n = CaptureNotifications(app)
        val posted = mutableListOf<Notification>()
        fun take() = shadowOf(nm).allNotifications.also { posted += it; nm.cancelAll() }
        for (a in RecoveryAlert.entries) {
            assertTrue(n.postRecoveryAlert(a, 42_000))
            take()
        }
        for (k in AlertKind.entries) {
            assertTrue(n.postShiftAlert(k, cancel = false))
            take()
        }
        assertEquals(RecoveryAlert.entries.size + AlertKind.entries.size, posted.size)
        posted.forEach(::assertLockScreenSafe)
        // The private version still has the detail after unlock.
        assertTrue(posted.any { it.title() == "Recording interrupted — saved 0:42 of audio" }, posted.map { it.title() }.toString())
    }

    @Test fun `the ongoing shift notification is public with fixed status text only`() {
        val n = CaptureNotifications(app).also { it.ensureChannel() }
        val idle = CaptureModel(CaptureState.Idle(MonoNanos(1)), shift = ShiftCtx(ShiftId("01JF3Y0A1B2C3D4E5F6G7H8J9K"), MonoNanos(1)))
        for (built in listOf(n.build(idle, 0, 0), n.build(idle, 0, 0, compact = true))) {
            assertEquals(Notification.VISIBILITY_PUBLIC, built.visibility)
            assertTrue(built.title() in setOf("Shift on", "Recording", "Listening paused"), built.title())
            assertTrue(built.text() == null || built.text() == "Tap Record to capture a report", built.text())
            assertFalse(built.actions.isNullOrEmpty(), "Stop shift works from the lock screen")
        }
    }

    @Test fun `on the lock screen only Stop works without unlocking - Record, Resume, Mark urgent and Pause need the user`() {
        val n = CaptureNotifications(app).also { it.ensureChannel() }
        val shift = ShiftCtx(ShiftId("01JF3Y0A1B2C3D4E5F6G7H8J9K"), MonoNanos(1))
        val idle = CaptureModel(CaptureState.Idle(MonoNanos(1)), shift = shift)
        val paused = CaptureModel(CaptureState.Paused(PauseReason.User(null), MonoNanos(1), autoResume = false), shift = shift)
        val recording = CaptureModel(
            CaptureState.Recording(SessionId("01J0000000000000000000000X"), Trigger.WAKE_WORD, FramePos(0), 250, MonoNanos(1), MonoNanos(1), 120_000),
            shift = shift,
        )
        val unlocked = setOf("Stop recording", "Stop shift")
        val seen = mutableSetOf<String>()
        for (built in listOf(n.build(idle, 0, 0), n.build(paused, 0, 0), n.build(recording, 0, 0), n.build(recording, 0, 0, compact = true))) {
            for (a in built.actions) {
                val title = a.title.toString()
                seen += title
                assertEquals(title !in unlocked, a.isAuthenticationRequired, "'$title' authentication")
            }
        }
        assertTrue(seen.containsAll(listOf("Record", "Pause 15 min", "Resume", "Mark urgent", "Stop recording", "Stop shift")), seen.toString())
    }

    @Test fun `LogcatTelemetry writes redacted lines and no raw throwable`() {
        val t = LogcatTelemetry()
        t.event("session_sealed", mapOf("detail" to "seal 01JF3Z8Q4W5X6Y7Z8A9BCDEFGH at lat=37.774929", "chunks" to 3))
        t.error("seal_failed", IOException("open /data/user/0/x/no_backup/sessions/01JF3Z8Q4W5X6Y7Z8A9BCDEFGH/a.flac failed"))
        t.debug("detail", mapOf("token" to "Bearer abc.def"))
        val logs = ShadowLog.getLogsForTag(LogcatTelemetry.TAG)
        assertEquals(listOf(4, 5, 3), logs.map { it.type }) // INFO, WARN, DEBUG (no Log import: checkNoAndroidLog)
        assertEquals("session_sealed detail=seal <id> at lat=<coord> chunks=3", logs[0].msg)
        assertTrue(logs[1].msg.startsWith("seal_failed\njava.io.IOException: open <path> failed"), logs[1].msg)
        assertNull(logs[1].throwable, "the raw throwable (unredacted message) never reaches Log")
        assertEquals("detail token=Bearer <token>", logs[2].msg)
        logs.forEach { assertFalse("01JF3Z8Q" in it.msg || "37.77" in it.msg || "abc.def" in it.msg, it.msg) }
    }

    @Test fun `the SDK logs through the configured telemetry`() {
        val cfg = CaptureSdkConfig(fieldvoice.core.model.session.SessionManifest.Tool("t", "0", "x"), consentNoticeVersion = "n1")
        assertTrue(cfg.telemetry is LogcatTelemetry)
    }
}
