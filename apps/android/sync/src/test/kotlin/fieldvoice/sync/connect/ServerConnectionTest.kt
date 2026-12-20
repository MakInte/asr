package fieldvoice.sync.connect

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ServerConnectionTest {
    @Test fun `a bare host name means https`() {
        val c = ServerConnection.parse(" birdseye.utility.lan ")
        assertEquals("https://birdseye.utility.lan/", c.origin.toString())
        assertEquals("https://birdseye.utility.lan/auth/realms/fieldvoice", c.authConfig.issuer.toString())
        assertEquals("https://birdseye.utility.lan/api/v1/", c.authConfig.apiBaseUrl.toString())
        assertEquals("birdseye.utility.lan", c.displayName)
        assertNull(c.anchorSha256)
    }

    @Test fun `a port is kept and shown`() {
        val c = ServerConnection.parse("https://10.20.0.5:8443/")
        assertEquals("https://10.20.0.5:8443/api/v1/", c.authConfig.apiBaseUrl.toString())
        assertEquals("10.20.0.5:8443", c.displayName)
    }

    @Test fun `addresses that can't be an appliance origin are refused`() {
        listOf("", "   ", "https://host/api/v1", "https://host/?a=1", "https://u:p@host", "http://birdseye.lan", "ftp://host")
            .forEach { assertFailsWith<InvalidServerAddress>(it) { ServerConnection.parse(it) } }
    }

    @Test fun `plain http only to loopback, and only when allowed`() {
        assertFailsWith<InvalidServerAddress> { ServerConnection.parse("http://localhost:8088") }
        assertEquals("http://localhost:8088/", ServerConnection.parse("http://localhost:8088", allowLoopbackHttp = true).origin.toString())
        assertFailsWith<InvalidServerAddress> { ServerConnection.parse("http://birdseye.lan", allowLoopbackHttp = true) }
    }

    @Test fun `a fingerprint is read in OpenSSL's spelling and others`() {
        val openssl = "sha256 Fingerprint=6E:2E:9C:17:C1:59:A1:06:A9:FA:27:44:FA:C5:E7:5D:DA:F5:76:38:2B:F8:C2:79:BE:71:E9:11:42:80:0C:71"
        val hex = "6e2e9c17c159a106a9fa2744fac5e75ddaf576382bf8c279be71e91142800c71"
        assertEquals(hex, ServerConnection.fingerprint(openssl))
        assertEquals(hex, ServerConnection.fingerprint("6E2E 9C17 C159 A106\nA9FA 2744 FAC5 E75D DAF5 7638 2BF8 C279 BE71 E911 4280 0C71"))
        assertEquals(hex, ServerConnection.parse("birdseye.lan", anchor = openssl).anchorSha256)
        assertFailsWith<InvalidServerAddress> { ServerConnection.fingerprint("6E:2E") }
        assertFailsWith<InvalidServerAddress> { ServerConnection.fingerprint("z".repeat(64)) }
    }

    @Test fun `the code is shown in groups a person can compare`() {
        val g = ServerConnection.grouped("6e2e9c17c159a106a9fa2744fac5e75ddaf576382bf8c279be71e91142800c71")
        assertEquals("6E2E 9C17 C159 A106 A9FA 2744 FAC5 E75D\nDAF5 7638 2BF8 C279 BE71 E911 4280 0C71", g)
    }
}
