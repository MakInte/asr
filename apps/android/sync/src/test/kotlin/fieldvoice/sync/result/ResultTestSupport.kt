package fieldvoice.sync.result

import fieldvoice.core.model.session.FieldVoiceJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** The contract's review-bundle fixtures (`schemas/fixtures/review-bundle/`), shared with the stub server (T4.1). */
object Fixtures {
    val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"), "fixtures/review-bundle")

    val names: List<String> = dir.listFiles().orEmpty().filter { it.name.endsWith(".json") }.map { it.name.removeSuffix(".json") }.sorted()

    /**
     * Fixture [name] as the server returns it for [sid], the way the stub does: the session id and report
     * ids substituted. [version] overrides the report's version (a later revision).
     */
    fun bundle(name: String, sid: String, version: Int? = null): String {
        val root = FieldVoiceJson.parseToJsonElement(File(dir, "$name.json").readText()) as JsonObject
        val session = JsonObject((root["session"] as JsonObject) + ("id" to JsonPrimitive(sid)))
        val reports = (root["reports"] as JsonArray).mapIndexed { i, r ->
            val o = r as JsonObject
            JsonObject(o + ("id" to JsonPrimitive(reportId(sid, i))) + (version?.let { mapOf("version" to JsonPrimitive(it)) } ?: emptyMap()))
        }
        return JsonObject(root + ("session" to session) + ("reports" to JsonArray(reports))).toString()
    }

    fun reportId(sid: String, i: Int = 0) = "rpt_${sid.lowercase()}_$i"
}
