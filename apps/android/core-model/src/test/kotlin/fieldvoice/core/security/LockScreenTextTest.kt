package fieldvoice.core.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LockScreenTextTest {
    @Test
    fun `type only shows the report type and nothing else`() {
        assertEquals("Hazard report needs review", LockScreenText.reviewTitle("Hazard", LockScreenDetail.TYPE_ONLY))
        assertEquals("Report needs review", LockScreenText.reviewTitle("Hazard", LockScreenDetail.NONE))
        assertEquals("Report needs review", LockScreenText.reviewTitle(null, LockScreenDetail.TYPE_ONLY))
    }

    @Test
    fun `free text never becomes a lock-screen title`() {
        val t = LockScreenText.reviewTitle("Transformer down on Main St near 5th, 37.7749", LockScreenDetail.TYPE_ONLY)
        assertEquals("Report needs review", t)
    }

    @Test
    fun `screen policy is secure by default`() {
        assertTrue(ScreenPolicy.SECURE.secureWindow())
    }
}
