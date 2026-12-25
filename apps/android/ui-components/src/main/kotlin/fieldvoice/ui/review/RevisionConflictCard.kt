package fieldvoice.ui.review

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import fieldvoice.core.model.review.ConflictDiff
import fieldvoice.core.model.review.RevisionConflict
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing

/**
 * Labels from the app (strings.xml). [keys] names a [ConflictDiff.key] (`/severity`, `/fields/hazard`…);
 * a field without a name shows its key with spaces. [kinds] says what the worker did (`confirm`,
 * `discard`, `escalate`…).
 */
data class ConflictLabels(
    val title: String,
    val yours: String,
    val theirs: String,
    val keepMine: String,
    val useTheirs: String,
    val none: String,
    val keys: Map<String, String> = emptyMap(),
    val kinds: Map<String, String> = emptyMap(),
) {
    fun key(k: String): String = keys[k] ?: k.substringAfterLast('/').replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/**
 * 08 §6.5 conflict UI (T4.5), as the Field Crew design's action card: the report's title, then "Your
 * manager or the system updated this report" and what the worker did. Each value that differs shows the
 * worker's and the server's side by side; Keep mine sends the worker's revision again on top of the
 * server's version, Use theirs drops it. Buttons are 56 dp (08 §1.10 secondary), side by side.
 */
@Composable
fun RevisionConflictCard(
    conflict: RevisionConflict,
    labels: ConflictLabels,
    onKeepMine: () -> Unit,
    onTakeTheirs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    FieldCard(modifier, container = cs.surfaceContainerLow) {
        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
            conflict.title?.takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            val what = listOfNotNull(labels.title, labels.kinds[conflict.kind]).joinToString(" · ")
            Text(what, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
        }
        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
            Row(Modifier.fillMaxWidth()) {
                Text("", Modifier.weight(1f))
                Text(labels.yours, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                Text(labels.theirs, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
            }
            conflict.diffs.forEach { d -> DiffRow(d, labels) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            val button = Modifier.weight(1f).heightIn(min = 56.dp)
            OutlinedButton(
                onKeepMine, button,
                colors = ButtonDefaults.outlinedButtonColors(containerColor = cs.surfaceContainerLowest, contentColor = cs.onSurface),
                border = BorderStroke(1.dp, cs.outlineVariant),
            ) { Text(labels.keepMine, style = MaterialTheme.typography.labelLarge) }
            Button(onTakeTheirs, button) { Text(labels.useTheirs, style = MaterialTheme.typography.labelLarge) }
        }
    }
}

@Composable
private fun DiffRow(d: ConflictDiff, labels: ConflictLabels) {
    Row(Modifier.fillMaxWidth()) {
        Text(labels.key(d.key), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        Text(d.mine.ifEmpty { labels.none }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(d.theirs.ifEmpty { labels.none }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}
