package fieldvoice.capture.sdk

import android.Manifest
import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import androidx.test.rule.ServiceTestRule
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device/emulator skeleton for T1.7 (compile-checked in CI; no device is available yet). Starts the
 * service the way the notification action does, records ~3 s and checks a sealed Session appears.
 * The "Done when" check (a Session captured with the screen locked) is manual on the emulator:
 * Start shift → lock → Record from the notification → wait → Stop recording → unlock → list shows it.
 */
@RunWith(AndroidJUnit4::class)
class CaptureServiceTest {
    @get:Rule val service = ServiceTestRule()

    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun startShiftRecordAndStop() {
        CaptureSdk.configure(app, CaptureSdkConfig(SessionManifest.Tool("test", "0", "utility.v1"), consentNoticeVersion = "test-notice"))
        val before = CaptureSdk.sessions.value.size
        val start = Intent(app, CaptureService::class.java)
            .setAction(CaptureIntents.ACTION_START_SHIFT)
            .putExtra(CaptureIntents.EXTRA_TRIGGER, Trigger.APP_BUTTON.name)
        service.startService(start)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.LISTENING }

        CaptureSdk.recordNow(Trigger.NOTIFICATION)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.RECORDING }
        Thread.sleep(3_000)
        CaptureSdk.stopRecording(Trigger.NOTIFICATION)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
        waitFor { CaptureSdk.sessions.value.size == before + 1 }
        assertEquals("button", CaptureSdk.sessions.value.first().endReason)

        CaptureSdk.stopShift()
        waitFor { CaptureSdk.shift.value.phase == UiPhase.OFF }
    }

    private fun waitFor(timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            assertTrue("timed out", System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }
}
