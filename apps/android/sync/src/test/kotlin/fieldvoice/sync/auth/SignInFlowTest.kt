package fieldvoice.sync.auth

import fieldvoice.core.model.session.FieldVoiceJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SignInFlowTest {
    private val h = AuthHarness()
    private val key = SoftDeviceKey()
    private val m = h.manager()
    private val enrolment = DeviceEnrolment(h.store, ApiClients(h.config, h.http, m).read, key, DeviceInfo("Google", "Pixel 7a", 36, "0.1.0"))
    private val flow = SignInFlow(m, enrolment)

    @After fun tearDown() = h.close()

    private fun code(n: String) = BrowserResult.Code("code-$n", "verifier-$n", h.config.redirectUri)

    private fun deviceOk(id: String = "dev-1", code: Int = 201) = h.api.enqueue(json(code, """{"device_id":"$id","enrolled_at":"2026-12-11T00:00:00Z"}"""))

    @Test fun `read interactively, upload silently, then register the device with the read slot`() {
        val first = flow.start()
        assertEquals(SignInFlow.Step.Browser(TokenSlot.READ, silent = false), first)
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-r")))
        val second = flow.onBrowserResult(first as SignInFlow.Step.Browser, code("r"))
        assertEquals(SignInFlow.Step.Browser(TokenSlot.UPLOAD, silent = true), second)

        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-u")))
        deviceOk()
        val done = flow.onBrowserResult(second as SignInFlow.Step.Browser, code("u"))
        assertEquals(SignInFlow.Step.Done("user-1", "dev-1"), done)

        val reg = h.api.next()
        assertEquals("POST", reg.method)
        assertEquals("/api/v1/devices", reg.url.encodedPath)
        val presented = reg.headers["Authorization"]!!.removePrefix("Bearer ")
        assertEquals(READ_SCOPE, Jwt.claims(presented)!!["scope"]!!.jsonPrimitive.content, "enrolment uses the read slot")
        val body = FieldVoiceJson.parseToJsonElement(reg.body!!.utf8()).jsonObject
        val installId = body["install_id"]!!.jsonPrimitive.content
        assertEquals(installId, reg.headers["Idempotency-Key"])
        assertEquals("android", body["platform"]!!.jsonPrimitive.content)
        assertTrue(Base64.getDecoder().decode(body["public_key_spki"]!!.jsonPrimitive.content).contentEquals(key.publicKeySpki()))
        assertEquals("dev-1", enrolment.deviceId())
        assertEquals("user-1", enrolment.enrolledSubject())

        // Already complete: nothing more to do, no request.
        assertEquals(SignInFlow.Step.Done("user-1", "dev-1"), flow.start())
        assertEquals(1, h.api.requestCount)
    }

    @Test fun `a silent step that needs the user falls back to an interactive one`() {
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-r")))
        val silent = flow.onBrowserResult(SignInFlow.Step.Browser(TokenSlot.READ, false), code("r")) as SignInFlow.Step.Browser
        assertEquals(SignInFlow.Step.Browser(TokenSlot.UPLOAD, silent = false),
            flow.onBrowserResult(silent, BrowserResult.Error("login_required")))
        assertIs<SignInFlow.Step.Failed>(flow.onBrowserResult(SignInFlow.Step.Browser(TokenSlot.UPLOAD, false), BrowserResult.Error("access_denied")))
        assertEquals(SignInFlow.Step.Failed("Sign-in was cancelled.", canRetry = true),
            flow.onBrowserResult(SignInFlow.Step.Browser(TokenSlot.UPLOAD, false), BrowserResult.Cancelled))
    }

    @Test fun `sign in again runs only the slot that needs it, and the install id stays the same`() {
        h.signIn(m)
        deviceOk()
        assertIs<SignInFlow.Step.Done>(flow.start())
        val installId = enrolment.installId()

        h.now += 700_000
        h.idp.enqueue(json(400, """{"error":"invalid_grant"}"""))
        m.accessToken(TokenSlot.READ)
        val again = flow.start()
        assertEquals(SignInFlow.Step.Browser(TokenSlot.READ, silent = false), again)
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-r2")))
        assertEquals(SignInFlow.Step.Done("user-1", "dev-1"), flow.onBrowserResult(again as SignInFlow.Step.Browser, code("r2")))
        assertTrue("rt-up-0" in h.store.get("auth.upload")!!, "the upload grant was never replaced")
        assertEquals(installId, enrolment.installId())
    }

    @Test fun `a device owned by another user is refused with a message for a person`() {
        h.signIn(m)
        h.api.enqueue(json(403, """{"type":"t","title":"forbidden","status":403,"code":"device_not_owned"}"""))
        val r = flow.start()
        assertIs<SignInFlow.Step.Failed>(r)
        assertEquals(false, r.canRetry)
        assertTrue("another user" in r.message)
        h.api.enqueue(json(503, "{}"))
        assertEquals(true, (flow.start() as SignInFlow.Step.Failed).canRetry)
    }
}
