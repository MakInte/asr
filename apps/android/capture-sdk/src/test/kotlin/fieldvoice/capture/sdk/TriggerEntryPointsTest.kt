package fieldvoice.capture.sdk

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.runtime.RecoverySnapshot
import fieldvoice.capture.sdk.trigger.EntryPoint
import fieldvoice.capture.sdk.trigger.TriggerCommand
import fieldvoice.capture.sdk.trigger.TriggerPolicy
import fieldvoice.capture.sdk.trigger.TriggerRoute
import fieldvoice.core.model.session.Trigger
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Android side of the trigger entry points (T2.7) under Robolectric: the boot receiver only posts
 * "Start shift" (F12), the trampoline starts the shift from a visible activity (F11), and none of the
 * background paths starts `CaptureService`. UiAutomator tests in app-fieldcrew cover the same on a device.
 */
@RunWith(RobolectricTestRunner::class)
class TriggerEntryPointsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val defaultStarter = StartShiftTrampolineActivity.starter

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
    }

    @After fun tearDown() {
        StartShiftTrampolineActivity.starter = defaultStarter
    }

    private fun boot(action: String = Intent.ACTION_BOOT_COMPLETED) = SystemEventsReceiver().onReceive(app, Intent(action))

    private fun markShift(bootCount: Int) {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, bootCount)
        PrefsSnapshotStore(app).save(
            RecoverySnapshot("idle", "01JF3Y0A1B2C3D4E5F6G7H8J9K", boot = bootCount, savedUtcMs = 1_800_000_000_000, savedMonoNs = 1_000_000_000),
        )
    }

    private fun snapshotBoot() = PrefsSnapshotStore(app).load()?.boot

    private fun assertNoServiceStarted() = assertNull(shadowOf(app).nextStartedService, "a background trigger started a service")

    // ---- boot receiver (F12) ------------------------------------------------------------------------

    @Test fun `reboot mid-shift posts Start shift, which opens the trampoline, and starts nothing`() {
        markShift(6)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        boot()

        assertNoServiceStarted()
        val posted = shadowOf(nm).allNotifications
        assertEquals(1, posted.size)
        val n = posted.single()
        assertEquals(CaptureNotifications.CHANNEL_ALERTS, n.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(CaptureNotifications.CHANNEL_ALERTS).importance)
        val tap = shadowOf(n.contentIntent)
        assertTrue(tap.isActivityIntent, "the tap opens an activity, not the service")
        assertTrue(tap.isImmutable)
        assertEquals(ComponentName(app, StartShiftTrampolineActivity::class.java), tap.savedIntent.component)
        assertEquals(Trigger.NOTIFICATION, CaptureIntents.trampolineSource(tap.savedIntent))
        assertEquals(n.contentIntent, n.actions.single().actionIntent)
        assertEquals(6, snapshotBoot(), "recovery (not the receiver) resets the snapshot")
    }

    @Test fun `app update mid-shift posts the prompt for the same boot`() {
        markShift(7)
        boot(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertEquals(1, shadowOf(nm).allNotifications.size)
        assertNoServiceStarted()
    }

    @Test fun `no prompt without a shift, for an older boot's shift, or for other broadcasts`() {
        boot()
        assertEquals(0, shadowOf(nm).allNotifications.size, "no shift was running")

        markShift(3)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        boot()
        assertEquals(0, shadowOf(nm).allNotifications.size, "a stale marker from boot 3")

        markShift(6)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        SystemEventsReceiver().onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        assertEquals(0, shadowOf(nm).allNotifications.size, "not a restart broadcast")
        assertEquals(6, snapshotBoot(), "left for recovery")
        assertNoServiceStarted()
    }

    @Test fun `no prompt and no crash when notifications are denied`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        markShift(6)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        boot()
        assertEquals(0, shadowOf(nm).allNotifications.size)
        assertNoServiceStarted()
    }

    // ---- trampoline (F11) ---------------------------------------------------------------------------

    @Test fun `trampoline starts the shift once it is resumed, with the entry point's trigger, then finishes`() {
        val calls = mutableListOf<Pair<Activity, Trigger>>()
        StartShiftTrampolineActivity.starter = { a, t -> calls += a to t; StartResult.Started }
        for (source in listOf(Trigger.TILE, Trigger.WIDGET, Trigger.NOTIFICATION)) {
            calls.clear()
            val c = Robolectric.buildActivity(StartShiftTrampolineActivity::class.java, CaptureIntents.trampoline(app, source)).create()
            assertTrue(calls.isEmpty(), "not before it is visible")
            c.start().resume()
            assertEquals(listOf(source), calls.map { it.second })
            assertTrue(calls.single().first === c.get())
            assertTrue(c.get().isFinishing)
            c.pause().resume()
            assertEquals(1, calls.size, "a second resume doesn't start again")
        }
    }

    @Test fun `trampoline treats an unknown source as the tile`() {
        val calls = mutableListOf<Trigger>()
        StartShiftTrampolineActivity.starter = { _, t -> calls += t; StartResult.Started }
        val i = Intent(app, StartShiftTrampolineActivity::class.java).putExtra(CaptureIntents.EXTRA_TRIGGER, Trigger.APP_BUTTON.name)
        Robolectric.buildActivity(StartShiftTrampolineActivity::class.java, i).setup()
        assertEquals(listOf(Trigger.TILE), calls)
    }

    @Test fun `start from a visible activity is a foreground service start marked visible`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        CaptureIntents.startShift(activity, Trigger.TILE)
        val i = assertNotNull(shadowOf(app).nextStartedService)
        assertEquals(ComponentName(app, CaptureService::class.java), i.component)
        assertEquals(CaptureIntents.ACTION_START_SHIFT, i.action)
        assertEquals(Trigger.TILE, CaptureIntents.trigger(i))
        assertTrue(CaptureIntents.fromVisibleUi(i))
    }

    @Test fun `only tile, widget and notification may use the trampoline`() {
        for (t in listOf(Trigger.APP_BUTTON, Trigger.MEDIA_BUTTON, Trigger.SYSTEM, Trigger.WAKE_WORD)) {
            assertFailsWith<IllegalArgumentException>("$t") { CaptureIntents.trampoline(app, t) }
        }
        val pi = CaptureIntents.trampolinePendingIntent(app, Trigger.TILE)
        assertTrue(shadowOf(pi).isActivityIntent)
        assertTrue(shadowOf(pi).isImmutable)
    }

    // ---- facade --------------------------------------------------------------------------------------

    @Test fun `handle never starts the service`() {
        // No shift and no service: Start goes to the trampoline (the caller opens it), the rest is ignored.
        assertEquals(TriggerRoute.OpenTrampoline, CaptureSdk.handle(EntryPoint.TILE, TriggerCommand.TOGGLE_SHIFT))
        assertEquals(TriggerRoute.Ignore(TriggerPolicy.NO_SHIFT), CaptureSdk.handle(EntryPoint.WIDGET, TriggerCommand.RECORD))
        assertEquals(TriggerRoute.Ignore(TriggerPolicy.MEDIA_BUTTON_DISABLED), CaptureSdk.handle(EntryPoint.MEDIA_BUTTON, TriggerCommand.TOGGLE_RECORDING, headsetActive = true))
        assertNoServiceStarted()
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun `manifest declares the entry points as reviewed`() {
        val pm = app.packageManager
        val tile = pm.getServiceInfo(ComponentName(app, ShiftTileService::class.java), 0)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.permission)
        val trampoline = pm.getActivityInfo(ComponentName(app, StartShiftTrampolineActivity::class.java), 0)
        assertEquals(false, trampoline.exported)
        val service = pm.getServiceInfo(ComponentName(app, CaptureService::class.java), 0)
        assertEquals(false, service.exported)
        val bootReceivers = pm.queryBroadcastReceivers(Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(app.packageName), 0)
        assertEquals(listOf(SystemEventsReceiver::class.java.name), bootReceivers.map { it.activityInfo.name })
    }
}
