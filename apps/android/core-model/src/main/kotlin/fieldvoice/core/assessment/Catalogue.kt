package fieldvoice.core.assessment

import fieldvoice.core.model.review.Severity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * `getCatalogue` (plan 1.6, T8.2): the org's lists, materials and newest templates, kept on the phone so the
 * damage checklist and severity form work with no signal. Decoded with `FieldVoiceJson` (snake_case).
 */
@Serializable
data class Catalogue(
    val lists: Map<String, List<CatalogueItem>> = emptyMap(),
    val materials: List<CatalogueMaterial> = emptyList(),
    val templates: List<Template> = emptyList(),
    val etag: String = "",
) {
    fun list(name: String): List<CatalogueItem> = lists[name].orEmpty().sortedWith(compareBy({ it.sort }, { it.name }))

    /** The org's hazard types: what to say, how severe, whether a safety hazard. */
    val hazards: List<HazardOption>
        get() = list(HAZARD_TYPE).map { i ->
            HazardOption(
                code = i.code, name = i.name,
                phrases = phrases(i),
                severity = severityOf(i.attr("severity")) ?: Severity.MEDIUM,
                safety = i.attr("safety").equals("yes", ignoreCase = true) || i.flag("safety") == true,
            )
        }

    /** The asset conditions (15 APP-FRM-2), from the `damage_code` list. */
    val conditions: List<ConditionOption>
        get() = list(DAMAGE_CODE).map { ConditionOption(it.code, it.name, phrases(it)) }

    /** Newest version of each checklist template. */
    val checklists: List<Template>
        get() = templates.filter { it.kind == Template.CHECKLIST }.groupBy { it.code }.map { (_, v) -> v.maxBy { it.version } }

    companion object {
        const val HAZARD_TYPE = "hazard_type"
        const val DAMAGE_CODE = "damage_code"

        fun severityOf(s: String?): Severity? = s?.let { v -> Severity.entries.firstOrNull { it.name.equals(v.trim(), ignoreCase = true) } }

        /** What a worker may say for an item: its name (each side of an "or"), its code as words, its `spoken` attr. */
        internal fun phrases(i: CatalogueItem): List<String> {
            val out = linkedSetOf<String>()
            out += i.name
            i.name.split(Regex("\\s+or\\s+|/", RegexOption.IGNORE_CASE)).takeIf { it.size > 1 }?.let(out::addAll)
            out += i.code.replace('_', ' ')
            i.attr("spoken")?.split(',')?.let(out::addAll)
            return out.map { QuickAssessment.words(it) }.filter { it.isNotEmpty() }.distinct()
        }
    }
}

@Serializable
data class CatalogueItem(val code: String, val name: String, val attrs: JsonObject = JsonObject(emptyMap()), val sort: Int = 0) {
    fun attr(key: String): String? = (attrs[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun flag(key: String): Boolean? = (attrs[key] as? JsonPrimitive)?.booleanOrNull
}

@Serializable
data class CatalogueMaterial(val code: String, val name: String, val unit: String, val category: String? = null)

/** An org's checklist or briefing template (template.schema.json); versions are immutable. */
@Serializable
data class Template(val code: String, val version: Int, val kind: String, val name: String, val body: TemplateBody) {
    companion object {
        const val CHECKLIST = "checklist"
    }
}

@Serializable
data class TemplateBody(val intro: String? = null, val items: List<TemplateItem> = emptyList())

@Serializable
data class TemplateItem(
    val id: String,
    val text: String,
    val kind: String,
    val spoken: String? = null,
    val required: Boolean = true,
    val choices: List<String>? = null,
    val unit: String? = null,
    val min: Double? = null,
    val max: Double? = null,
) {
    companion object {
        const val CHECK = "check"
        const val YES_NO = "yes_no"
        const val TEXT = "text"
        const val NUMBER = "number"
        const val CHOICE = "choice"
        const val PHOTO = "photo"
    }
}

data class HazardOption(val code: String, val name: String, val phrases: List<String>, val severity: Severity, val safety: Boolean)

data class ConditionOption(val code: String, val name: String, val phrases: List<String>)
