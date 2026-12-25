package fieldvoice.capture.sdk

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.state.ReducerFixtures
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** F10 under Robolectric (API 36): the shift notification asks for promotion only while Recording. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveUpdateTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val n = CaptureNotifications(app).also { it.ensureChannel() }

    private fun built(state: String, compact: Boolean = false) = n.build(ReducerFixtures.model(state), 10_000, 1_000_000_000, compact)

    @Test fun `only Recording asks to be a Live Update`() {
        for (s in listOf("rec", "rec_endcand", "rec_warned")) {
            assertTrue(NotificationCompat.isRequestPromotedOngoing(built(s)), s)
        }
        for (s in listOf("idle", "closing", "paused_user", "finalizing")) {
            assertFalse(NotificationCompat.isRequestPromotedOngoing(built(s)), s)
        }
        assertFalse(NotificationCompat.isRequestPromotedOngoing(built("rec", compact = true)), "compact re-post")
    }

    @Test fun `the recording notification has what promotion requires`() {
        val r = built("rec")
        assertTrue(r.flags and Notification.FLAG_ONGOING_EVENT != 0, "ongoing")
        assertEquals("Recording", r.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertFalse(r.extras.getBoolean(Notification.EXTRA_COLORIZED), "colorized")
        assertNull(r.contentView, "custom content view")
        assertTrue(r.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER), "the chip shows the recording time")
        val channel = app.getSystemService(NotificationManager::class.java).getNotificationChannel(CaptureNotifications.CHANNEL_CAPTURE)
        assertTrue(channel.importance > NotificationManager.IMPORTANCE_MIN)
        // Notification.hasPromotableCharacteristics() is behind a feature flag Robolectric leaves off:
        // the platform's own check runs on the emulator (LiveUpdateOnDeviceTest).
    }
}
