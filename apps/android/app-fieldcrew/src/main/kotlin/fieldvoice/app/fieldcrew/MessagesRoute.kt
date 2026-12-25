package fieldvoice.app.fieldcrew

import android.content.Context
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.messages.InboxMessageView
import fieldvoice.sync.messages.MessageRepository
import fieldvoice.sync.messages.ReplyOutcome
import fieldvoice.ui.messages.InboxItem
import fieldvoice.ui.messages.InboxItemState
import fieldvoice.ui.messages.InboxLabels
import fieldvoice.ui.messages.InboxScreen
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Dispatch messages (Rscribe T7.17): newest first, each acknowledged with a button (or by voice in the 10 s
 * after the shift says it), then one typed reply. Messages are org work data, not the scouter's recordings, so
 * they sit outside the read gate. Opening the inbox fetches; a `message` server event fetches too.
 */
@Composable
fun MessagesRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val rows by remember { CaptureSdk.messages?.inbox() ?: flowOf(emptyList()) }.collectAsState(emptyList())
    LaunchedEffect(Unit) { CaptureSdk.syncMessages() }
    BackHandler { go(Route.Home) }

    val sender = stringResource(R.string.messages_sender_unknown)
    InboxScreen(
        items = rows.map { inboxItem(context, it, sender) },
        labels = InboxLabels(
            title = stringResource(R.string.messages_title),
            back = stringResource(R.string.gate_back),
            empty = stringResource(R.string.messages_empty),
            urgent = stringResource(R.string.messages_urgent),
            acknowledge = stringResource(R.string.messages_acknowledge),
            acknowledged = stringResource(R.string.messages_acknowledged),
            expired = stringResource(R.string.messages_expired),
            sending = stringResource(R.string.messages_sending),
            reply = stringResource(R.string.messages_reply),
            replyHint = stringResource(R.string.messages_reply_hint),
            send = stringResource(R.string.messages_send),
            yourReply = stringResource(R.string.messages_your_reply),
            fromCrew = { f, c -> resources.getString(R.string.messages_from_crew, f, c) },
        ),
        onAcknowledge = { id -> scope.launch { CaptureSdk.acknowledgeMessage(id) } },
        onReply = { id, text ->
            scope.launch {
                if (CaptureSdk.replyToMessage(id, text) == ReplyOutcome.Refused) {
                    Toast.makeText(context, R.string.messages_reply_refused, Toast.LENGTH_LONG).show()
                }
            }
        },
        onBack = { go(Route.Home) },
        modifier = modifier,
        maxReply = MessageRepository.MAX_REPLY,
    )
}

private fun inboxItem(context: Context, row: InboxMessageView, sender: String) = InboxItem(
    id = row.id,
    from = row.fromName?.takeIf { it.isNotBlank() } ?: sender,
    crew = row.crewName?.takeIf { it.isNotBlank() },
    sentAt = sentAt(context, row.createdUtcMs),
    text = row.text,
    urgent = row.urgent,
    state = when {
        row.acknowledged -> InboxItemState.ACKNOWLEDGED
        row.expired -> InboxItemState.EXPIRED
        else -> InboxItemState.UNREAD
    },
    reply = row.reply,
    sending = row.sending,
)

/** "2:41 PM" today, "Yesterday 9:05 AM", else the short date and time. */
private fun sentAt(context: Context, at: Long): String {
    val time = android.text.format.DateFormat.getTimeFormat(context).format(Date(at))
    return when {
        DateUtils.isToday(at) -> time
        DateUtils.isToday(at + DateUtils.DAY_IN_MILLIS) -> context.getString(R.string.messages_yesterday, time)
        else -> DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))
    }
}
