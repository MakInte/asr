package fieldvoice.app.fieldcrew

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * The 08 §9.3 fault matrix on a device (T2.9), in two phases because the fault kills this process:
 * `tools/fault-matrix.sh` runs [arm] (start a shift through the UI and reach the state), applies the
 * fault with adb while [arm] waits (`am kill`/`kill -9`, `cmd activity stop-app`, `pm revoke`,
 * `adb reboot`), then runs [verify] in the next process, which asserts what recovery did: the alert,
 * the sealed Session, and that nothing restarted listening.
 *
 * Arguments (`-e`): `state` idle|recording|paused; `expect_alert` the notification title regex or
 * `none`; `expect_phase` (always `OFF`: recovery never restarts listening).
 *
 * **Compile-checked only**: no emulator or device was available when written. The Samsung OEM-kill row
 * (One UI's own battery killer) is **[HW]** and was not run. The JVM `FaultMatrixTest` in capture-sdk
 * covers every state with an in-process death.
 */
@RunWith(AndroidJUnit4::class)
class FaultMatrixDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private val args = InstrumentationRegistry.getArguments()
    private val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val pkg = app.packageName

    /** Phase 1: reach the state, then wait for the script to kill us (the run ends as a crash). */
    @Test fun arm() {
        assumeTrue("run through tools/fault-matrix.sh", args.getString("phase") == "arm")
        device.wakeUp()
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
        println("FAULT_MATRIX_ARMED")
        SystemClock.sleep(ARM_WAIT_MS)
    }

    /** Phase 2, a new process: startup recovery ran in `Application.onCreate`. */
    @Test fun verify() {
        assumeTrue("run through tools/fault-matrix.sh", args.getString("phase") == "verify")
        assertTrue("startup recovery finished", CaptureSdk.awaitRecovery(TIMEOUT_MS))
        assertEquals("never an auto-restart (08 §2.6 step 5)", UiPhase.OFF, CaptureSdk.shift.value.phase)
        assertFalse("capture service running", shell("dumpsys activity services $pkg").contains("CaptureService"))

        val outcome = CaptureSdk.lastRecovery.value
        assertNotNull("recovery outcome", outcome)
        val expect = args.getString("expect_alert", "none")
        device.openNotification()
        if (expect == "none") {
            assertFalse(device.wait(Until.hasObject(By.text(Pattern.compile("(?i).*(listening stopped|recording interrupted).*"))), 3_000))
        } else {
            assertNotNull("alert '$expect'", device.wait(Until.findObject(By.text(Pattern.compile(expect))), TIMEOUT_MS))
        }
        device.pressBack()
        if (args.getString("state") == "recording") {
            assertTrue("the open Session was sealed", outcome!!.recoveredSessionIds.isNotEmpty())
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
    }
}
