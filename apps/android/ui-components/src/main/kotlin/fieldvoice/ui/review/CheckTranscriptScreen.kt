package fieldvoice.ui.review

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.review.CheckPhase
import fieldvoice.capture.sdk.review.CheckPhoto
import fieldvoice.capture.sdk.review.CheckView
import fieldvoice.capture.sdk.review.DraftPreview
import fieldvoice.core.model.review.TranscriptCheck
import fieldvoice.core.model.review.TranscriptCheck.CheckWord
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.R
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.theme.FieldVoice
import java.text.DateFormat
import java.util.Date

object CheckTags {
    const val LIST = "check_list"
    /** A word: `check_word_<segment>_<word>`. */
    const val WORD = "check_word_"
    const val DRAFT = "check_draft"
    const val DRIVING = "check_driving"
    const val PHASE = "check_phase"
    const val EDIT_FIELD = "check_edit_field"
    const val EDIT_SAVE = "check_edit_save"
    const val EDIT_HEARD = "check_edit_heard"
    const val UNDO_ALL = "check_undo_all"
    /** A photo's keep box: `check_photo_<id>`. */
    const val PHOTO = "check_photo_"
    const val SUBMIT = "check_submit"
}

/**
 * "Check transcript" (Rscribe T7.6): the server's transcript of a Session before the report is made
 * from it. The scouter fixes words (low-confidence ones are marked), keeps or removes photos, and sends
 * it; the report follows in the existing review. While the server is still transcribing the phone's draft
 * is shown, marked as a draft.
 *
 * [driving]: the vehicle is moving, so the words and the editor are hidden behind a "park to check"
 * banner; the voice prompt ("yes confirm") is the way to check on the move.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CheckTranscriptScreen(
    view: CheckView,
    driving: Boolean,
    onSubmit: (TranscriptCheck, List<String>) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The scouter's edits live here until sent; a new transcript from the server (a refetch) starts over.
    var check by remember(view.sessionId, view.check?.transcript) { mutableStateOf(view.check) }
    var removed by remember(view.sessionId) { mutableStateOf(setOf<String>()) }
    var editing by remember { mutableStateOf<CheckWord?>(null) }
    val toCheck = view.phase == CheckPhase.TO_CHECK && check != null
    LazyColumn(
        modifier.fillMaxSize().testTag(CheckTags.LIST),
        contentPadding = PaddingValues(FieldSpacing.page),
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.md),
    ) {
        item {
            ScreenHeader(stringResource(R.string.check_title), onBack = onClose, backLabel = stringResource(R.string.review_back)) {
                val low = check?.lowCount ?: 0
                if (toCheck && low > 0) StatusBadge(pluralStringResource(R.plurals.check_low_words, low, low), BadgeTone.Attention)
            }
        }
        item { PhaseBanner(view, driving) }
        val c = check
        if (view.phase == CheckPhase.WAITING) {
            view.draft?.takeUnless { driving }?.let { d -> item { DraftCard(d) } }
            return@LazyColumn
        }
        if (!toCheck || c == null || driving) return@LazyColumn
        item {
            FieldCard(verticalSpacing = FieldSpacing.sm) {
                Text(stringResource(R.string.check_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (seg in c.words) {
                    FlowRow { for (w in seg) Word(w) { editing = w } }
                }
                if (c.replaced.isNotEmpty()) {
                    TextButton(
                        onClick = { check = c.reset() },
                        modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(CheckTags.UNDO_ALL),
                    ) { Text(stringResource(R.string.check_undo_all)) }
                }
            }
        }
        if (view.photos.isNotEmpty()) {
            item {
                Text(stringResource(R.string.check_photos), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.check_photos_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(view.photos, key = { it.id }) { p ->
                PhotoRow(p, kept = !p.refused && p.id !in removed) { keep ->
                    removed = if (keep) removed - p.id else removed + p.id
                }
            }
        }
        item {
            Button(
                onClick = { onSubmit(c, keptPhotos(view.photos, removed)) },
                modifier = Modifier.fillMaxWidth().heightIn(min = PRIMARY_TARGET).testTag(CheckTags.SUBMIT),
            ) { Text(stringResource(R.string.check_submit)) }
        }
    }
    val w = editing
    if (w != null && check != null) {
        WordDialog(
            w,
            onDismiss = { editing = null },
            onSave = { text -> check = check?.replace(w.key, text); editing = null },
        )
    }
}

/** The photos sent with the check: every one not refused and not removed, in the screen's order. */
internal fun keptPhotos(photos: List<CheckPhoto>, removed: Set<String>) =
    photos.filter { !it.refused && it.id !in removed }.map { it.id }

@Composable
private fun PhaseBanner(view: CheckView, driving: Boolean) {
    val m = Modifier.testTag(CheckTags.PHASE)
    when (view.phase) {
        CheckPhase.WAITING -> FieldBanner(
            stringResource(R.string.check_waiting_title), m,
            body = stringResource(if (view.draft != null && !driving) R.string.check_waiting_body else R.string.check_waiting_none),
            icon = Icons.Outlined.HourglassEmpty, tone = BannerTone.Info,
        )
        CheckPhase.TO_CHECK -> if (driving) {
            FieldBanner(
                stringResource(R.string.check_driving_title), Modifier.testTag(CheckTags.DRIVING),
                body = stringResource(R.string.check_driving_body), icon = Icons.Outlined.DirectionsCar, tone = BannerTone.Attention,
            )
        } else {
            val due = view.dueUtcMs
            when {
                view.afterReport -> FieldBanner(stringResource(R.string.check_after_report), m, icon = Icons.Outlined.Schedule, tone = BannerTone.Info)
                due != null -> FieldBanner(
                    stringResource(R.string.check_due, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(due))), m,
                    icon = Icons.Outlined.Schedule, tone = BannerTone.Info,
                )
            }
        }
        CheckPhase.SENDING -> FieldBanner(
            stringResource(R.string.check_sending_title), m, body = stringResource(R.string.check_sending_body),
            icon = Icons.Outlined.Sync, tone = BannerTone.Info,
        )
        CheckPhase.SENT -> FieldBanner(
            stringResource(R.string.check_sent_title), m, body = stringResource(R.string.check_sent_body),
            icon = Icons.Outlined.CloudDone, tone = BannerTone.Info,
        )
        CheckPhase.EXPIRED -> FieldBanner(
            stringResource(R.string.check_expired_title), m, body = stringResource(R.string.check_expired_body),
            icon = Icons.Outlined.Schedule, tone = BannerTone.Attention,
        )
        CheckPhase.FAILED -> FieldBanner(
            stringResource(R.string.check_failed_title), m,
            body = listOfNotNull(view.lastError, stringResource(R.string.check_failed_body)).joinToString(" "),
            icon = Icons.Outlined.ErrorOutline, tone = BannerTone.Error,
        )
    }
}

/** One word: ⚠ and an amber dashed underline when it may be wrong, the primary colour once changed. */
@Composable
private fun Word(w: CheckWord, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val amber = FieldVoice.colors.warning
    val low = w.low && !w.edited
    val removed = w.edited && w.text.isEmpty()
    val label = when {
        removed -> stringResource(R.string.check_word_removed, w.heard)
        w.edited -> stringResource(R.string.check_word_changed, w.text, w.heard)
        low -> stringResource(R.string.check_word_unsure, w.heard)
        else -> w.heard
    }
    Text(
        when {
            removed -> w.heard
            low -> "⚠" + w.heard
            else -> w.text
        },
        style = MaterialTheme.typography.bodyLarge,
        color = when {
            removed -> cs.onSurfaceVariant
            w.edited -> cs.primary
            else -> cs.onSurface
        },
        textDecoration = if (removed) TextDecoration.LineThrough else null,
        modifier = Modifier
            .heightIn(min = 40.dp)
            .background(if (low) amber.copy(alpha = 0.14f) else Color.Transparent, RoundedCornerShape(4.dp))
            .drawBehind {
                if (low) {
                    val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                    drawLine(amber, Offset(0f, size.height - 6f), Offset(size.width, size.height - 6f), 3f, pathEffect = dash)
                }
            }
            .clickable(onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = 3.dp, vertical = 8.dp)
            .testTag(CheckTags.WORD + "${w.key.segment}_${w.key.word}"),
    )
}

@Composable
private fun WordDialog(w: CheckWord, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(w.key) { mutableStateOf(w.text) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.check_edit_title, w.heard)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag(CheckTags.EDIT_FIELD))
                Text(stringResource(R.string.check_edit_hint), style = MaterialTheme.typography.bodySmall)
                if (w.edited) {
                    OutlinedButton(
                        onClick = { onSave(w.heard) },
                        modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(CheckTags.EDIT_HEARD),
                    ) { Text(stringResource(R.string.check_edit_heard)) }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(text) }, modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(CheckTags.EDIT_SAVE)) {
                Text(stringResource(R.string.review_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_cancel)) }
        },
    )
}

@Composable
private fun PhotoRow(p: CheckPhoto, kept: Boolean, onKeep: (Boolean) -> Unit) {
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(p.takenAtUtcMs))
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).padding(horizontal = FieldSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = kept,
                onCheckedChange = onKeep,
                enabled = !p.refused,
                modifier = Modifier.testTag(CheckTags.PHOTO + p.id),
            )
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.check_photo, p.kind.replaceFirstChar { it.uppercase() }, time), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(
                        when {
                            p.refused -> R.string.check_photo_refused
                            kept -> R.string.check_keep
                            else -> R.string.check_removed
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** The phone's own transcript while the server's is on its way: muted and italic, not the record. */
@Composable
private fun DraftCard(d: DraftPreview) {
    FieldCard(Modifier.testTag(CheckTags.DRAFT), verticalSpacing = FieldSpacing.sm) {
        StatusBadge(stringResource(R.string.review_draft_badge), BadgeTone.Neutral)
        Text(d.text, style = MaterialTheme.typography.bodyLarge, fontStyle = FontStyle.Italic, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
