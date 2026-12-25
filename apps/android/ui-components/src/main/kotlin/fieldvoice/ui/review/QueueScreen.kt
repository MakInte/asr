package fieldvoice.ui.review

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CellTower
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.PriorityHigh
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material.icons.outlined.SignalCellularAlt
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.review.QueueItem
import fieldvoice.capture.sdk.review.QueueReport
import fieldvoice.capture.sdk.review.QueueSnapshot
import fieldvoice.capture.sdk.review.QueueStage
import fieldvoice.core.model.review.Severity
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.IconDisc
import fieldvoice.ui.components.R
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.theme.FieldVoice
import fieldvoice.ui.theme.MonoSmall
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
    /** A row's stage in words ("Uploading", "Needs review · High"). */
    const val STAGE = "queue_stage_"
    /** A row's step ("Step 2 of 5"); absent where a step makes no sense. */
    const val STEP = "queue_step_"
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
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(FieldSpacing.page),
            verticalArrangement = Arrangement.spacedBy(FieldSpacing.md),
        ) {
            item {
                ScreenHeader(
                    stringResource(R.string.queue_title),
                    onBack = onClose,
                    backLabel = stringResource(R.string.review_back),
                ) {
                    if (review.isNotEmpty()) {
                        StatusBadge(pluralStringResource(R.plurals.queue_need_review, review.size, review.size), BadgeTone.Neutral, dot = false)
                    }
                }
            }
            item { SyncStrip(snapshot.lastSyncedUtcMs, network, nowUtcMs) }
            val waiting = snapshot.items.any { it.stage == QueueStage.RECORDED || it.stage == QueueStage.UPLOADING }
            val sendOnMobile = wifiOnly && network == NetworkKind.MOBILE && waiting
            if (review.isNotEmpty() || sendOnMobile) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                        if (review.isNotEmpty()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                                Button(onClick = onReviewAll, modifier = Modifier.weight(1f).heightIn(min = SECONDARY_TARGET).testTag(QueueTags.REVIEW_ALL)) {
                                    Icon(Icons.Outlined.RateReview, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(FieldSpacing.sm))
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
                        if (sendOnMobile) {
                            OutlinedButton(
                                onClick = onSendOnMobileData,
                                modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).testTag(QueueTags.SEND_ON_MOBILE),
                            ) {
                                Icon(Icons.Outlined.CellTower, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(FieldSpacing.sm))
                                Text(stringResource(R.string.queue_send_on_mobile))
                            }
                        }
                        if (selecting && batchable.size < review.size) {
                            Text(
                                stringResource(R.string.queue_selected_high),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (snapshot.items.isEmpty()) item { EmptyQueue() }
            items(snapshot.items, key = { it.sessionId }) { item ->
                val rid = item.report?.reportId
                val reviewable = selecting && item.stage == QueueStage.NEEDS_REVIEW && item.report != null
                val selectable = reviewable && item.report?.let(ReviewModel::batchConfirmable) == true
                QueueRow(
                    item,
                    selection = when {
                        selectable -> Selection.Selectable(rid != null && rid in selected)
                        // A high or critical one shows a box it can't take: confirmed one at a time.
                        reviewable -> Selection.Locked
                        else -> Selection.None
                    },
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
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 6.dp) {
                Column(Modifier.fillMaxWidth().padding(FieldSpacing.page), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                    Text(stringResource(R.string.queue_selected_count, selected.size), style = MaterialTheme.typography.bodyMedium)
                    Button(
                        onClick = {
                            onConfirmSelected(batchable.filter { it.reportId in selected })
                            selecting = false
                            selected = emptySet()
                        },
                        modifier = Modifier.fillMaxWidth().height(PRIMARY_TARGET).testTag(QueueTags.CONFIRM_SELECTED),
                    ) { Text(stringResource(R.string.queue_confirm_selected, selected.size), style = MaterialTheme.typography.titleMedium) }
                }
            }
        }
    }
}

/** "Last synced 4 min ago" on the left, the network the phone is on at the right. */
@Composable
private fun SyncStrip(lastSyncedUtcMs: Long?, network: NetworkKind, nowUtcMs: Long) {
    val cs = MaterialTheme.colorScheme
    val synced = lastSyncedUtcMs?.let {
        stringResource(R.string.queue_last_synced, DateUtils.getRelativeTimeSpanString(it, nowUtcMs, DateUtils.MINUTE_IN_MILLIS).toString())
    } ?: stringResource(R.string.queue_never_synced)
    val (netIcon, netLabel) = when (network) {
        NetworkKind.WIFI -> Icons.Outlined.Wifi to R.string.queue_network_wifi
        NetworkKind.MOBILE -> Icons.Outlined.SignalCellularAlt to R.string.queue_network_mobile
        NetworkKind.NONE -> Icons.Outlined.CloudOff to R.string.queue_network_none
    }
    Surface(shape = MaterialTheme.shapes.large, color = cs.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = FieldSpacing.md, vertical = FieldSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FieldSpacing.xs),
        ) {
            Icon(Icons.Outlined.Sync, null, Modifier.size(16.dp), tint = cs.primary)
            Text(synced, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, modifier = Modifier.weight(1f))
            Icon(netIcon, null, Modifier.size(16.dp), tint = cs.onSurfaceVariant)
            Text(stringResource(netLabel), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        }
    }
}

@Composable
private fun EmptyQueue() {
    Column(
        Modifier.fillMaxWidth().padding(vertical = FieldSpacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.md),
    ) {
        IconDisc(Icons.Outlined.Inbox)
        Text(stringResource(R.string.queue_empty), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private sealed interface Selection {
    data object None : Selection
    data object Locked : Selection
    data class Selectable(val checked: Boolean) : Selection
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueueRow(item: QueueItem, selection: Selection, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val stage = stageLabel(item.stage)
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(item.createdUtcMs))
    // A report without a title is named by its type, else by when it was recorded: never "Recording",
    // which reads as one still going.
    val named = item.report?.let { it.title ?: ReviewModel.typeName(it.type) }
    val failed = item.stage == QueueStage.FAILED
    // Done or dead ends recede; a failure stands out; the rest are white cards.
    val muted = item.stage == QueueStage.ACKNOWLEDGED || item.stage == QueueStage.NO_REPORT || item.stage == QueueStage.DISCARDED ||
        item.stage == QueueStage.ANSWERED
    val seen = item.stage == QueueStage.ACKNOWLEDGED
    Surface(
        onClick = onClick,
        enabled = item.report != null,
        shape = MaterialTheme.shapes.large,
        color = when {
            failed -> cs.errorContainer.copy(alpha = 0.5f)
            muted -> cs.surfaceContainerLow
            else -> cs.surfaceContainerLowest
        },
        border = BorderStroke(1.dp, if (failed) cs.error.copy(alpha = 0.3f) else cs.outlineVariant),
        modifier = Modifier.fillMaxWidth().heightIn(min = PRIMARY_TARGET).testTag(QueueTags.ROW + item.sessionId),
    ) {
        Column(Modifier.padding(FieldSpacing.lg), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            // Time · severity, its flags, and (while selecting) its box.
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlowRow(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(FieldSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs),
                ) {
                    if (item.urgent) StatusBadge(stringResource(R.string.review_urgent), BadgeTone.Error, icon = Icons.Outlined.PriorityHigh)
                    // News, not an error: the attention colour.
                    if (item.report?.conflict == true) StatusBadge(stringResource(R.string.queue_updated), BadgeTone.Attention, dot = false)
                    if (named != null) {
                        Row(Modifier.heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(time, style = MonoSmall, color = cs.onSurfaceVariant)
                            item.report?.severity?.let {
                                Text(" · " + severityWord(it), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (seen) StatusBadge(stringResource(R.string.queue_seen), BadgeTone.Success, icon = Icons.Outlined.DoneAll)
                when (selection) {
                    is Selection.Selectable -> Checkbox(checked = selection.checked, onCheckedChange = null)
                    Selection.Locked -> Checkbox(checked = false, onCheckedChange = null, enabled = false)
                    Selection.None -> Unit
                }
            }
            Text(
                named ?: stringResource(R.string.queue_untitled, time),
                style = MaterialTheme.typography.titleMedium,
                color = cs.onSurface,
            )
            item.draft?.let { d ->
                Text(
                    stringResource(R.string.queue_draft, d),
                    style = MaterialTheme.typography.bodyMedium,
                    fontStyle = FontStyle.Italic,
                    color = cs.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag(QueueTags.DRAFT + item.sessionId),
                )
            }
            // Where it is on its way, in words ("Needs review · High", "Step 4 of 5"); the bar says the same at a glance.
            val step = QueueSteps.step(item.stage)
            val accent = when {
                failed -> cs.error
                seen -> FieldVoice.colors.success
                muted -> cs.onSurfaceVariant
                else -> cs.primary
            }
            Column(Modifier.padding(top = FieldSpacing.xs), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val sev = item.report?.severity?.takeIf { item.stage == QueueStage.NEEDS_REVIEW }
                    Text(
                        if (sev != null) stringResource(R.string.queue_stage_severity, stage, severityWord(sev)) else stage,
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                        modifier = Modifier.weight(1f).testTag(QueueTags.STAGE + item.sessionId),
                    )
                    if (step != null) {
                        Text(
                            stringResource(R.string.queue_step_of, step, QueueSteps.COUNT),
                            style = MonoSmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.testTag(QueueTags.STEP + item.sessionId),
                        )
                    }
                }
                if (step != null) StepBar(step, QueueSteps.COUNT, accent)
            }
        }
    }
}

/** The design's segmented progress: one pill per step, filled up to [step]. */
@Composable
private fun StepBar(step: Int, count: Int, color: Color) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
        repeat(count) { i ->
            Box(Modifier.weight(1f).height(6.dp).background(if (i < step) color else track, CircleShape))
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
private fun severityWord(s: Severity) = stringResource(
    when (s) {
        Severity.INFO -> R.string.severity_info
        Severity.LOW -> R.string.severity_low
        Severity.MEDIUM -> R.string.severity_medium
        Severity.HIGH -> R.string.severity_high
        Severity.CRITICAL -> R.string.severity_critical
    },
)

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
        QueueStage.ANSWERED -> R.string.queue_stage_answered
    },
)
