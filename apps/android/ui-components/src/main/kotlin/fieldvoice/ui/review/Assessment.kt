package fieldvoice.ui.review

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import fieldvoice.core.assessment.Assessment
import fieldvoice.core.assessment.Catalogue
import fieldvoice.core.assessment.Checklists
import fieldvoice.core.assessment.FieldChange
import fieldvoice.core.assessment.MaterialCount
import fieldvoice.core.assessment.QuickAssessment
import fieldvoice.core.assessment.Template
import fieldvoice.core.assessment.TemplateItem
import fieldvoice.core.model.review.Severity
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.GroupDivider
import fieldvoice.ui.components.R
import fieldvoice.ui.components.SectionHeader
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** The org's catalogue on the phone (T8.2); null until it has synced, and then the assessment isn't offered. */
val LocalCatalogue = compositionLocalOf<Catalogue?> { null }

object AssessmentTags {
    const val SECTION = "assess_section"
    const val SAY = "assess_say"
    const val SAY_FIELD = "assess_say_field"
    const val SAY_SAVE = "assess_say_save"
    const val UNDERSTOOD = "assess_understood"
    const val MORE_MATERIALS = "assess_more_materials"
    const val CHECKLIST = "assess_checklist"
    const val CHECKLIST_SAVE = "assess_checklist_save"
    const val CHECKLIST_LEFT = "assess_checklist_left"
    fun condition(code: String) = "assess_condition_$code"
    fun hazard(code: String) = "assess_hazard_$code"
    fun material(code: String) = "assess_material_$code"
    fun more(code: String) = "assess_more_$code"
    fun fewer(code: String) = "assess_fewer_$code"
    fun item(id: String) = "assess_item_$id"
    fun answer(id: String, value: String) = "assess_item_${id}_$value"
}

/** Unused materials shown before "More". */
private const val FIRST_MATERIALS = 6

/**
 * The ten-second assessment (plan 14 T6.17, 15 APP-FRM-2..5): big chips for the asset's condition, the hazard
 * and the materials, a sentence box, and the report type's checklist. One tap on each sets them, so three taps
 * make an assessment; [onChanges] gets the field edits ([QuickAssessment.changes]), severity only ever raised.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AssessmentSection(
    catalogue: Catalogue,
    type: String,
    fields: Map<String, JsonElement>,
    severity: Severity,
    onChanges: (List<FieldChange>) -> Unit,
    onSay: () -> Unit,
    onChecklist: (Template) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val hazard = (fields["hazard"] as? JsonPrimitive)?.content
    val condition = (fields["damage_code"] as? JsonPrimitive)?.content
    val used = QuickAssessment.materialsOf(fields)
    var allMaterials by remember { mutableStateOf(false) }
    val apply = { a: Assessment -> QuickAssessment.changes(a, severity, fields).takeIf { it.isNotEmpty() }?.let(onChanges) }

    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm), modifier = Modifier.testTag(AssessmentTags.SECTION)) {
        SectionHeader(stringResource(R.string.assess_title))
        FieldCard {
            OutlinedButton(onClick = onSay, modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).testTag(AssessmentTags.SAY)) {
                Icon(Icons.Outlined.RecordVoiceOver, null, Modifier.size(20.dp))
                Text("  " + stringResource(R.string.assess_say))
            }
            if (catalogue.conditions.isNotEmpty()) {
                Label(stringResource(R.string.assess_condition))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    catalogue.conditions.forEach { c ->
                        BigChip(c.name, selected = c.code == condition, tag = AssessmentTags.condition(c.code)) { apply(Assessment(condition = c)) }
                    }
                }
            }
            if (catalogue.hazards.isNotEmpty()) {
                Label(stringResource(R.string.assess_hazard))
                val safety = stringResource(R.string.assess_safety)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    catalogue.hazards.forEach { h ->
                        BigChip(h.name, selected = h.code == hazard, tag = AssessmentTags.hazard(h.code), warning = if (h.safety) safety else null) {
                            apply(Assessment(hazard = h))
                        }
                    }
                }
            }
            if (catalogue.materials.isNotEmpty()) {
                Label(stringResource(R.string.assess_materials))
                used.forEach { m -> QuantityRow(m) { q -> QuickAssessment.setQuantity(fields, m.copy(quantity = q))?.let { onChanges(listOf(it)) } } }
                val unused = catalogue.materials.filter { m -> used.none { it.code == m.code } }
                val shown = if (allMaterials) unused else unused.take(FIRST_MATERIALS)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    shown.forEach { m ->
                        BigChip("+ " + m.name, selected = false, tag = AssessmentTags.material(m.code)) {
                            QuickAssessment.setQuantity(fields, MaterialCount(m.code, m.name, m.unit, 1.0))?.let { onChanges(listOf(it)) }
                        }
                    }
                    if (unused.size > shown.size) {
                        TextButton(onClick = { allMaterials = true }, modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(AssessmentTags.MORE_MATERIALS)) {
                            Text(stringResource(R.string.assess_more_materials, unused.size - shown.size))
                        }
                    }
                }
            }
            Checklists.forType(type, catalogue)?.let { t ->
                GroupDivider()
                val answers = Checklists.answersOf(fields, t)
                val total = t.body.items.count { it.kind != TemplateItem.PHOTO }
                Surface(onClick = { onChecklist(t) }, color = cs.surfaceContainerLowest, modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).testTag(AssessmentTags.CHECKLIST)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                        Icon(Icons.Outlined.Checklist, null, tint = cs.primary)
                        Column(Modifier.weight(1f)) {
                            Text(t.name, style = MaterialTheme.typography.titleMedium, color = cs.onSurface)
                            Text(stringResource(R.string.assess_checklist_answered, answers.size, total), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) = Text(
    text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.semantics { heading() },
)

/** A glove-sized chip (56 dp); [warning] marks a safety hazard with an icon and says so. */
@Composable
private fun BigChip(text: String, selected: Boolean, tag: String, warning: String? = null, onClick: () -> Unit) {
    val state = stringResource(if (selected) R.string.assess_selected else R.string.assess_not_selected)
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(text, style = MaterialTheme.typography.titleSmall) },
        leadingIcon = warning?.let { w -> { Icon(Icons.Outlined.WarningAmber, w, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error) } },
        modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(tag).semantics { stateDescription = state },
    )
}

/** A material on the report: its name, "−", how many, "+". */
@Composable
private fun QuantityRow(m: MaterialCount, onQuantity: (Double) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
        Text(m.name, style = MaterialTheme.typography.titleMedium, color = cs.onSurface, modifier = Modifier.weight(1f))
        Stepper(
            value = QuickAssessment.quantityText(m.quantity) + (m.unit.takeIf { it.isNotEmpty() && it != "each" }?.let { " $it" } ?: ""),
            lessLabel = stringResource(R.string.assess_fewer, m.name),
            moreLabel = stringResource(R.string.assess_more, m.name),
            lessTag = AssessmentTags.fewer(m.code), moreTag = AssessmentTags.more(m.code),
            onLess = { onQuantity(m.quantity - 1) }, onMore = { onQuantity(m.quantity + 1) },
        )
    }
}

@Composable
private fun Stepper(value: String, lessLabel: String, moreLabel: String, lessTag: String, moreTag: String, onLess: () -> Unit, onMore: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = onLess, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(SECONDARY_TARGET).testTag(lessTag).semantics { contentDescription = lessLabel }) {
            Text("−", style = MaterialTheme.typography.titleLarge)
        }
        Text(value, style = MaterialTheme.typography.titleMedium, modifier = Modifier.widthIn(min = 56.dp).padding(horizontal = FieldSpacing.sm))
        OutlinedButton(onClick = onMore, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(SECONDARY_TARGET).testTag(moreTag).semantics { contentDescription = moreLabel }) {
            Text("+", style = MaterialTheme.typography.titleLarge)
        }
    }
}

/**
 * "Describe in one sentence": typed, or dictated with the keyboard's microphone. What it understood shows as
 * it is written; Save makes the edits.
 */
@Composable
internal fun SentenceDialog(catalogue: Catalogue, onDismiss: () -> Unit, onSave: (Assessment) -> Unit) {
    var text by remember { mutableStateOf("") }
    val understood = remember(text, catalogue) { QuickAssessment.parse(text, catalogue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.assess_say)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    text, { text = it },
                    placeholder = { Text(stringResource(R.string.assess_say_hint)) },
                    modifier = Modifier.fillMaxWidth().testTag(AssessmentTags.SAY_FIELD),
                )
                Text(
                    if (understood.empty) stringResource(R.string.assess_nothing) else stringResource(R.string.assess_understood, summary(understood)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag(AssessmentTags.UNDERSTOOD),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(understood) }, enabled = !understood.empty, modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(AssessmentTags.SAY_SAVE)) {
                Text(stringResource(R.string.review_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_cancel)) } },
    )
}

@Composable
private fun summary(a: Assessment): String = listOfNotNull(
    a.condition?.name,
    a.hazard?.name,
    a.materials.takeIf { it.isNotEmpty() }?.joinToString { "${QuickAssessment.quantityText(it.quantity)} × ${it.name}" },
    a.severity?.let { stringResource(R.string.assess_severity_said, it.name.lowercase()) },
).joinToString(" · ")

/**
 * A checklist template's items, answered on screen: ticks, yes or no, a choice, a number with − and +, some
 * text. Photo items say which photo to take. Save keeps whatever is answered; the required ones still open are
 * counted, not enforced, so a partial answer is never lost.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChecklistDialog(template: Template, initial: Map<String, JsonElement>, onDismiss: () -> Unit, onSave: (Map<String, JsonElement>) -> Unit) {
    val answers = remember { mutableStateMapOf<String, JsonElement>().apply { putAll(initial) } }
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(template.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                template.body.intro?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant) }
                template.body.items.forEach { item ->
                    Column(Modifier.testTag(AssessmentTags.item(item.id)), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                        val label = item.text + if (item.required && item.kind != TemplateItem.PHOTO) " *" else ""
                        when (item.kind) {
                            TemplateItem.CHECK -> {
                                val on = (answers[item.id] as? JsonPrimitive)?.content == "true"
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET)
                                        .toggleable(on, role = Role.Checkbox) { if (it) answers[item.id] = JsonPrimitive(true) else answers.remove(item.id) }
                                        .testTag(AssessmentTags.answer(item.id, "check")),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = on, onCheckedChange = null)
                                    Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = FieldSpacing.sm))
                                }
                            }
                            TemplateItem.YES_NO -> {
                                Text(label, style = MaterialTheme.typography.bodyLarge)
                                val now = (answers[item.id] as? JsonPrimitive)?.content
                                Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                                    BigChip(stringResource(R.string.assess_yes), now == "true", AssessmentTags.answer(item.id, "yes")) { answers[item.id] = JsonPrimitive(true) }
                                    BigChip(stringResource(R.string.assess_no), now == "false", AssessmentTags.answer(item.id, "no")) { answers[item.id] = JsonPrimitive(false) }
                                }
                            }
                            TemplateItem.CHOICE -> {
                                Text(label, style = MaterialTheme.typography.bodyLarge)
                                val now = (answers[item.id] as? JsonPrimitive)?.content
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                                    item.choices.orEmpty().forEachIndexed { i, c ->
                                        BigChip(c, now == c, AssessmentTags.answer(item.id, i.toString())) { answers[item.id] = JsonPrimitive(c) }
                                    }
                                }
                            }
                            TemplateItem.NUMBER -> {
                                Text(label, style = MaterialTheme.typography.bodyLarge)
                                val now = (answers[item.id] as? JsonPrimitive)?.doubleOrNull
                                val start = item.min ?: 0.0
                                fun set(v: Double) {
                                    val clamped = v.coerceIn(item.min ?: Double.NEGATIVE_INFINITY, item.max ?: Double.POSITIVE_INFINITY)
                                    answers[item.id] = JsonPrimitive(clamped)
                                }
                                Stepper(
                                    value = now?.let { QuickAssessment.quantityText(it) + (item.unit?.let { u -> " $u" } ?: "") } ?: "—",
                                    lessLabel = stringResource(R.string.assess_fewer, item.text),
                                    moreLabel = stringResource(R.string.assess_more, item.text),
                                    lessTag = AssessmentTags.answer(item.id, "less"), moreTag = AssessmentTags.answer(item.id, "more"),
                                    onLess = { set(now?.minus(1) ?: start) }, onMore = { set(now?.plus(1) ?: start) },
                                )
                            }
                            TemplateItem.TEXT -> {
                                Text(label, style = MaterialTheme.typography.bodyLarge)
                                OutlinedTextField(
                                    (answers[item.id] as? JsonPrimitive)?.content.orEmpty(),
                                    { v -> if (v.isBlank()) answers.remove(item.id) else answers[item.id] = JsonPrimitive(v) },
                                    modifier = Modifier.fillMaxWidth().testTag(AssessmentTags.answer(item.id, "text")),
                                )
                            }
                            TemplateItem.PHOTO -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                                Icon(Icons.Outlined.PhotoCamera, null, tint = cs.onSurfaceVariant)
                                Column {
                                    Text(item.text, style = MaterialTheme.typography.bodyLarge)
                                    Text(stringResource(R.string.assess_photo_hint), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                val left = Checklists.missing(template, answers).size
                if (left > 0) {
                    Text(stringResource(R.string.assess_checklist_left, left), style = MaterialTheme.typography.labelLarge, color = cs.error, modifier = Modifier.testTag(AssessmentTags.CHECKLIST_LEFT))
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(answers.toMap()) }, modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(AssessmentTags.CHECKLIST_SAVE)) {
                Text(stringResource(R.string.review_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_cancel)) } },
    )
}
