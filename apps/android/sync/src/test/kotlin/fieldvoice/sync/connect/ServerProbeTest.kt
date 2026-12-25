package fieldvoice.sync.connect

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ServerProbeTest {
    private val servers = mutableListOf<MockWebServer>()
    private val probe = ServerProbe(OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build())

    @After fun close() = servers.forEach { it.close() }

    private fun server(p12: String = "server.p12"): MockWebServer = TlsFixtures.httpsServer(p12).also { servers += it }

    private fun origin(s: MockWebServer) = "https://127.0.0.1:${s.port}"

    private fun realm(s: MockWebServer, issuer: String = "${origin(s)}/auth/realms/fieldvoice") =
        MockResponse.Builder().body("""{"issuer":"$issuer","token_endpoint":"x"}""").addHeader("Content-Type", "application/json").build()

    @Test fun `an appliance behind the utility's CA shows the CA's code first, then connects with it pinned`() {
        val s = server()
        val first = probe.probe(ServerConnection.parse(origin(s)))
        assertEquals(ProbeResult.UnknownCertificate(TlsFixtures.root, "CN=Synthetic Test Utility Root CA"), first)
        s.enqueue(realm(s))
        assertEquals(ProbeResult.Reachable, probe.probe(ServerConnection.parse(origin(s), anchor = TlsFixtures.root)))
        assertEquals("/auth/realms/fieldvoice/.well-known/openid-configuration", s.takeRequest(5, TimeUnit.SECONDS)!!.url.encodedPath)
    }

    @Test fun `a pin the server's chain doesn't reach is a mismatch`() {
        val s = server()
        assertEquals(ProbeResult.PinMismatch(TlsFixtures.root), probe.probe(ServerConnection.parse(origin(s), anchor = TlsFixtures.otherRoot)))
    }

    @Test fun `a server without the realm, or with another issuer, is not an appliance`() {
        val s = server()
        s.enqueue(MockResponse.Builder().code(404).build())
        s.enqueue(realm(s, issuer = "https://elsewhere.example/auth/realms/fieldvoice"))
        val c = ServerConnection.parse(origin(s), anchor = TlsFixtures.root)
        assertIs<ProbeResult.NotAppliance>(probe.probe(c))
        assertIs<ProbeResult.NotAppliance>(probe.probe(c))
    }

    @Test fun `nothing listening is unreachable`() {
        val port = server().let { s -> s.port.also { s.close() } }
        assertIs<ProbeResult.Unreachable>(probe.probe(ServerConnection.parse("https://127.0.0.1:$port")))
    }
}
