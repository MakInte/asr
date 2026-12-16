package fieldvoice.ui.review

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.review.QueueItem
import fieldvoice.capture.sdk.review.QueueReport
import fieldvoice.capture.sdk.review.QueueSnapshot
import fieldvoice.capture.sdk.review.QueueStage
import fieldvoice.ui.components.R
import java.text.DateFormat
import java.util.Date

enum class NetworkKind { WIFI, MOBILE, NONE }

object QueueTags {
    const val REVIEW_ALL = "queue_review_all"
    const val SELECT = "queue_select"
    const val CONFIRM_SELECTED = "queue_confirm_selected"
    const val SEND_ON_MOBILE = "queue_send_on_mobile"
    const val ROW = "queue_row_"
    /** A row's draft line (T5.17). */
    const val DRAFT = "queue_draft_"
    /** A row's stage line ("Step 2 of 5 · Uploading"). */
    const val STAGE = "queue_stage_"
}

/**
 * The queue (04 §2.4): every recording with its step and state in words, when the phone last synced
 * and over what, "Send over mobile data" while uploads wait for Wi-Fi, and batch review: step through
 * everything that needs review, or confirm several low-severity reports at once (high and critical are
 * confirmed one at a time, held, on the review screen).
 */
@Composable
fun QueueScreen(
    snapshot: QueueSnapshot,
    network: NetworkKind,
    wifiOnly: Boolean,
    nowUtcMs: Long,
    onOpen: (String) -> Unit,
    onReviewAll: () -> Unit,
    onConfirmSelected: (List<QueueReport>) -> Unit,
    onSendOnMobileData: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    val review = snapshot.needsReview
    val batchable = review.mapNotNull { it.report }.filter { ReviewModel.batchConfirmable(it) }
    Column(modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClose, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text("‹ " + stringResource(R.string.review_back)) }
                    Text(stringResource(R.string.queue_title), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                }
            }
            item {
                val synced = snapshot.lastSyncedUtcMs?.let {
                    stringResource(R.string.queue_last_synced, DateUtils.getRelativeTimeSpanString(it, nowUtcMs, DateUtils.MINUTE_IN_MILLIS).toString())
                } ?: stringResource(R.string.queue_never_synced)
                val net = stringResource(
                    when (network) {
                        NetworkKind.WIFI -> R.string.queue_network_wifi
                        NetworkKind.MOBILE -> R.string.queue_network_mobile
                        NetworkKind.NONE -> R.string.queue_network_none
                    },
                )
                Text("$synced · $net", style = MaterialTheme.typography.bodyMedium)
            }
            val waiting = snapshot.items.any { it.stage == QueueStage.RECORDED || it.stage == QueueStage.UPLOADING }
            if (wifiOnly && network == NetworkKind.MOBILE && waiting) {
                item {
                    OutlinedButton(onClick = onSendOnMobileData, modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).testTag(QueueTags.SEND_ON_MOBILE)) {
                        Text(stringResource(R.string.queue_send_on_mobile))
                    }
                }
            }
            if (review.isNotEmpty()) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onReviewAll, modifier = Modifier.weight(1f).heightIn(min = SECONDARY_TARGET).testTag(QueueTags.REVIEW_ALL)) {
                            Text(stringResource(R.string.queue_review_all, review.size))
                        }
                        if (batchable.size > 1) {
                            OutlinedButton(
                                onClick = { selecting = !selecting; selected = emptySet() },
                                modifier = Modifier.heightIn(min = SECONDARY_TARGET).testTag(QueueTags.SELECT),
                            ) { Text(stringResource(if (selecting) R.string.review_cancel else R.string.queue_select)) }
                        }
                    }
                }
                if (selecting && batchable.size < review.size) {
                    item { Text(stringResource(R.string.queue_selected_high), style = MaterialTheme.typography.bodySmall) }
                }
            }
            if (snapshot.items.isEmpty()) item { Text(stringResource(R.string.queue_empty), style = MaterialTheme.typography.bodyLarge) }
            items(snapshot.items, key = { it.sessionId }) { item ->
                val rid = item.report?.reportId
                val selectable = selecting && item.stage == QueueStage.NEEDS_REVIEW && item.report?.let(ReviewModel::batchConfirmable) == true
                QueueRow(
                    item,
                    selectable = selectable,
                    selected = rid != null && rid in selected,
                    onClick = {
                        when {
                            selectable -> selected = if (rid!! in selected) selected - rid else selected + rid
                            rid != null -> onOpen(rid)
                        }
                    },
                )
            }
        }
        if (selecting && selected.isNotEmpty()) {
            Surface(tonalElevation = 3.dp, shadowElevation = 6.dp) {
                Button(
                    onClick = {
                        onConfirmSelected(batchable.filter { it.reportId in selected })
                        selecting = false
                        selected = emptySet()
                    },
                    modifier = Modifier.fillMaxWidth().padding(16.dp).height(PRIMARY_TARGET).testTag(QueueTags.CONFIRM_SELECTED),
                ) { Text(stringResource(R.string.queue_confirm_selected, selected.size), style = MaterialTheme.typography.titleMedium) }
            }
        }
    }
}

@Composable
private fun QueueRow(item: QueueItem, selectable: Boolean, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val stage = stageLabel(item.stage)
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(item.createdUtcMs))
    // A report without a title is named by its type, else by when it was recorded: never "Recording",
    // which reads as one still going.
    val named = item.report?.let { it.title ?: ReviewModel.typeName(it.type) }
    Surface(
        onClick = onClick,
        enabled = item.report != null,
        shape = RoundedCornerShape(12.dp),
        color = if (item.stage == QueueStage.NEEDS_REVIEW) cs.secondaryContainer else cs.surfaceVariant,
        modifier = Modifier.fillMaxWidth().heightIn(min = PRIMARY_TARGET).testTag(QueueTags.ROW + item.sessionId),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selectable) {
                Checkbox(checked = selected, onCheckedChange = null)
                Spacer(Modifier.width(8.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.urgent) Text("⚠ ", color = cs.error, fontWeight = FontWeight.Bold)
                    Text(named ?: stringResource(R.string.queue_untitled, time), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (named != null) Text(time, style = MaterialTheme.typography.labelMedium)
                }
                // Where it is on its way, in words ("Step 2 of 5 · Uploading"); the bar is the same, at a glance.
                val step = QueueSteps.step(item.stage)
                Text(
                    if (step != null) stringResource(R.string.queue_step, step, QueueSteps.COUNT, stage) else stage,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag(QueueTags.STAGE + item.sessionId),
                )
                if (step != null) {
                    LinearProgressIndicator(
                        progress = { step.toFloat() / QueueSteps.COUNT },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).clearAndSetSemantics {},
                        color = cs.primary,
                        trackColor = cs.outline.copy(alpha = 0.3f),
                        drawStopIndicator = {},
                    )
                }
                item.draft?.let { d ->
                    Text(
                        stringResource(R.string.queue_draft, d),
                        style = MaterialTheme.typography.bodySmall,
                        fontStyle = FontStyle.Italic,
                        color = cs.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag(QueueTags.DRAFT + item.sessionId),
                    )
                }
                // News, not an error: the info colour.
                if (item.report?.conflict == true) Text("ⓘ " + stringResource(R.string.queue_updated), style = MaterialTheme.typography.bodySmall, color = cs.primary)
            }
        }
    }
}

/** The steps a recording goes through on its way (04 §2.4), for "Step n of 5". */
object QueueSteps {
    const val COUNT = QueueStage.DOTS

    /** Null where a step makes no sense: failed, discarded, or ended with nothing to report. */
    fun step(s: QueueStage): Int? = s.dots.takeIf { it > 0 && s != QueueStage.NO_REPORT }
}

@Composable
private fun stageLabel(s: QueueStage) = stringResource(
    when (s) {
        QueueStage.RECORDED -> R.string.queue_stage_recorded
        QueueStage.UPLOADING -> R.string.queue_stage_uploading
        QueueStage.PROCESSING -> R.string.queue_stage_processing
        QueueStage.NEEDS_REVIEW -> R.string.queue_stage_needs_review
        QueueStage.SENDING -> R.string.queue_stage_sending
        QueueStage.SENT -> R.string.queue_stage_sent
        QueueStage.ACKNOWLEDGED -> R.string.queue_stage_acknowledged
        QueueStage.FAILED -> R.string.queue_stage_failed
        QueueStage.DISCARDED -> R.string.queue_stage_discarded
        QueueStage.NO_REPORT -> R.string.queue_stage_no_report
    },
)
