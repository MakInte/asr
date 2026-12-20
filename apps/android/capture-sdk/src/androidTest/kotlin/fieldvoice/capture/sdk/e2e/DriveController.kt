package fieldvoice.capture.sdk.e2e

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The drive test's host side (apps/android/tools/drive/controller.py) as the phone reaches it, on
 * `localhost:8099` through `adb reverse`: the car's GPS, the dispatcher's actions, and the server-side checks
 * the phone can't make itself (its trail as stored, coverage, the audit trail).
 */
class DriveController(private val base: String = "http://localhost:8099") {
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    private val json = "application/json".toMediaType()

    fun reachable(): Boolean = runCatching { get("/healthz").optBoolean("ok") }.getOrDefault(false)

    fun setup(sub: String, deviceId: String): JSONObject = post("/setup", JSONObject().put("sub", sub).put("device_id", deviceId))
    fun drive(leg: String): JSONObject = post("/drive", JSONObject().put("leg", leg))
    fun status(): JSONObject = get("/status")
    fun crewAlert(): JSONObject = post("/dispatch/crew-alert", JSONObject())
    fun workOrder(flagId: String): JSONObject = post("/dispatch/work-order", JSONObject().put("flag_id", flagId))
    fun trail(): JSONObject = get("/check/trail")
    fun faults(): JSONObject = get("/check/faults")
    fun coverage(): JSONObject = get("/check/coverage")
    fun report(body: JSONObject): JSONObject = post("/report", body)

    /** Whether the car is still playing a leg. */
    fun driving(): Boolean = !status().isNull("leg")

    fun get(path: String): JSONObject = call(Request.Builder().url(base + path).get().build())
    fun post(path: String, body: JSONObject): JSONObject =
        call(Request.Builder().url(base + path).post(body.toString().toRequestBody(json)).build())

    private fun call(req: Request): JSONObject = http.newCall(req).execute().use { r ->
        val text = r.body?.string().orEmpty()
        check(r.isSuccessful) { "drive controller ${req.method} ${req.url.encodedPath}: ${r.code} $text" }
        JSONObject(text)
    }
}
