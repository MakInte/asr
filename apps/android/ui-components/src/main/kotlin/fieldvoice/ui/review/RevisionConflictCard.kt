package fieldvoice.ui.review

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import fieldvoice.core.model.review.ConflictDiff
import fieldvoice.core.model.review.RevisionConflict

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
 * 08 §6.5 conflict UI (T4.5): "Your manager or the system updated this report". Each value that differs
 * shows the worker's and the server's side by side; Keep mine sends the worker's revision again on top of
 * the server's version, Use theirs drops it. Buttons are 56 dp (08 §1.10 secondary).
 */
@Composable
fun RevisionConflictCard(
    conflict: RevisionConflict,
    labels: ConflictLabels,
    onKeepMine: () -> Unit,
    onTakeTheirs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(labels.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
            val what = listOfNotNull(conflict.title, labels.kinds[conflict.kind]).joinToString(" · ")
            if (what.isNotEmpty()) Text(what, style = MaterialTheme.typography.bodyLarge)
            Row(Modifier.fillMaxWidth()) {
                Text("", Modifier.weight(1f))
                Text(labels.yours, Modifier.weight(1f), fontWeight = FontWeight.Bold)
                Text(labels.theirs, Modifier.weight(1f), fontWeight = FontWeight.Bold)
            }
            conflict.diffs.forEach { d -> DiffRow(d, labels) }
            val button = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            Button(onKeepMine, button) { Text(labels.keepMine) }
            OutlinedButton(onTakeTheirs, button) { Text(labels.useTheirs) }
        }
    }
}

@Composable
private fun DiffRow(d: ConflictDiff, labels: ConflictLabels) {
    Row(Modifier.fillMaxWidth()) {
        Text(labels.key(d.key), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(d.mine.ifEmpty { labels.none }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(d.theirs.ifEmpty { labels.none }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}
