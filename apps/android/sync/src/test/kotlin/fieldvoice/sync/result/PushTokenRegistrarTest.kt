package fieldvoice.sync.result

import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import fieldvoice.sync.upload.DEVICE
import fieldvoice.sync.upload.FakeApi
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `PUT /devices/{id}/push-token` (T4.2, 08 §6.6): one attempt's outcome per server answer. */
@RunWith(RobolectricTestRunner::class)
class PushTokenRegistrarTest {
    private val phone = Phone()
    private val api = FakeApi()
    private var device: String? = DEVICE
    private var signedIn = true
    private val logs = mutableListOf<String>()
    private val registrar = PushTokenRegistrar(
        phone.repo, { WorkManager.getInstance(ApplicationProvider.getApplicationContext()) },
        { if (signedIn) api.readClient() else null }, { device }, log = { logs += it },
    )

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun once() = runBlocking { registrar.registerOnce() }

    private fun save(token: String) = runBlocking { phone.repo.savePushToken(token) }

    private fun acked() = runBlocking { phone.repo.pushToken()!!.serverAck }

    @Test fun `nothing to send, no device or signed out is done without a request`() {
        assertTrue(once())
        save("t1")
        device = null
        assertTrue(once())
        device = DEVICE
        signedIn = false
        assertTrue(once())
        assertEquals(emptyList(), api.log)
        assertFalse(acked())
    }

    @Test fun `sent once, then acknowledged`() {
        save("t1")
        assertTrue(once())
        assertEquals("t1", api.pushTokens[DEVICE])
        assertTrue(acked())
        assertTrue(once())
        assertEquals(1, api.log.size)
    }

    @Test fun `transient failures retry, refusals stop`() {
        save("t1")
        api.failNext("push-token", 503, "unavailable")
        assertFalse(once())
        api.failNext("push-token", 500, "boom")
        assertFalse(once())
        api.failNext("push-token", 422, "schema_invalid_fields")
        assertTrue(once())
        assertFalse(acked())
        assertTrue(logs.single().startsWith("push token refused: http 422"))
        api.failNext("push-token", 401, "auth_required")
        assertTrue(once(), "sign-in kicks it again")
        assertTrue(once())
        assertTrue(acked())
    }
}
