package fieldvoice.app.fieldcrew

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.SupportTicket
import kotlinx.coroutines.launch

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
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.support_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.support_what_is_sent), style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(4000) },
            label = { Text(stringResource(R.string.support_describe)) },
            minLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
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
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text(stringResource(R.string.support_send)) }
        status?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        Text(stringResource(R.string.support_your_tickets), style = MaterialTheme.typography.titleMedium)
        when (val list = tickets) {
            null -> Text(stringResource(R.string.support_tickets_unavailable))
            emptyList<SupportTicket>() -> Text(stringResource(R.string.support_no_tickets))
            else -> list.forEach { TicketCard(it) }
        }
        OutlinedButton(onClick = { reload++ }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.support_refresh))
        }
        OutlinedButton(onClick = { go(Route.Home) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.gate_back))
        }
    }
}

@Composable
private fun TicketCard(t: SupportTicket) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                when (t.status) {
                    "answered" -> stringResource(R.string.support_status_answered)
                    "closed" -> stringResource(R.string.support_status_closed)
                    else -> stringResource(R.string.support_status_open)
                },
                style = MaterialTheme.typography.labelLarge,
            )
            Text(t.description, style = MaterialTheme.typography.bodyMedium)
            t.replies.forEach { r ->
                Text(stringResource(R.string.support_reply, r.message), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
