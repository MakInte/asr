package fieldvoice.ui.security

import android.app.Activity
import android.view.WindowManager
import fieldvoice.core.security.ScreenPolicy
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class SecureScreenTest {
    private fun secure(a: Activity) = a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE

    @Test
    fun `content screens are FLAG_SECURE by default`() {
        val a = Robolectric.buildActivity(Activity::class.java).create().get()
        SecureScreen.apply(a)
        assertEquals(WindowManager.LayoutParams.FLAG_SECURE, secure(a))
    }

    @Test
    fun `an org policy can turn it off`() {
        val a = Robolectric.buildActivity(Activity::class.java).create().get()
        SecureScreen.apply(a)
        SecureScreen.apply(a, ScreenPolicy { false })
        assertEquals(0, secure(a))
    }
}
