package fieldvoice.capture.sdk.onboarding

import android.Manifest
import fieldvoice.capture.sdk.CaptureSdk
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T2.8: onboarding order (08 §8.2) and the Start shift gate (F7). Pure JVM. */
class OnboardingPlanTest {
    private val notice = "us-pilot-1"

    private fun inputs(
        sdk: Int = 36,
        accepted: String? = notice,
        notifGranted: Boolean = true,
        notifEnabled: Boolean = true,
        mic: Boolean = true,
        fine: Boolean = true,
        coarse: Boolean = true,
        battery: Boolean = true,
        tile: Boolean = true,
        finished: Boolean = false,
        skipped: Set<OnboardingStep> = emptySet(),
        notificationsRequired: Boolean = true,
    ) = OnboardingInputs(
        sdkInt = sdk, noticeVersion = notice, acceptedNoticeVersion = accepted,
        notificationsGranted = notifGranted, notificationsEnabled = notifEnabled, notificationsRequired = notificationsRequired,
        microphoneGranted = mic, fineLocationGranted = fine, coarseLocationGranted = coarse,
        batteryDone = battery, tileOffered = tile, skipped = skipped, finished = finished,
    )

    private val fresh = inputs(accepted = null, notifGranted = false, notifEnabled = false, mic = false, fine = false, coarse = false, battery = false, tile = false)

    /** Walks onboarding as a worker who allows everything, one step at a time. */
    private fun walk(start: OnboardingInputs): List<OnboardingStep> {
        var i = start
        val seen = mutableListOf<OnboardingStep>()
        while (true) {
            val step = OnboardingPlan(i).current ?: return seen
            seen += step
            i = when (step) {
                OnboardingStep.CONSENT -> i.copy(acceptedNoticeVersion = notice)
                OnboardingStep.NOTIFICATIONS -> i.copy(notificationsGranted = true, notificationsEnabled = true)
                OnboardingStep.MICROPHONE -> i.copy(microphoneGranted = true)
                OnboardingStep.LOCATION -> i.copy(fineLocationGranted = true)
                OnboardingStep.ACTIVITY_RECOGNITION -> i.copy(activityRecognitionGranted = true)
                OnboardingStep.BLUETOOTH -> i.copy(bluetoothGranted = true)
                OnboardingStep.BATTERY -> i.copy(batteryDone = true)
                OnboardingStep.LIVE_UPDATES -> i.copy(canPostPromotedNotifications = true)
                OnboardingStep.QS_TILE -> i.copy(tileOffered = true)
            }
            check(seen.size < 20)
        }
    }

    @Test fun `a new install walks consent, then 08 §8-2 in order`() {
        assertEquals(
            listOf(OnboardingStep.CONSENT, OnboardingStep.NOTIFICATIONS, OnboardingStep.MICROPHONE, OnboardingStep.LOCATION, OnboardingStep.BATTERY, OnboardingStep.QS_TILE),
            walk(fresh),
        )
        // With every optional feature on, all nine steps appear, still in order.
        val all = fresh.copy(activityRecognitionWanted = true, earbudMode = true, liveUpdatesWanted = true)
        assertEquals(OnboardingStep.entries, walk(all))
    }

    @Test fun `the step order matches the numbered list in 08 §8-2`() {
        val schemas = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
        val doc = File(schemas.parentFile, "docs/android-research/08-android-app-model.md").readLines()
        val start = doc.indexOfFirst { it.startsWith("### 8.2 Runtime permission order") }
        val end = doc.withIndex().first { it.index > start && it.value.startsWith("### 8.3") }.index
        val items = doc.subList(start, end).filter { Regex("""^\d+\. """).containsMatchIn(it) }
        val keyOf = mapOf(
            "POST_NOTIFICATIONS" to OnboardingStep.NOTIFICATIONS, "RECORD_AUDIO" to OnboardingStep.MICROPHONE,
            "ACCESS_FINE_LOCATION" to OnboardingStep.LOCATION, "ACTIVITY_RECOGNITION" to OnboardingStep.ACTIVITY_RECOGNITION,
            "BLUETOOTH_CONNECT" to OnboardingStep.BLUETOOTH, "Battery" to OnboardingStep.BATTERY,
            "Live Updates" to OnboardingStep.LIVE_UPDATES, "Microphone/QS" to OnboardingStep.QS_TILE,
        )
        val docOrder = items.map { line -> keyOf.entries.first { line.contains(it.key) }.value }
        assertEquals(OnboardingStep.entries - OnboardingStep.CONSENT, docOrder, "08 §8.2 changed: update OnboardingStep")
        assertEquals(OnboardingStep.CONSENT, OnboardingStep.entries.first(), "the notice comes before any prompt (10 §5.4)")
    }

    @Test fun `consent, notifications and microphone block Start shift, the rest don't`() {
        assertEquals(listOf(OnboardingStep.CONSENT, OnboardingStep.NOTIFICATIONS, OnboardingStep.MICROPHONE), OnboardingPlan(fresh).blocking)
        assertEquals(emptyList(), OnboardingPlan(inputs(fine = false, coarse = false, battery = false, tile = false)).blocking)
        assertEquals(setOf(OnboardingStep.CONSENT, OnboardingStep.NOTIFICATIONS, OnboardingStep.MICROPHONE), OnboardingStep.entries.filter { it.required }.toSet())
    }

    @Test fun `notifications granted but switched off still block (F7)`() {
        val p = OnboardingPlan(inputs(notifEnabled = false))
        assertEquals(listOf(OnboardingStep.NOTIFICATIONS), p.blocking)
        val pf = CaptureSdk.preflight(p)
        assertFalse(pf.canStart)
        assertEquals(listOf(CaptureSdk.MISSING_NOTIFICATIONS_ENABLED), pf.missing)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), CaptureSdk.preflight(OnboardingPlan(inputs(notifGranted = false))).missing)
    }

    @Test fun `the MDM override lifts only the notification requirement`() {
        val p = OnboardingPlan(inputs(notifGranted = false, notifEnabled = false, notificationsRequired = false))
        assertEquals(StepState.NOT_APPLICABLE, p.state(OnboardingStep.NOTIFICATIONS))
        assertTrue(CaptureSdk.preflight(p).canStart)
        assertEquals(listOf(OnboardingStep.MICROPHONE), OnboardingPlan(inputs(mic = false, notificationsRequired = false)).blocking)
    }

    @Test fun `a new notice version blocks again until accepted`() {
        val p = OnboardingPlan(inputs(accepted = "us-pilot-0", finished = true))
        assertEquals(listOf(OnboardingStep.CONSENT), p.blocking)
        assertEquals(OnboardingStep.CONSENT, p.current)
        assertEquals(listOf(CaptureSdk.MISSING_CONSENT), CaptureSdk.preflight(p).missing)
    }

    @Test fun `after the first run only a required step reopens onboarding`() {
        assertNull(OnboardingPlan(inputs(fine = false, coarse = false, battery = false, tile = false, finished = true)).current)
        assertEquals(OnboardingStep.MICROPHONE, OnboardingPlan(inputs(mic = false, fine = false, finished = true)).current)
        // Before the end of the first run, optional steps are offered.
        assertEquals(OnboardingStep.LOCATION, OnboardingPlan(inputs(fine = false, coarse = false)).current)
    }

    @Test fun `optional steps can be skipped, required ones can't`() {
        val p = OnboardingPlan(inputs(fine = false, coarse = false, battery = false, skipped = setOf(OnboardingStep.LOCATION, OnboardingStep.BATTERY, OnboardingStep.MICROPHONE), mic = false))
        assertEquals(StepState.SKIPPED, p.state(OnboardingStep.LOCATION))
        assertEquals(StepState.SKIPPED, p.state(OnboardingStep.BATTERY))
        assertEquals(StepState.PENDING, p.state(OnboardingStep.MICROPHONE))
        assertEquals(OnboardingStep.MICROPHONE, p.current)
    }

    @Test fun `location is a warning only, approximate is accepted`() {
        val none = OnboardingPlan(inputs(fine = false, coarse = false))
        assertTrue(none.noLocation)
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), CaptureSdk.preflight(none).warnings)
        assertTrue(CaptureSdk.preflight(none).canStart)
        val approx = OnboardingPlan(inputs(fine = false, coarse = true))
        assertEquals(StepState.DONE, approx.state(OnboardingStep.LOCATION))
        assertTrue(approx.approximateLocationOnly)
        assertEquals(emptyList(), CaptureSdk.preflight(approx).warnings)
    }

    @Test fun `steps that need a newer platform are not offered on older ones`() {
        val p = OnboardingPlan(inputs(sdk = 29, notifGranted = true, tile = false).copy(liveUpdatesWanted = true, earbudMode = true))
        assertEquals(StepState.NOT_APPLICABLE, p.state(OnboardingStep.QS_TILE))
        assertEquals(StepState.NOT_APPLICABLE, p.state(OnboardingStep.LIVE_UPDATES))
        assertEquals(StepState.NOT_APPLICABLE, p.state(OnboardingStep.BLUETOOTH))
        assertEquals(emptyList(), Onboarding.permissions(OnboardingStep.NOTIFICATIONS, sdkInt = 32))
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), Onboarding.permissions(OnboardingStep.NOTIFICATIONS, sdkInt = 33))
    }
}
