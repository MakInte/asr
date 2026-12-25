package fieldvoice.core.model.review

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * The wider fields of a report (Rscribe T7.27; review-bundle `$defs/fields`), read from [Report.fields].
 * A field that is missing, null or of another type reads as absent: an older server sends none of them,
 * and the bundle keeps `fields` open. `unknown` road access or crew reads as absent too.
 */
data class ReportDetails(
    /** One line for the dispatcher's live feed. */
    val headline: String? = null,
    /** clear, blocked or flooded. */
    val roadAccess: String? = null,
    /** line, tree, pole, transformer, substation, underground, service or none. */
    val crewTypeNeeded: String? = null,
    val equipment: List<String> = emptyList(),
    /** A message the scouter asked to pass on to the crew. */
    val notesForOthers: String? = null,
    /** The scouter's own words for where. */
    val locationPhrases: List<String> = emptyList(),
    /** Photos the scouter named by number. */
    val photoRefs: List<PhotoRef> = emptyList(),
) {
    companion object {
        fun of(fields: JsonObject): ReportDetails = ReportDetails(
            headline = fields.text("dispatcher_headline"),
            roadAccess = fields.text("road_access")?.takeUnless { it == UNKNOWN },
            crewTypeNeeded = fields.text("crew_type_needed")?.takeUnless { it == UNKNOWN },
            equipment = fields.texts("equipment_needed"),
            notesForOthers = fields.text("notes_for_others"),
            locationPhrases = fields.texts("location_phrases"),
            photoRefs = (fields["photo_refs"] as? JsonArray).orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val n = (o["photo"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return@mapNotNull null
                PhotoRef(n, (o["about"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty())
            }.filter { it.photo >= 1 }.distinctBy { it.photo },
        )

        private const val UNKNOWN = "unknown"

        private fun JsonObject.text(key: String): String? = this[key].string()

        private fun JsonObject.texts(key: String): List<String> =
            (this[key] as? JsonArray).orEmpty().mapNotNull { it.string() }

        private fun JsonElement?.string(): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/**
 * A photo the scouter named: [photo] counts the session's photos in the order they were taken, from 1
 * ("the second photo" is 2). The photos may upload after the report, so it is a number, not an id.
 */
data class PhotoRef(val photo: Int, val about: String)

/** The report's wider fields (T7.27). */
val Report.details: ReportDetails get() = ReportDetails.of(fields)
