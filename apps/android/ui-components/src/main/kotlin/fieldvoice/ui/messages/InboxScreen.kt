package fieldvoice.ui.messages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.components.StatusBadge

/** A dispatch message as the inbox shows it (Rscribe T7.17); the app maps its Room row to this. */
data class InboxItem(
    val id: String,
    val from: String,
    val crew: String?,
    /** "2:41 PM", "Yesterday 9:05 AM": formatted by the app. */
    val sentAt: String,
    val text: String,
    val urgent: Boolean,
    val state: InboxItemState,
    val reply: String? = null,
    /** A step taken here hasn't reached the server yet. */
    val sending: Boolean = false,
)

enum class InboxItemState { UNREAD, ACKNOWLEDGED, EXPIRED }

data class InboxLabels(
    val title: String,
    val back: String,
    val empty: String,
    val urgent: String,
    val acknowledge: String,
    val acknowledged: String,
    val expired: String,
    val sending: String,
    val reply: String,
    val replyHint: String,
    val send: String,
    val yourReply: String,
    /** "from %1$s" with the crew: "Dana Ruiz · North crew". */
    val fromCrew: (from: String, crew: String) -> String = { f, c -> "$f · $c" },
)

object InboxTags {
    const val LIST = "inbox_list"
    fun ack(id: String) = "inbox_ack_$id"
    fun replyField(id: String) = "inbox_reply_$id"
    fun send(id: String) = "inbox_send_$id"
}

/**
 * The scouter's dispatch messages, newest first (T7.17). An unread one has an acknowledge button; once
 * acknowledged, one short typed reply. Expired ones stay readable but take no action. Large targets: the
 * phone may be used with gloves (04 §1.3).
 */
@Composable
fun InboxScreen(
    items: List<InboxItem>,
    labels: InboxLabels,
    onAcknowledge: (String) -> Unit,
    onReply: (id: String, text: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    maxReply: Int = 500,
) {
    Column(modifier.fillMaxSize().padding(FieldSpacing.page), verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg)) {
        ScreenHeader(labels.title, onBack = onBack, backLabel = labels.back)
        if (items.isEmpty()) {
            Text(labels.empty, style = MaterialTheme.typography.bodyLarge)
            return@Column
        }
        LazyColumn(Modifier.fillMaxWidth().testTag(InboxTags.LIST), verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
            items(items, key = { it.id }) { m -> MessageCard(m, labels, onAcknowledge, onReply, maxReply) }
        }
    }
}

@Composable
private fun MessageCard(
    m: InboxItem,
    labels: InboxLabels,
    onAcknowledge: (String) -> Unit,
    onReply: (String, String) -> Unit,
    maxReply: Int,
) {
    val unread = m.state == InboxItemState.UNREAD
    FieldCard(
        container = if (unread && m.urgent) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLowest,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Column(Modifier.weight(1f)) {
                Text(
                    m.crew?.let { labels.fromCrew(m.from, it) } ?: m.from,
                    style = if (unread) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                )
                Text(m.sentAt, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (m.urgent) StatusBadge(labels.urgent, tone = BadgeTone.Error, icon = Icons.Outlined.Warning)
        }
        Text(m.text, style = MaterialTheme.typography.bodyLarge)
        when (m.state) {
            InboxItemState.UNREAD -> Button(
                onClick = { onAcknowledge(m.id) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(InboxTags.ack(m.id)),
            ) {
                Icon(Icons.Outlined.Check, null)
                Text(labels.acknowledge, Modifier.padding(start = FieldSpacing.sm))
            }
            InboxItemState.ACKNOWLEDGED -> {
                Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    StatusBadge(labels.acknowledged, tone = BadgeTone.Success, icon = Icons.Outlined.Check)
                    if (m.sending) StatusBadge(labels.sending, tone = BadgeTone.Neutral, icon = Icons.Outlined.CloudUpload)
                }
                if (m.reply != null) {
                    Text(labels.yourReply, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(m.reply, style = MaterialTheme.typography.bodyLarge)
                } else {
                    ReplyBox(m.id, labels, onReply, maxReply)
                }
            }
            InboxItemState.EXPIRED -> StatusBadge(labels.expired, tone = BadgeTone.Neutral)
        }
    }
}

@Composable
private fun ReplyBox(id: String, labels: InboxLabels, onReply: (String, String) -> Unit, maxReply: Int) {
    var text by rememberSaveable(id) { mutableStateOf("") }
    val ready = text.isNotBlank()
    OutlinedTextField(
        value = text,
        onValueChange = { text = it.take(maxReply) },
        modifier = Modifier.fillMaxWidth().testTag(InboxTags.replyField(id)),
        label = { Text(labels.reply) },
        placeholder = { Text(labels.replyHint) },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
        minLines = 1,
        maxLines = 4,
    )
    OutlinedButton(
        onClick = { onReply(id, text.trim()) },
        enabled = ready,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(InboxTags.send(id)),
    ) { Text(labels.send) }
}
