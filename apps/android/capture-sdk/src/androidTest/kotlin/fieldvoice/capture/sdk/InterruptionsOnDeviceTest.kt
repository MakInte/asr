package fieldvoice.capture.sdk

import android.Manifest
import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T3.5 on a device: the real service, recorder and audio-mode listener.
 *
 * - A call: this process takes `MODE_IN_COMMUNICATION` (a VoIP call, 08 §2.5 E1). The capture layer's
 *   mode listener must report it, the reducer must seal the report and pause, and resume when the
 *   mode goes back. A cellular call (`adb emu gsm call`) goes through the same listener.
 * - The system mic toggle (`cmd sensor_privacy`, E2): on Android 17 the platform silences our client
 *   (`isClientSilenced`) rather than handing us zeros, with no other app recording. Listening must
 *   pause as blocked (not "another app") and come back when the toggle is turned off. The toggle is
 *   always turned off again afterwards.
 */
@RunWith(AndroidJUnit4::class)
class InterruptionsOnDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val audio = app.getSystemService(AudioManager::class.java)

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
        audio.mode = AudioManager.MODE_NORMAL
        shell("cmd sensor_privacy disable 0 microphone")
        CaptureSdk.stopShift()
        waitFor { CaptureSdk.shift.value.phase == UiPhase.OFF }
    }

    @Test fun aCallSealsTheReportPausesAndResumesWhenItEnds() {
        val before = CaptureSdk.sessions.value.size
        CaptureSdk.recordNow(Trigger.APP_BUTTON)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.RECORDING }
        Thread.sleep(2_000)

        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        assumeTrue("the platform refused the call mode", audio.mode == AudioManager.MODE_IN_COMMUNICATION)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.PAUSED }
        assertEquals("phone_call", CaptureSdk.shift.value.pauseReason)
        waitFor { CaptureSdk.sessions.value.size == before + 1 }
        assertEquals("phone_call", CaptureSdk.sessions.value.first().endReason)

        Thread.sleep(4_000) // the call's silence must not read as a blocked mic
        assertEquals("phone_call", CaptureSdk.shift.value.pauseReason)

        audio.mode = AudioManager.MODE_NORMAL
        waitFor { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
        CaptureSdk.recordNow(Trigger.APP_BUTTON)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.RECORDING }
        CaptureSdk.stopRecording(Trigger.APP_BUTTON)
        waitFor { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
    }

    @Test fun theSystemMicToggleBlocksListeningUntilTurnedOff() {
        assumeTrue("no system mic toggle before Android 12", Build.VERSION.SDK_INT >= 31)
        val out = shell("cmd sensor_privacy enable 0 microphone")
        println("sensor_privacy enable: '$out'")
        waitFor(15_000) { CaptureSdk.shift.value.phase == UiPhase.PAUSED }
        val reason = CaptureSdk.shift.value.pauseReason
        println("mic toggle paused as: $reason")
        // Android 12+ silences the client (no zeros reach us) and no other app records: told as blocked.
        assertEquals("mic_blocked", reason)

        shell("cmd sensor_privacy disable 0 microphone")
        waitFor(15_000) { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
    }

    private fun shell(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText().trim()
    }

    private fun waitFor(timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            assertTrue("timed out; shift=${CaptureSdk.shift.value}", System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }
}
