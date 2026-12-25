package fieldvoice.sync.connect

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Test
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The appliance's own CA, pinned (ServerTrust); synthetic certificates, the JVM's CAs as the platform's. */
class ServerTrustTest {
    private val servers = mutableListOf<MockWebServer>()

    @After fun close() = servers.forEach { it.close() }

    private fun get(pin: String?, p12: String = "server.p12"): Int {
        val server = TlsFixtures.httpsServer(p12).also { servers += it }
        server.enqueue(MockResponse.Builder().body("ok").build())
        val builder = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
        val client = ServerTrust.apply(builder, ServerTrust.trustManager(pin)).build()
        return client.newCall(Request.Builder().url(server.url("/").newBuilder().host("127.0.0.1").build()).build()).execute().use { it.code }
    }

    @Test fun `a certificate from the utility's own CA is refused without a pin`() {
        assertFailsWith<SSLException> { get(pin = null) }
    }

    @Test fun `pinning the CA the server presents trusts the chain below it`() {
        assertEquals(200, get(pin = TlsFixtures.root))
    }

    @Test fun `pinning the server's own certificate trusts it`() {
        assertEquals(200, get(pin = TlsFixtures.leaf))
        assertEquals(200, get(pin = TlsFixtures.leaf, p12 = "server-leaf-only.p12"))
    }

    @Test fun `a pin of another CA is refused`() {
        assertFailsWith<SSLException> { get(pin = TlsFixtures.otherRoot) }
    }

    @Test fun `a pinned CA the server doesn't present can't be matched`() {
        // The server's chain must include the pinned certificate; `birdseye phone-setup` pins the last one it sends.
        assertFailsWith<SSLException> { get(pin = TlsFixtures.root, p12 = "server-leaf-only.p12") }
    }
}
