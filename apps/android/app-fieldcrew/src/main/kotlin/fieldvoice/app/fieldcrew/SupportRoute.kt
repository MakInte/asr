package fieldvoice.app.fieldcrew

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.SupportTicket
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.components.SectionHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.theme.FieldVoice
import fieldvoice.ui.theme.MonoSmall
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.time.OffsetDateTime
import java.util.Date

/**
 * "Report a problem" (T6.21): the worker describes it, the app adds versions, redacted log lines and
 * upload-queue counts (never audio, transcripts or locations), and support's replies show below.
 */
@Composable
fun SupportRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    BackHandler { go(Route.Home) }
    val scope = rememberCoroutineScope()
    var text by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<Int?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var tickets by remember { mutableStateOf<List<SupportTicket>?>(null) }
    LaunchedEffect(reload) {
        tickets = (CaptureSdk.supportTickets() as? ApiResult.Ok)?.value?.tickets
    }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(FieldSpacing.page),
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.section),
    ) {
        ScreenHeader(stringResource(R.string.support_title), onBack = { go(Route.Home) }, backLabel = stringResource(R.string.gate_back))

        FieldCard {
            Text(
                stringResource(R.string.support_describe), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(R.string.support_what_is_sent), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(4000) },
                label = { Text(stringResource(R.string.support_describe)) },
                placeholder = { Text(stringResource(R.string.support_placeholder)) },
                minLines = 4,
                shape = MaterialTheme.shapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            status?.let { SendResult(it) }
            Button(
                enabled = text.isNotBlank() && !sending,
                onClick = {
                    sending = true
                    scope.launch {
                        status = when (CaptureSdk.reportProblem(text)) {
                            is ApiResult.Ok -> R.string.support_sent.also { text = ""; reload++ }
                            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> R.string.support_sign_in
                            else -> R.string.support_failed
                        }
                        sending = false
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
            ) {
                Icon(Icons.AutoMirrored.Outlined.Send, null, Modifier.size(20.dp))
                Spacer(Modifier.width(FieldSpacing.sm))
                Text(stringResource(R.string.support_send), style = MaterialTheme.typography.titleMedium)
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
            val list = tickets
            SectionHeader(stringResource(R.string.support_your_tickets)) {
                if (!list.isNullOrEmpty()) {
                    Text(
                        pluralStringResource(R.plurals.support_ticket_count, list.size, list.size),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            when {
                list == null -> Text(stringResource(R.string.support_tickets_unavailable), style = MaterialTheme.typography.bodyMedium)
                list.isEmpty() -> Text(stringResource(R.string.support_no_tickets), style = MaterialTheme.typography.bodyMedium)
                else -> list.forEach { TicketCard(it) }
            }
            OutlinedButton(onClick = { reload++ }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(FieldSpacing.sm))
                Text(stringResource(R.string.support_refresh))
            }
        }
    }
}

/** Sent, or why not, under the text box. */
@Composable
private fun SendResult(message: Int) {
    val ok = message == R.string.support_sent
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            Modifier.padding(horizontal = FieldSpacing.md, vertical = FieldSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm),
        ) {
            Icon(
                if (ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, null, Modifier.size(18.dp),
                tint = if (ok) FieldVoice.colors.success else MaterialTheme.colorScheme.error,
            )
            Text(stringResource(message), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun TicketCard(t: SupportTicket) {
    val cs = MaterialTheme.colorScheme
    FieldCard(verticalSpacing = FieldSpacing.sm) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.support_ticket_line, t.id.take(8), shortTime(t.createdAt)),
                style = MonoSmall, color = cs.onSurfaceVariant, modifier = Modifier.weight(1f),
            )
            when (t.status) {
                "answered" -> StatusBadge(stringResource(R.string.support_status_answered), BadgeTone.Attention, dot = false)
                "closed" -> StatusBadge(stringResource(R.string.support_status_closed), BadgeTone.Success, dot = false)
                else -> StatusBadge(stringResource(R.string.support_status_open), BadgeTone.Neutral, dot = false)
            }
        }
        Text(t.description, style = MaterialTheme.typography.bodyLarge)
        t.replies.forEach { r ->
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = cs.surfaceContainerLow) {
                Column(Modifier.padding(FieldSpacing.md), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.support_reply_from), style = MaterialTheme.typography.labelMedium,
                            color = cs.primary, modifier = Modifier.weight(1f),
                        )
                        Text(shortTime(r.at), style = MonoSmall, color = cs.onSurfaceVariant)
                    }
                    Text(r.message, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

/** The server's ISO time as the phone's short date and time; the raw text if it won't parse. */
private fun shortTime(iso: String): String = try {
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(OffsetDateTime.parse(iso).toInstant().toEpochMilli()))
} catch (_: Exception) {
    iso
}
