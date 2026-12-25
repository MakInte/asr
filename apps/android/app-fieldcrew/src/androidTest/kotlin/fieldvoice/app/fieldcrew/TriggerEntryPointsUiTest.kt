package fieldvoice.app.fieldcrew

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.ShiftTileService
import fieldvoice.capture.sdk.SystemEventsReceiver
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.ui.widget.ShiftWidgetReceiver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * One UiAutomator test per trigger entry point (T2.7, 08 §8.3). Each drives the real system UI and
 * checks the press reaches the T2.1 reducer (through `CaptureSdk.shift`), and that the background
 * paths (boot, media button) never start a shift on their own.
 *
 * Run on a Pixel 7a emulator (API 37). Needs a launcher that supports pinned widgets (Pixel Launcher)
 * and API 33+ for `cmd statusbar click-tile`.
 */
@RunWith(AndroidJUnit4::class)
class TriggerEntryPointsUiTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val pkg = app.packageName

    @Before fun setUp() {
        device.wakeUp()
        // T2.8's onboarding gate precedes the home screen and every Start shift path.
        OnboardedDevice.complete(app)
        stopShiftIfRunning()
    }

    @After fun tearDown() {
        stopShiftIfRunning()
        device.pressHome()
    }

    // ---- app button ---------------------------------------------------------------------------------

    @Test fun appButtonStartsRecordsAndStops() {
        launchApp()
        click(By.pkg(pkg).text("Start shift"))
        waitPhase(UiPhase.LISTENING)
        click(By.pkg(pkg).text("Record"))
        waitPhase(UiPhase.RECORDING)
        click(By.pkg(pkg).text("Stop recording"))
        waitPhase(UiPhase.LISTENING)
        click(By.pkg(pkg).text("Stop shift"))
        waitPhase(UiPhase.OFF)
    }

    // ---- notification actions ----------------------------------------------------------------------

    @Test fun notificationActionsRecordAndStopWithTheAppInTheBackground() {
        launchApp()
        click(By.pkg(pkg).text("Start shift"))
        waitPhase(UiPhase.LISTENING)
        device.pressHome()

        device.openNotification()
        click(systemUi("Record"))
        waitPhase(UiPhase.RECORDING)
        device.openNotification()
        click(systemUi("Stop recording"))
        waitPhase(UiPhase.LISTENING)
        device.openNotification()
        click(systemUi("Stop shift"))
        waitPhase(UiPhase.OFF)
    }

    // ---- Quick Settings tile (through the trampoline, F11) ------------------------------------------

    @Test fun quickSettingsTileStartsThroughTheTrampolineAndStops() {
        val tile = ComponentName(app, ShiftTileService::class.java).flattenToString()
        shell("cmd statusbar add-tile $tile")
        device.pressHome()

        shell("cmd statusbar click-tile $tile")
        waitPhase(UiPhase.LISTENING)
        // The trampoline finished itself: nothing of ours is left on screen.
        assertTrue(device.wait(Until.gone(By.pkg(pkg)), TIMEOUT_MS))

        shell("cmd statusbar click-tile $tile")
        waitPhase(UiPhase.OFF)
        shell("cmd statusbar remove-tile $tile")
    }

    // ---- Glance widget ------------------------------------------------------------------------------

    @Test fun widgetStartsTheShiftAndRecords() {
        launchApp()
        val provider = ComponentName(app, ShiftWidgetReceiver::class.java)
        val awm = AppWidgetManager.getInstance(app)
        if (awm.getAppWidgetIds(provider).isEmpty()) {
            assertTrue("launcher can't pin widgets", awm.isRequestPinAppWidgetSupported)
            instrumentation.runOnMainSync { awm.requestPinAppWidget(provider, null, null) }
            click(By.text(Pattern.compile("(?i)add( to home screen| automatically)?")))
            device.wait(Until.hasObject(By.text("Shift off")), TIMEOUT_MS)
        }
        device.pressHome()

        click(By.text("Start shift"))
        waitPhase(UiPhase.LISTENING)
        // The trampoline finishes itself. No Home press here: on a launcher already in front, Home
        // jumps to the default page, and the pinned widget may sit on another one. (The widget's views
        // report this app's package, so `Until.gone(By.pkg(pkg))` can't tell the trampoline left.)
        click(By.text("Record"))
        waitPhase(UiPhase.RECORDING)
        click(By.text("Stop recording"))
        waitPhase(UiPhase.LISTENING)
        click(By.text("Stop shift"))
        waitPhase(UiPhase.OFF)
    }

    // ---- boot receiver (F12) ------------------------------------------------------------------------

    /**
     * The receiver itself never starts capture. Since T2.9 the "Shift interrupted by restart" prompt
     * comes from startup recovery in the *new* process (the recovery snapshot, `ApplicationExitInfo`),
     * which an in-process test can't produce: `tools/fault-matrix.sh`'s `update` row reinstalls the app
     * mid-shift and its verify phase taps that prompt's Start shift.
     */
    @Test fun restartBroadcastNeverStartsCapture() {
        // An app update in the same boot; BOOT_COMPLETED itself can't be sent from a test.
        SystemEventsReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        SystemClock.sleep(1_000)
        assertEquals("the receiver must not start capture", UiPhase.OFF, CaptureSdk.shift.value.phase)
    }

    // ---- media button (off by default) ---------------------------------------------------------------

    @Test fun mediaButtonDoublePressDoesNothingByDefault() {
        launchApp()
        click(By.pkg(pkg).text("Start shift"))
        waitPhase(UiPhase.LISTENING)
        val am = app.getSystemService(AudioManager::class.java)
        repeat(2) {
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                am.dispatchMediaKeyEvent(KeyEvent(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0))
            }
        }
        SystemClock.sleep(2_000)
        assertEquals("media-button trigger is off by default", UiPhase.LISTENING, CaptureSdk.shift.value.phase)
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private fun launchApp() {
        val i = checkNotNull(app.packageManager.getLaunchIntentForPackage(pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        app.startActivity(i)
        assertTrue(device.wait(Until.hasObject(By.pkg(pkg).depth(0)), TIMEOUT_MS))
    }

    private fun systemUi(text: String): BySelector = By.pkg("com.android.systemui").text(Pattern.compile("(?i)${Pattern.quote(text)}"))

    private fun click(selector: BySelector) {
        // Compose may recompose between find and click (StaleObjectException): find again.
        repeat(3) { attempt ->
            val o: UiObject2? = device.wait(Until.findObject(selector), TIMEOUT_MS)
            if (o == null) {
                // What was on screen instead, for the test log.
                val dump = java.io.ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }.toString()
                println("UI_DUMP not found: $selector\n$dump")
            }
            assertNotNull("not found: $selector", o)
            try {
                o!!.click()
                return
            } catch (e: androidx.test.uiautomator.StaleObjectException) {
                if (attempt == 2) throw e
            }
        }
    }

    private fun waitPhase(phase: UiPhase, timeoutMs: Long = TIMEOUT_MS) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (CaptureSdk.shift.value.phase != phase) {
            assertTrue("phase is ${CaptureSdk.shift.value.phase}, expected $phase", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun stopShiftIfRunning() {
        if (CaptureSdk.shift.value.phase != UiPhase.OFF) {
            CaptureSdk.stopShift()
            waitPhase(UiPhase.OFF)
        }
    }

    private fun shell(cmd: String): String = device.executeShellCommand(cmd)

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
