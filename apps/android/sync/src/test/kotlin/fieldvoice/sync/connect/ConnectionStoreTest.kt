package fieldvoice.sync.connect

import fieldvoice.core.security.MemorySecretStore
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionStoreTest {
    private val secrets = MemorySecretStore()
    private val store = ConnectionStore(secrets)
    private val pin = "ab".repeat(32)
    private val a = ServerConnection.parse("birdseye-a.utility.lan", anchor = pin)
    private val b = ServerConnection.parse("birdseye-b.utility.lan")
    private val dev = ServerConnection.parse("http://localhost:8088", allowLoopbackHttp = true)

    @Test fun `nothing chosen and no default means the phone must be connected first`() {
        assertNull(store.current(managed = null, registered = false, buildDefault = null))
    }

    @Test fun `the build default applies until the user saves one, which they may change before registering`() {
        assertEquals(CurrentConnection(dev, changeable = true, managed = false), store.current(null, false, dev))
        store.save(a)
        assertEquals(a, store.saved())
        assertEquals(CurrentConnection(a, changeable = true, managed = false), store.current(null, false, dev))
        store.save(b)
        assertEquals(b, store.saved(), "saving without a pin drops the old pin")
    }

    @Test fun `a managed configuration wins before registration and is saved, and the user can't change it`() {
        store.save(b)
        assertEquals(CurrentConnection(a, changeable = false, managed = true), store.current(managed = a, registered = false, buildDefault = dev))
        assertEquals(a, store.saved())
    }

    @Test fun `after registration the saved server stays, whatever the device manager says later`() {
        store.save(a)
        assertEquals(CurrentConnection(a, changeable = false, managed = false), store.current(managed = b, registered = true, buildDefault = dev))
        assertEquals(a, store.saved())
        assertTrue(store.managedIgnored(managed = b, registered = true))
        assertFalse(store.managedIgnored(managed = a, registered = true))
        assertFalse(store.managedIgnored(managed = b, registered = false))
    }
}
