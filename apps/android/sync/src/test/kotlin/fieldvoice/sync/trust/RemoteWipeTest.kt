package fieldvoice.sync.trust

import fieldvoice.core.model.Jcs
import fieldvoice.core.security.MemorySecretStore
import fieldvoice.sync.auth.SoftDeviceKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Remote wipe, phone side (10 §6.6, T8.19): what is obeyed, the interceptor that hears it, the ack. */
class RemoteWipeTest {
    private val org = OrgKeyFixture()
    private val device = SoftDeviceKey()
    private val deviceId = "5f0c2d9e-0000-4000-8000-000000000001"
    private val installId = "inst-1"
    private val server = MockWebServer().apply { start() }

    @After fun tearDown() = server.close()

    private fun command(over: JsonObject.() -> JsonObject = { this }) = buildJsonObject {
        put("cmd", "wipe")
        put("org_id", "00000000-0000-4000-8000-0000000000aa")
        put("device_id", deviceId)
        put("install_id", installId)
        put("jkt", WipeVerifier.thumbprint(device))
        put("issued_at", "2026-12-23T10:00:00Z")
    }.over()

    private fun signed(payload: JsonObject = command(), by: OrgKeyFixture = org, typ: String = WipeVerifier.TYP): String {
        val header = buildJsonObject {
            put("alg", "ES256")
            put("typ", typ)
            put("kid", by.kid)
        }
        return Jose.sign(header, Jcs.canonicalize(payload), false) { es256(by.pair, it) }
    }

    private fun verifier(pins: ReceiptKeyPins = TestTrust.pinned(org), enrolled: String? = deviceId) =
        WipeVerifier(pins, device, { enrolled }, { installId })

    private fun with(key: String, value: String) = command { JsonObject(this + (key to kotlinx.serialization.json.JsonPrimitive(value))) }

    @Test fun `a wipe signed by the pinned key for this enrolment is obeyed`() {
        val c = verifier().verify(WipeOrder(signed()))
        assertEquals(deviceId, c.deviceId)
        assertEquals(WipeVerifier.thumbprint(device), c.jkt)
    }

    @Test fun `a wipe by a rotated key is obeyed through the pinned key's endorsement`() {
        val next = OrgKeyFixture()
        val order = WipeOrder(signed(by = next), listOf(org.endorse(next, 2)))
        assertEquals("wipe", verifier().verify(order).cmd)
        assertFailsWith<JoseException> { verifier().verify(WipeOrder(signed(by = next))) }
    }

    @Test fun `nothing is erased for a wipe from another key, of another typ, or for another phone`() {
        val v = verifier()
        assertFailsWith<JoseException> { v.verify(WipeOrder(signed(by = OrgKeyFixture()))) }
        assertFailsWith<JoseException> { v.verify(WipeOrder(signed(typ = DeviceUploadTrust.RECEIPT_TYP))) }
        assertFailsWith<JoseException> { v.verify(WipeOrder(signed(with("device_id", "5f0c2d9e-0000-4000-8000-000000000002")))) }
        assertFailsWith<JoseException> { v.verify(WipeOrder(signed(with("install_id", "inst-2")))) }
        assertFailsWith<JoseException> { v.verify(WipeOrder(signed(with("jkt", WipeVerifier.thumbprint(SoftDeviceKey()))))) }
        assertFailsWith<JoseException> { v.verify(WipeOrder(signed(with("cmd", "lock")))) }
        // Tampered: the payload swapped under the same signature.
        val (h, _, s) = signed().split('.')
        val other = Jose.b64(Jcs.canonicalize(with("device_id", "x")))
        assertFailsWith<JoseException> { v.verify(WipeOrder("$h.$other.$s")) }
        // Not enrolled, or nothing pinned: no command can be checked, so none is obeyed.
        assertFailsWith<JoseException> { verifier(enrolled = null).verify(WipeOrder(signed())) }
        assertFailsWith<JoseException> { verifier(pins = ReceiptKeyPins(MemorySecretStore())).verify(WipeOrder(signed())) }
    }

    @Test fun `the ack is signed by the device key and names the command by hash only`() {
        val order = WipeOrder(signed())
        val c = verifier().verify(order)
        val ack = WipeAck.sign(order, c, "2026-12-23T10:05:00Z", device)
        val claims = Json.parseToJsonElement(Jose.verify(ack, jwkOf(device.pair.public), WipeVerifier.ACK_TYP).decodeToString()).jsonObject
        assertEquals(setOf("cmd", "org_id", "device_id", "command_sha256", "wiped_at"), claims.keys)
        assertEquals("wipe_ack", claims["cmd"]!!.jsonPrimitive.content)
        assertEquals(WipeAck.sha256Hex(order.wipe), claims["command_sha256"]!!.jsonPrimitive.content)
        assertEquals(64, WipeAck.sha256Hex(order.wipe).length)
    }

    @Test fun `the watch hears a revoked device's wipe on any refused call and leaves the body to the caller`() {
        val heard = mutableListOf<WipeOrder>()
        val http = OkHttpClient.Builder().addNetworkInterceptor(RevocationWatch { heard += it }).build()
        val body = """{"type":"about:blank","title":"Forbidden","status":403,"code":"device_revoked","wipe":"a.b.c","endorsements":["e"]}"""
        server.enqueue(MockResponse.Builder().code(403).addHeader("Content-Type", "application/problem+json").body(body).build())
        http.newCall(Request.Builder().url(server.url("/api/v1/me")).build()).execute().use { assertEquals(body, it.body.string()) }
        assertEquals(listOf(WipeOrder("a.b.c", listOf("e"))), heard)
        // A revocation without a wipe, another code, or another status: nothing heard.
        listOf(
            403 to """{"code":"device_revoked"}""",
            403 to """{"code":"forbidden","wipe":"a.b.c"}""",
            401 to """{"code":"device_revoked","wipe":"a.b.c"}""",
            403 to "not json",
        ).forEach { (code, b) ->
            server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/problem+json").body(b).build())
            http.newCall(Request.Builder().url(server.url("/api/v1/me")).build()).execute().close()
        }
        assertEquals(1, heard.size)
        assertNull(RevocationWatch {}.orderIn("""{"code":"device_revoked","wipe":null}"""))
    }

    @Test fun `the ack is posted without credentials, and only a network or server failure is retried`() {
        val acks = WipeAckClient(OkHttpClient())
        server.enqueue(MockResponse.Builder().code(204).build())
        assertTrue(acks.send(server.url("/api/v1/"), "h.p.s"))
        val sent = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/devices/wipe-acks", sent.url.encodedPath)
        assertEquals("""{"ack":"h.p.s"}""", sent.body!!.utf8())
        assertNull(sent.headers["Authorization"])
        server.enqueue(MockResponse.Builder().code(404).build())
        assertTrue(acks.send(server.url("/api/v1/"), "h.p.s"), "no wipe on record: nothing to retry")
        server.enqueue(MockResponse.Builder().code(503).build())
        assertFalse(acks.send(server.url("/api/v1/"), "h.p.s"))
        server.enqueue(MockResponse.Builder().code(429).build())
        assertFalse(acks.send(server.url("/api/v1/"), "h.p.s"))
        server.close()
        assertFalse(acks.send(server.url("/api/v1/"), "h.p.s"))
    }
}

/** The executor's order and its refusals. */
class RemoteWipeOrderTest {
    private val org = OrgKeyFixture()
    private val device = SoftDeviceKey()
    private val done = mutableListOf<String>()
    private var ackSent = true

    private val steps = object : WipeSteps {
        override fun stopCapture() { done += "stop" }
        override fun cancelWork() { done += "cancel" }
        override fun eraseData() { done += "data"; error("disk") } // one failing step doesn't stop the rest
        override fun eraseKeys() { done += "keys" }
        override fun sendAck(ack: String): Boolean { done += "send"; return ackSent }
        override fun keepAck(ack: String) { done += "keep" }
        override fun finish(command: WipeCommand) { done += "finish" }
    }

    private fun order(by: OrgKeyFixture = org): WipeOrder {
        val payload = buildJsonObject {
            put("cmd", "wipe")
            put("org_id", "o")
            put("device_id", "d")
            put("install_id", "i")
            put("jkt", WipeVerifier.thumbprint(device))
            put("issued_at", "2026-12-23T10:00:00Z")
        }
        val header = buildJsonObject {
            put("alg", "ES256")
            put("typ", WipeVerifier.TYP)
            put("kid", by.kid)
        }
        return WipeOrder(Jose.sign(header, Jcs.canonicalize(payload), false) { es256(by.pair, it) })
    }

    private fun wipe() = RemoteWipe(WipeVerifier(TestTrust.pinned(org), device, { "d" }, { "i" }), device, steps, { "2026-12-23T10:05:00Z" })

    @Test fun `a verified wipe stops, cancels, erases data then keys, acks, and runs once`() {
        val w = wipe()
        assertEquals(RemoteWipe.Outcome.Wiped(acknowledged = true), w.execute(order()))
        assertEquals(listOf("stop", "cancel", "data", "keys", "send", "finish"), done)
        assertEquals(RemoteWipe.Outcome.AlreadyWiping, w.execute(order()))
        assertEquals(6, done.size)
    }

    @Test fun `an unsent ack is kept for the next start`() {
        ackSent = false
        assertEquals(RemoteWipe.Outcome.Wiped(acknowledged = false), wipe().execute(order()))
        assertEquals(listOf("stop", "cancel", "data", "keys", "send", "keep", "finish"), done)
    }

    @Test fun `a wipe that doesn't verify erases nothing`() {
        assertTrue(wipe().execute(order(by = OrgKeyFixture())) is RemoteWipe.Outcome.Rejected)
        assertEquals(emptyList(), done)
    }
}
