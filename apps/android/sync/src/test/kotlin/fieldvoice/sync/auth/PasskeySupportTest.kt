package fieldvoice.sync.auth

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PasskeySupportTest {
    @Test fun `no Play services before Android 14 means nowhere to keep a passkey (T8_8)`() {
        assertFalse(PasskeySupport.maybe(sdk = 33, playServices = false))
        assertTrue(PasskeySupport.maybe(sdk = 33, playServices = true))
        assertTrue(PasskeySupport.maybe(sdk = 34, playServices = false), "Android 14 takes any passkey provider")
    }
}
