package fieldvoice.sync.result

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The content-free "Report ready" notification (T4.2, 08 §6.6, 10 §2.6). */
@RunWith(RobolectricTestRunner::class)
class ReviewNotifierTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private var inShift = false
    private val notifier = AndroidReviewNotifier(app) { inShift }

    private fun posted(): List<Notification> = shadowOf(nm).allNotifications

    @Test fun `outside a shift it posts a generic notification, private on the lock screen`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.reportsReady(2)
        val n = posted().single()
        assertEquals("2 reports ready for review", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(AndroidReviewNotifier.CHANNEL, n.channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals(AndroidReviewNotifier.PUBLIC_TITLE, assertNotNull(n.publicVersion).extras.getString(Notification.EXTRA_TITLE))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(AndroidReviewNotifier.CHANNEL).importance)
    }

    @Test fun `in a shift, without the permission, or for nothing it stays quiet`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        inShift = true
        notifier.reportsReady(1)
        inShift = false
        notifier.reportsReady(0)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.reportsReady(1)
        assertTrue(posted().isEmpty())
    }
}
