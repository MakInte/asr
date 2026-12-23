package fieldvoice.core.assessment

import fieldvoice.core.model.review.Revision
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Per-report-type checklists (plan 14 T6.17): the org's checklist template whose code is the report type's
 * name (`utility.pole_damage@1.0.0` → `pole_damage`), else its `damage_checklist`. Answers are stored on the
 * report as structured fields, at `/fields/checklist`:
 * `{"template": code, "version": n, "answers": {itemId: value}}`, so a reader knows which version was answered.
 *
 * Photo items are answered by taking the photo (T6.10); the checklist only says one is wanted.
 */
object Checklists {
    const val DEFAULT_CODE = "damage_checklist"
    val PATH = Revision.fieldPath("checklist")

    /** `utility.pole_damage@1.0.0` → `pole_damage`. */
    fun typeCode(type: String): String = type.substringBefore('@').substringAfterLast('.')

    fun forType(type: String, catalogue: Catalogue): Template? {
        val lists = catalogue.checklists
        return lists.firstOrNull { it.code == typeCode(type) } ?: lists.firstOrNull { it.code == DEFAULT_CODE }
    }

    /** Is [value] an answer to [item]? A tick, a yes or no, some text, a number in range, one of the choices. */
    fun valid(item: TemplateItem, value: JsonElement?): Boolean {
        val p = value as? JsonPrimitive ?: return false
        return when (item.kind) {
            TemplateItem.CHECK -> p.booleanOrNull == true
            TemplateItem.YES_NO -> !p.isString && p.booleanOrNull != null
            TemplateItem.TEXT -> p.isString && p.content.isNotBlank()
            TemplateItem.NUMBER -> !p.isString && p.doubleOrNull?.let { n ->
                (item.min == null || n >= item.min) && (item.max == null || n <= item.max)
            } == true
            TemplateItem.CHOICE -> p.isString && p.content in item.choices.orEmpty()
            else -> false
        }
    }

    /** Required items still unanswered (photos aside: the camera answers those). */
    fun missing(t: Template, answers: Map<String, JsonElement>): List<TemplateItem> =
        t.body.items.filter { it.required && it.kind != TemplateItem.PHOTO && !valid(it, answers[it.id]) }

    fun encode(t: Template, answers: Map<String, JsonElement>): JsonObject = buildJsonObject {
        put("template", t.code)
        put("version", t.version)
        put("answers", JsonObject(t.body.items.mapNotNull { i -> answers[i.id]?.takeIf { valid(i, it) }?.let { i.id to it } }.toMap()))
    }

    /** The answers stored on a report for [t] (any version of it: item ids carry over); empty if another template's. */
    fun answersOf(fields: Map<String, JsonElement>, t: Template): Map<String, JsonElement> {
        val o = fields["checklist"] as? JsonObject ?: return emptyMap()
        if ((o["template"] as? JsonPrimitive)?.content != t.code) return emptyMap()
        val stored = o["answers"] as? JsonObject ?: return emptyMap()
        val ids = t.body.items.associateBy { it.id }
        return stored.filter { (k, v) -> ids[k]?.let { valid(it, v) } == true }
    }

    /** Which version [fields] answered, if any. */
    fun versionOf(fields: Map<String, JsonElement>): Int? =
        ((fields["checklist"] as? JsonObject)?.get("version") as? JsonPrimitive)?.intOrNull

    /**
     * A spoken answer to [item]: "yes"/"done"/"checked", "no", a number ("thirty five" isn't read; digits are),
     * a choice by name, or the words themselves for a text item. Null when it doesn't answer.
     */
    fun fromSpeech(item: TemplateItem, said: String): JsonElement? {
        val w = QuickAssessment.words(said)
        if (w.isEmpty()) return null
        val yes = Regex("^(yes|yeah|yep|done|checked|check|correct|affirmative|true)\\b").containsMatchIn(w)
        val no = Regex("^(no|nope|not|negative|false)\\b").containsMatchIn(w)
        return when (item.kind) {
            TemplateItem.CHECK -> if (yes) JsonPrimitive(true) else null
            TemplateItem.YES_NO -> when { yes -> JsonPrimitive(true); no -> JsonPrimitive(false); else -> null }
            TemplateItem.NUMBER -> Regex("[0-9]+(\\.[0-9]+)?").find(w)?.value?.toDouble()?.let(::JsonPrimitive)?.takeIf { valid(item, it) }
            TemplateItem.CHOICE -> item.choices.orEmpty().filter { c -> QuickAssessment.longest(w, listOf(QuickAssessment.words(c))) != null }
                .maxByOrNull { it.length }?.let(::JsonPrimitive)
            TemplateItem.TEXT -> JsonPrimitive(said.trim())
            else -> null
        }
    }
}
