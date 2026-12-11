package fieldvoice.app.fieldcrew

import android.content.Context
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.onboarding.OnboardingStep
import fieldvoice.capture.sdk.onboarding.StepState
import org.junit.Assert.assertEquals

/**
 * What a worker who went through onboarding once leaves behind (T2.8): runtime permissions granted
 * (the tests' `GrantPermissionRule`), the consent notice accepted through the real `ConsentRecorder`
 * (`CaptureSdk.acceptConsentNotice`), and the optional steps this device still offers skipped. The
 * Start shift gate itself is not touched: [assertNotBlocked] checks the real preflight passes.
 */
internal object OnboardedDevice {
    fun complete(context: Context) {
        CaptureSdk.acceptConsentNotice()
        val plan = CaptureSdk.onboarding(context)
        plan.steps.filter { !it.step.required && it.state == StepState.PENDING }
            .forEach { CaptureSdk.onboardingStore.skip(it.step) }
        assertNotBlocked(context)
    }

    fun assertNotBlocked(context: Context) {
        val plan = CaptureSdk.onboarding(context)
        assertEquals("onboarding still blocks Start shift", emptyList<OnboardingStep>(), plan.blocking)
        assertEquals("onboarding would still show", null, plan.current)
    }
}
