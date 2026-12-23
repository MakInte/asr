package fieldvoice.core.assessment

import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.Severity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/** A material and how many, as `/fields/materials` stores it (extract.py's shape). */
data class MaterialCount(val code: String, val name: String, val unit: String, val quantity: Double)

/** What one tap or one sentence said about the damage. Null members weren't said. */
data class Assessment(
    val condition: ConditionOption? = null,
    val hazard: HazardOption? = null,
    val materials: List<MaterialCount> = emptyList(),
    val severity: Severity? = null,
) {
    val empty: Boolean get() = condition == null && hazard == null && materials.isEmpty() && severity == null
}

/** One report member to set: a `Revision.FieldEdit` once it has an id and a base version. */
data class FieldChange(val path: String, val value: JsonElement)

/**
 * The ten-second assessment (plan 14 T6.17, 15 APP-FRM-2..5): an asset condition, a hazard, materials with a
 * quantity and a severity, set by a few taps or by one sentence ("broken pole, wire down, two crossarms").
 * Options come from the org's catalogue, so what the phone offers is what the server reads from speech.
 *
 * Severity only goes up from here: a hazard brings its own severity, a safety hazard is at least high (the
 * server's rule, extract.py), and a lower spoken severity is ignored because only a supervisor may lower one.
 */
object QuickAssessment {
    val PATH_CONDITION = Revision.fieldPath("damage_code")
    val PATH_HAZARD = Revision.fieldPath("hazard")
    val PATH_SAFETY = Revision.fieldPath("safety_hazard")
    val PATH_MATERIALS = Revision.fieldPath("materials")

    /** Lower case, letters and digits only, single spaces: how phrases and sentences are compared. */
    fun words(s: String): String = s.lowercase(Locale.US).replace(Regex("[^a-z0-9.]+"), " ")
        .replace(Regex("(?<![0-9])\\.|\\.(?![0-9])"), " ").trim().replace(Regex("\\s+"), " ")

    fun parse(sentence: String, catalogue: Catalogue): Assessment {
        val text = words(sentence)
        if (text.isEmpty()) return Assessment()
        val hazard = catalogue.hazards.mapNotNull { h -> longest(text, h.phrases)?.let { h to it } }
            .maxWithOrNull(compareBy({ it.first.severity.ordinal }, { it.first.safety }, { it.second }))?.first
        val condition = catalogue.conditions.mapNotNull { c -> longest(text, c.phrases)?.let { c to it } }
            .maxByOrNull { it.second }?.first
        val materials = catalogue.materials.mapNotNull { m -> counted(text, m) }
        return Assessment(condition, hazard, materials, spokenSeverity(text))
    }

    /** The severity said outright: "critical", "high priority", "severity is low". */
    fun spokenSeverity(text: String): Severity? {
        val t = words(text)
        val level = "(critical|high|medium|low)"
        Regex("\\b$level (severity|priority)\\b").find(t)?.let { return Catalogue.severityOf(it.groupValues[1]) }
        Regex("\\b(severity|priority) (is )?$level\\b").find(t)?.let { return Catalogue.severityOf(it.groupValues[3]) }
        if (Regex("\\b(critical|emergency)\\b").containsMatchIn(t)) return Severity.CRITICAL
        return null
    }

    /** The severity [a] leads to from [current]: never lower. */
    fun severity(a: Assessment, current: Severity): Severity {
        var s = current
        a.hazard?.let { h ->
            s = maxOf(s, h.severity)
            if (h.safety) s = maxOf(s, Severity.HIGH)
        }
        a.severity?.let { s = maxOf(s, it) }
        return s
    }

    /**
     * The edits [a] makes to a report now at [current] severity with [fields]; nothing for what is already so.
     * Materials merge with the report's by code, the new quantity winning.
     */
    fun changes(a: Assessment, current: Severity, fields: Map<String, JsonElement>): List<FieldChange> {
        val out = mutableListOf<FieldChange>()
        a.condition?.let { if (text(fields["damage_code"]) != it.code) out += FieldChange(PATH_CONDITION, JsonPrimitive(it.code)) }
        a.hazard?.let { h ->
            if (text(fields["hazard"]) != h.code) out += FieldChange(PATH_HAZARD, JsonPrimitive(h.code))
            if (h.safety && (fields["safety_hazard"] as? JsonPrimitive)?.content != "true") out += FieldChange(PATH_SAFETY, JsonPrimitive(true))
        }
        if (a.materials.isNotEmpty()) {
            val merged = mergeMaterials(fields["materials"], a.materials)
            if (merged != fields["materials"]) out += FieldChange(PATH_MATERIALS, merged)
        }
        val s = severity(a, current)
        if (s > current) out += FieldChange(Revision.SEVERITY, JsonPrimitive(s.name.lowercase(Locale.US)))
        return out
    }

    /** The report's materials ([existing], extract.py's array) with [added] put in by code. */
    fun mergeMaterials(existing: JsonElement?, added: List<MaterialCount>): JsonArray {
        val rows = (existing as? JsonArray).orEmpty().filterIsInstance<JsonObject>().toMutableList()
        for (m in added) {
            val row = buildJsonObject {
                put("code", m.code); put("name", m.name); put("unit", m.unit); put("quantity", m.quantity)
            }
            val i = rows.indexOfFirst { text(it["code"]) == m.code }
            if (i >= 0) rows[i] = row else rows += row
        }
        return JsonArray(rows)
    }

    /** The edit that sets [m]'s quantity on the report; zero or less takes it off. Null when that's already so. */
    fun setQuantity(fields: Map<String, JsonElement>, m: MaterialCount): FieldChange? {
        val now = fields["materials"]
        val next = if (m.quantity > 0) mergeMaterials(now, listOf(m))
        else JsonArray((now as? JsonArray).orEmpty().filter { (it as? JsonObject)?.let { o -> text(o["code"]) } != m.code })
        return if (next == (now ?: JsonArray(emptyList()))) null else FieldChange(PATH_MATERIALS, next)
    }

    /** The materials a report lists, as counts; rows without a code or quantity are skipped. */
    fun materialsOf(fields: Map<String, JsonElement>): List<MaterialCount> =
        (fields["materials"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { o ->
            val code = text(o["code"]) ?: return@mapNotNull null
            val q = (o["quantity"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            MaterialCount(code, text(o["name"]) ?: code, text(o["unit"]) ?: "", q)
        }

    /** How a quantity reads: "2", "2.5". */
    fun quantityText(q: Double): String = if (q == Math.floor(q) && q < 1e9) q.toLong().toString() else q.toString()

    /** The longest of [phrases] in [text] as whole words (a trailing "s" or "es" allowed), by length. */
    internal fun longest(text: String, phrases: List<String>): Int? =
        phrases.filter { p -> p.isNotEmpty() && Regex("(^| )${Regex.escape(p)}(e?s)?( |$)").containsMatchIn(text) }
            .maxOfOrNull { it.length }

    private fun counted(text: String, m: CatalogueMaterial): MaterialCount? {
        val phrases = listOf(words(m.name), words(m.code.replace('_', ' '))).filter { it.isNotEmpty() }.distinct()
            .sortedByDescending { it.length }
        for (p in phrases) {
            val r = Regex("(?:^| )(?:([0-9]+(?:\\.[0-9]+)?|${NUMBERS.keys.joinToString("|")}) )?${Regex.escape(p)}(?:e?s)?(?= |$)")
            val hit = r.find(text) ?: continue
            val q = hit.groupValues[1].let { it.toDoubleOrNull() ?: NUMBERS[it] ?: 1.0 }
            if (q <= 0) continue
            return MaterialCount(m.code, m.name, m.unit, q)
        }
        return null
    }

    private fun text(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    private val NUMBERS = mapOf(
        "a" to 1.0, "an" to 1.0, "one" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0, "five" to 5.0,
        "six" to 6.0, "seven" to 7.0, "eight" to 8.0, "nine" to 9.0, "ten" to 10.0, "eleven" to 11.0,
        "twelve" to 12.0, "a couple of" to 2.0, "a few" to 3.0,
    ).toList().sortedByDescending { it.first.length }.toMap()
}
