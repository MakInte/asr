package fieldvoice.sync.review

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.result.Fixtures
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The report endpoints as `services/api/src/fieldvoice_api/reports.py` serves them (09 R4, R5):
 * `If-Match` required (428) and checked (412 `version_conflict` with `current_version` and the current
 * `report`), the `Idempotency-Key` replayed per report with the same body (another body: 422), a
 * withdrawn report refused (409 `invalid_transition`), every change a new version.
 */
class FakeReports : Dispatcher(), AutoCloseable {
    val server = MockWebServer()
    val reports = ConcurrentHashMap<String, JsonObject>()
    private val keys = ConcurrentHashMap<String, String>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val faults = CopyOnWriteArrayList<Pair<(RecordedRequest) -> Boolean, (RecordedRequest) -> MockResponse>>()

    init {
        server.dispatcher = this
        server.start()
    }

    fun client(token: () -> String? = { "read-token" }) = ReadClient(server.url("/api/v1/"), OkHttpClient(), { token() })

    /** A report like the `hazard-pin` fixture, at version 1, waiting for review. */
    fun create(rid: String): JsonObject {
        val r = FieldVoiceJson.parseToJsonElement(File(Fixtures.dir, "hazard-pin.json").readText())
            .jsonObject["reports"]!!.jsonArray[0].jsonObject
        return JsonObject(r + mapOf("id" to JsonPrimitive(rid), "version" to JsonPrimitive(1), "review_state" to JsonPrimitive("pending_review")))
            .also { reports[rid] = it }
    }

    /** Someone else (a supervisor, a re-run) changes [rid]: [changes] merged in, one version up. */
    fun changeOnServer(rid: String, changes: Map<String, JsonElement>) {
        val r = reports.getValue(rid)
        reports[rid] = JsonObject(r + changes + ("version" to JsonPrimitive(r.version + 1)))
    }

    fun fault(match: (RecordedRequest) -> Boolean, respond: (RecordedRequest) -> MockResponse) {
        faults += match to respond
    }

    /** "METHOD path If-Match Idempotency-Key" of every request. */
    val log: List<String> get() = requests.map { "${it.method} ${it.url.encodedPath.removePrefix("/api/v1")} ${it.headers["If-Match"]} ${it.headers["Idempotency-Key"]}" }

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        faults.firstOrNull { it.first(request) }?.let { f ->
            faults.remove(f)
            return f.second(request)
        }
        if (request.headers["Authorization"] != "Bearer read-token") return problem(401, "unauthenticated")
        val seg = request.url.pathSegments.drop(2)
        if (seg.size != 3 || seg[0] != "reports" || request.method != "POST") return problem(404, "not_found")
        val rid = seg[1]
        val row = reports[rid] ?: return problem(404, "not_found")
        val body = request.body?.utf8().orEmpty()
        val idem = request.headers["Idempotency-Key"]
        val kind = seg[2]
        idem?.let { k ->
            keys["$rid/$k"]?.let { prev ->
                if (prev != "$kind:$body") return problem(422, "idempotency_key_reused")
                return replay(kind, row)
            }
        }
        val ifMatch = request.headers["If-Match"] ?: return problem(428, "precondition_required")
        if (ifMatch != "\"${row.version}\"") {
            return problem(412, "version_conflict", mapOf("current_version" to JsonPrimitive(row.version), "report" to row))
        }
        val req = FieldVoiceJson.parseToJsonElement(body).jsonObject
        if (row.state == "withdrawn") return problem(409, "invalid_transition")
        val changed: Map<String, JsonElement> = when (kind) {
            "confirmations" -> when (req["action"]!!.jsonPrimitive.content) {
                "confirm" -> if (row.state == "confirmed") return ok(row) else mapOf("review_state" to JsonPrimitive("confirmed"))
                "cancel" -> mapOf("review_state" to JsonPrimitive("withdrawn"))
                else -> emptyMap()
            }
            "revisions" -> req["ops"]!!.jsonArray.associate { op ->
                val o = op.jsonObject
                when (o["op"]!!.jsonPrimitive.content) {
                    "set_severity" -> "severity" to o["severity"]!!
                    "change_type" -> "type" to o["report_type"]!!
                    "move_pin" -> "location" to JsonObject(row["location"]!!.jsonObject + ("point" to o["point"]!!))
                    "set_field" -> "fields" to JsonObject(row["fields"]!!.jsonObject + (o["path"]!!.jsonPrimitive.content.substringAfterLast('/') to o["value"]!!))
                    else -> "title" to (row["title"] ?: JsonPrimitive(""))
                }
            }
            else -> return problem(404, "not_found")
        }
        val next = JsonObject(row + changed + ("version" to JsonPrimitive(row.version + 1)))
        reports[rid] = next
        idem?.let { keys["$rid/$it"] = "$kind:$body" }
        return if (kind == "confirmations") ok(next) else accepted(next)
    }

    private fun replay(kind: String, row: JsonObject) = if (kind == "confirmations") ok(row) else accepted(row)

    private fun ok(r: JsonObject) = json(200, r.toString(), r.version)

    private fun accepted(r: JsonObject) = json(202, """{"revision_id":"rev_${r.version}","version":${r.version}}""", r.version)

    private fun json(code: Int, body: String, version: Int) = MockResponse.Builder().code(code)
        .addHeader("Content-Type", "application/json").addHeader("ETag", "\"$version\"").body(body).build()

    fun problem(code: Int, problemCode: String, extra: Map<String, JsonElement> = emptyMap()): MockResponse {
        val p = JsonObject(
            mapOf(
                "type" to JsonPrimitive("about:blank"), "title" to JsonPrimitive(problemCode),
                "status" to JsonPrimitive(code), "code" to JsonPrimitive(problemCode),
            ) + extra,
        )
        return MockResponse.Builder().code(code).addHeader("Content-Type", "application/problem+json").body(p.toString()).build()
    }

    override fun close() = server.close()

    companion object {
        val JsonObject.version: Int get() = this["version"]!!.jsonPrimitive.int
        val JsonObject.state: String get() = this["review_state"]!!.jsonPrimitive.content
    }
}
