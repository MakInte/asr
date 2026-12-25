package fieldvoice.capture.sdk.onboarding

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T2.8: the OEM battery checklist for the pilot phones (Pixel, Samsung). Pure JVM. */
class OemBatteryChecklistTest {
    private val ok = BatteryFacts(ignoringBatteryOptimizations = true, backgroundRestricted = false, permissionsKept = true)

    @Test fun `maker detection`() {
        assertEquals(Oem.PIXEL, Oem.of("Google", "google"))
        assertEquals(Oem.SAMSUNG, Oem.of("samsung", "samsung"))
        assertEquals(Oem.SAMSUNG, Oem.of("SAMSUNG"))
        assertEquals(Oem.OTHER, Oem.of("motorola", "motorola"))
    }

    @Test fun `Pixel has only readable items, so it completes by itself`() {
        val items = OemBatteryChecklist.forDevice(Oem.PIXEL, 35)
        assertEquals(listOf(OemBatteryChecklist.ITEM_UNRESTRICTED, OemBatteryChecklist.ITEM_KEEP_PERMISSIONS), items.map { it.id })
        // The battery item goes to the 08 §8.2 settings screen first, never the restricted request dialog.
        assertEquals(SettingsTarget.Action(OemBatteryChecklist.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), items[0].targets.first())
        assertTrue(items.flatMap { it.targets }.none { it is SettingsTarget.Action && "REQUEST_IGNORE" in it.action })
        assertTrue(OemBatteryChecklist.isDone(items, ok, confirmed = false))
        assertFalse(OemBatteryChecklist.isDone(items, ok.copy(ignoringBatteryOptimizations = false), confirmed = true))
        assertFalse(OemBatteryChecklist.isDone(items, ok.copy(permissionsKept = false), confirmed = true))
    }

    @Test fun `Samsung adds Never sleeping apps, which the worker confirms`() {
        val items = OemBatteryChecklist.forDevice(Oem.SAMSUNG, 34)
        val samsung = items.single { it.id == OemBatteryChecklist.ITEM_SAMSUNG_NEVER_SLEEPING }
        assertEquals(BatteryCheck.MANUAL, samsung.check)
        assertEquals(OemBatteryChecklist.SAMSUNG_BATTERY_ACTIVITIES, samsung.targets.dropLast(1))
        // Falls back to App info when One UI moved the screen.
        assertEquals(SettingsTarget.Action(OemBatteryChecklist.ACTION_APPLICATION_DETAILS_SETTINGS, withPackage = true), samsung.targets.last())
        assertNull(OemBatteryChecklist.isItemDone(samsung, ok))
        assertFalse(OemBatteryChecklist.isDone(items, ok, confirmed = false))
        assertTrue(OemBatteryChecklist.isDone(items, ok, confirmed = true))
    }

    @Test fun `a background restriction reopens the step even after confirmation`() {
        for (oem in Oem.entries) {
            val items = OemBatteryChecklist.forDevice(oem, 34, "motorola")
            assertFalse(OemBatteryChecklist.isDone(items, ok.copy(backgroundRestricted = true), confirmed = true), "$oem")
        }
    }

    @Test fun `API 29 has no unused-app permission removal`() {
        val items = OemBatteryChecklist.forDevice(Oem.PIXEL, 29)
        assertEquals(listOf(OemBatteryChecklist.ITEM_UNRESTRICTED), items.map { it.id })
        assertTrue(OemBatteryChecklist.isDone(items, ok.copy(permissionsKept = null), confirmed = false))
    }

    @Test fun `other makers get their dontkillmyapp page`() {
        val guide = OemBatteryChecklist.forDevice(Oem.OTHER, 34, "OnePlus").single { it.id == OemBatteryChecklist.ITEM_OEM_GUIDE }
        assertEquals(listOf(SettingsTarget.Web("https://dontkillmyapp.com/oneplus")), guide.targets)
        assertEquals(listOf(SettingsTarget.Web("https://dontkillmyapp.com/")), OemBatteryChecklist.forDevice(Oem.OTHER, 34, "").last().targets)
    }
}
