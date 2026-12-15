package fieldvoice.app.fieldcrew

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.UiPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * The 08 §9.3 fault matrix on a device (T2.9), in two phases because the fault kills this process:
 * `tools/fault-matrix.sh` runs [arm] (start a shift through the UI and reach the state), applies the
 * fault with adb while [arm] waits (`am kill`/`kill -9`, `cmd activity stop-app`, `pm revoke`,
 * `adb reboot`, reinstalling the app), then runs [verify] in the next process, which asserts what recovery did: the alert,
 * the sealed Session, and that nothing restarted listening.
 *
 * Arguments (`-e`): `state` idle|recording|paused; `expect_alert` the notification title regex or
 * `none`; `recovered_by` `self` or `receiver` (update/reboot rows, see [verify]); `tap_start` `true` to tap the alert's Start shift and check listening starts.
 *
 * Run on a Pixel 7a emulator (API 37) except the `reboot` rows. The Samsung OEM-kill row (One UI's own
 * battery killer) is **[HW]** and was not run. The JVM `FaultMatrixTest` in capture-sdk
 * covers every state with an in-process death.
 */
@RunWith(AndroidJUnit4::class)
class FaultMatrixDeviceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val pkg = app.packageName

    /**
     * Granted by hand, not with `GrantPermissionRule`: in [verify] the rule would race startup recovery
     * (which runs off the main thread and reads the mic grant) and hide the mic-revoke row's alert.
     */
    private fun grantPermissions() {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        PERMISSIONS.forEach { ui.grantRuntimePermission(pkg, it) }
    }

    /** Phase 1: reach the state, then wait for the script to kill us (the run ends as a crash). */
    @Test fun arm() {
        assumeTrue("run through tools/fault-matrix.sh", args.getString("phase") == "arm")
        grantPermissions()
        device.wakeUp()
        device.pressBack() // a shade a previous row left open
        device.pressHome()
        // Earlier rows' alerts: the verify phase reads the shade.
        app.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        OnboardedDevice.complete(app)
        launchApp()
        device.wait(Until.findObject(By.pkg(pkg).text("Start shift")), TIMEOUT_MS)!!.click()
        waitPhase(UiPhase.LISTENING)
        when (args.getString("state", "idle")) {
            "recording" -> {
                CaptureSdk.recordNow()
                waitPhase(UiPhase.RECORDING)
                SystemClock.sleep(35_000) // a released 30 s chunk plus an open part
            }
            "paused" -> Unit // a user pause needs a UI control (M4); the script uses `cmd media` instead
            else -> SystemClock.sleep(2_000)
        }
        println("FAULT_MATRIX_ARMED ${args.getString("token", "")}")
        SystemClock.sleep(ARM_WAIT_MS)
    }

    /** Phase 2, a new process: startup recovery ran in `Application.onCreate`. */
    @Test fun verify() {
        assumeTrue("run through tools/fault-matrix.sh", args.getString("phase") == "verify")
        assertTrue("startup recovery finished", CaptureSdk.awaitRecovery(TIMEOUT_MS))
        grantPermissions()
        assertEquals("never an auto-restart (08 §2.6 step 5)", UiPhase.OFF, CaptureSdk.shift.value.phase)
        assertFalse("capture service running", shell("dumpsys activity services $pkg").contains("CaptureService"))

        // After an update or a reboot, MY_PACKAGE_REPLACED / BOOT_COMPLETED start the app first and that
        // process runs recovery; `am instrument` then force-stops it, so this process's own outcome is
        // only a user stop of an already recovered shift. The script waits for that recovery; here only
        // the shade tells what it did.
        val ownRecovery = args.getString("recovered_by", "self") == "self"
        val outcome = CaptureSdk.lastRecovery.value
        assertNotNull("recovery outcome", outcome)
        val expect = args.getString("expect_alert", "none")
        if (ownRecovery) {
            if (expect == "none") assertFalse("no alert posted (${outcome!!.plan.alert})", outcome.alertPosted)
            else assertTrue("alert posted (${outcome!!.plan.alert})", outcome.alertPosted)
        }
        device.openNotification()
        try {
            if (expect == "none") {
                assertFalse(device.wait(Until.hasObject(By.pkg("com.android.systemui").text(Pattern.compile("(?i).*(listening stopped|recording interrupted|interrupted by restart).*"))), 3_000))
            } else {
                assertNotNull("alert '$expect'", device.wait(Until.findObject(By.pkg("com.android.systemui").text(Pattern.compile(expect))), TIMEOUT_MS))
            }
            if (args.getString("tap_start") == "true") {
                // The alert's Start shift goes through the visible trampoline (F11, F12) and starts listening.
                val start = device.wait(Until.findObject(By.pkg("com.android.systemui").text(Pattern.compile("(?i)start shift"))), TIMEOUT_MS)
                assertNotNull("the alert's Start shift action", start)
                start!!.click()
                waitPhase(UiPhase.LISTENING)
                CaptureSdk.stopShift()
                waitPhase(UiPhase.OFF)
            }
        } finally {
            device.pressBack()
        }
        if (ownRecovery && args.getString("state") == "recording") {
            assertTrue("the open Session was sealed", outcome!!.recoveredSessionIds.isNotEmpty())
        }
        if (args.getString("state") == "recording") {
            SystemClock.sleep(1_000)
            assertTrue("sealed Session listed", CaptureSdk.sessions.value.isNotEmpty())
        }
    }

    private fun launchApp() {
        val i = checkNotNull(app.packageManager.getLaunchIntentForPackage(pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        app.startActivity(i)
        assertTrue(device.wait(Until.hasObject(By.pkg(pkg).depth(0)), TIMEOUT_MS))
    }

    private fun waitPhase(phase: UiPhase) {
        val end = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (CaptureSdk.shift.value.phase != phase) {
            assertTrue("phase is ${CaptureSdk.shift.value.phase}, expected $phase", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun shell(cmd: String): String = device.executeShellCommand(cmd)

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val ARM_WAIT_MS = 120_000L
        val PERMISSIONS = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION)
    }
}
