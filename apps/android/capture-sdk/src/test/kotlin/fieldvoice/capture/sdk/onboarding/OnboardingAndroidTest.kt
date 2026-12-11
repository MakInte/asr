package fieldvoice.capture.sdk.onboarding

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.storage.PrivacyDefaults
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T2.8 on Robolectric: the consent store, the platform reads behind the plan, and settings intents. */
@RunWith(RobolectricTestRunner::class)
class OnboardingAndroidTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val notice = "us-pilot-1"

    @Test fun `consent is recorded with its version and time, and survives a new store`() {
        val store = OnboardingStore(app) { 1_765_400_000_000L }
        assertNull(store.current())
        val r = store.record(notice)
        assertEquals(notice, r.version)
        assertEquals(1_765_400_000_000L, r.recordedUtcMs)
        assertEquals(r, OnboardingStore(app).current())
        // What the next shift's Sessions carry in privacy.consent_notice_version.
        assertEquals(notice, PrivacyDefaults.of(OnboardingStore(app).current()).consentNoticeVersion)
        assertEquals(PrivacyDefaults.CONSENT_NOTICE_UNRECORDED, PrivacyDefaults.of(null).consentNoticeVersion)
    }

    @Test fun `only optional steps can be skipped, and reopening offers them again`() {
        val store = OnboardingStore(app)
        assertFailsWith<IllegalArgumentException> { store.skip(OnboardingStep.NOTIFICATIONS) }
        store.skip(OnboardingStep.BATTERY)
        store.finished = true
        assertEquals(setOf(OnboardingStep.BATTERY), OnboardingStore(app).skipped)
        store.reopen()
        assertEquals(emptySet(), store.skipped)
        assertFalse(store.finished)
    }

    @Test fun `nothing granted blocks Start shift until consent, notifications and microphone`() {
        val store = OnboardingStore(app)
        val before = Onboarding.plan(app, store, notice)
        assertEquals(listOf(OnboardingStep.CONSENT, OnboardingStep.NOTIFICATIONS, OnboardingStep.MICROPHONE), before.blocking)
        assertFalse(CaptureSdk.preflight(before).canStart)

        store.record(notice)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        val after = Onboarding.plan(app, store, notice)
        assertEquals(emptyList(), after.blocking)
        assertTrue(CaptureSdk.preflight(after).canStart)
        // No location: Start shift works, with a warning.
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), CaptureSdk.preflight(after).warnings)
    }

    @Test fun `notifications switched off in settings block Start shift (F7)`() {
        val store = OnboardingStore(app).also { it.record(notice) }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val plan = Onboarding.plan(app, store, notice)
        assertEquals(listOf(OnboardingStep.NOTIFICATIONS), plan.blocking)
        assertEquals(listOf(CaptureSdk.MISSING_NOTIFICATIONS_ENABLED), CaptureSdk.preflight(plan).missing)
        // The MDM override (F7) is the only way past it.
        assertTrue(CaptureSdk.preflight(Onboarding.plan(app, store, notice, notificationsRequired = false)).canStart)
    }

    @Test fun `a checklist item opens the first settings screen that exists`() {
        val unrestricted = OemBatteryChecklist.forDevice(Oem.PIXEL, 34).single { it.id == OemBatteryChecklist.ITEM_UNRESTRICTED }
        assertNull(Onboarding.intentFor(app, unrestricted), "nothing resolves on a bare device")
        // No battery optimisation list on this build: App info.
        register(Onboarding.appDetails(app))
        val fallback = Onboarding.intentFor(app, unrestricted)!!
        assertEquals(OemBatteryChecklist.ACTION_APPLICATION_DETAILS_SETTINGS, fallback.action)
        assertEquals("package:${app.packageName}", fallback.dataString)
        // The 08 §8.2 screen wins when it exists.
        register(Intent(OemBatteryChecklist.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        assertEquals(OemBatteryChecklist.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Onboarding.intentFor(app, unrestricted)!!.action)
        // Samsung: the known One UI battery activity first.
        val samsung = OemBatteryChecklist.forDevice(Oem.SAMSUNG, 34).single { it.id == OemBatteryChecklist.ITEM_SAMSUNG_NEVER_SLEEPING }
        val lool = OemBatteryChecklist.SAMSUNG_BATTERY_ACTIVITIES.first() as SettingsTarget.Component
        assertEquals(lool.className, Onboarding.intentFor(app, samsung)!!.component!!.className)
    }

    private fun register(intent: Intent) {
        val ri = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = intent.component?.packageName ?: "com.android.settings"
                name = intent.component?.className ?: "com.android.settings.Settings"
            }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, ri)
    }
}
