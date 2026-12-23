package fieldvoice.ui.review

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.review.DraftPreview
import fieldvoice.capture.sdk.review.ReportPhase
import fieldvoice.capture.sdk.review.ReviewView
import fieldvoice.core.assessment.Checklists
import fieldvoice.core.assessment.QuickAssessment
import fieldvoice.core.assessment.Template
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.review.GeoVerdict
import fieldvoice.core.model.review.PhotoRef
import fieldvoice.core.model.review.PlaybackState
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.Segment
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.review.details
import fieldvoice.core.model.review.Token
import fieldvoice.core.model.review.TranscriptTokens
import fieldvoice.core.model.session.TrailPoint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DirectionsWalk
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.EditLocationAlt
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.PriorityHigh
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.graphics.Color
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.GroupDivider
import fieldvoice.ui.components.IconDisc
import fieldvoice.ui.components.R
import fieldvoice.ui.components.SectionHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.theme.FieldVoice
import fieldvoice.ui.theme.MonoSmall
import fieldvoice.ui.map.GeometryMap
import fieldvoice.ui.map.GeometryView
import fieldvoice.ui.map.LatLon
import fieldvoice.ui.map.LocalMapStyleUrl
import fieldvoice.ui.map.PinAdjustMap
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** Test tags of the review screen's controls (UI and screenshot tests). */
object ReviewTags {
    const val CONFIRM = "review_confirm"
    const val ANSWER = "review_answer"
    const val DISCARD = "review_discard"
    const val ESCALATE = "review_escalate"
    const val UNDO = "review_undo"
    const val PLAY = "review_play"
    const val BACK10 = "review_back10"
    const val FWD10 = "review_fwd10"
    const val SPEED = "review_speed"
    const val MAP = "review_map"
    const val ADJUST = "review_adjust"
    const val USE_LOCATION = "review_use_location"
    const val CHIP = "review_chip_"
    /** The on-device draft shown while the server's transcript is on its way (T5.17). */
    const val DRAFT = "review_draft"
    const val WORD = "review_word_"
    const val CANDIDATE = "review_candidate_"
    const val LIST = "review_list"
    const val HOLD_HINT = "review_hold_hint"
    const val LOCATION = "review_location"
    /** The dispatcher's one line, under the title (T7.27). */
    const val HEADLINE = "review_headline"
    /** The photos the scouter named (T7.27). */
    const val PHOTO_REFS = "review_photo_refs"
}

/** 04 §2.1: 72 dp for the primary action, 56 dp for secondary ones (gloves). */
val PRIMARY_TARGET = 72.dp
val SECONDARY_TARGET = 56.dp

/** How long a discard can be undone before it goes to the outbox (04 §2.3 item 7). */
const val DISCARD_UNDO_MS = 5_000L

/** Press-and-hold time to confirm a high-severity report (R.string.review_hold_hint says "about 1 second"). */
const val HOLD_MS = 1_200L

/**
 * The review screen (04 §2.3, 08 §6.4): header, field chips, the location on a map, the transcript tied
 * to the audio, the audio bar, the context strip, and confirm / discard. It produces [Revision]s through
 * [onRevision] (made with [newId] against the stored version) and never calls the network.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReviewScreen(
    view: ReviewView,
    playback: PlaybackState,
    track: List<TrailPoint>,
    newId: () -> RevisionId,
    onRevision: (Revision) -> Unit,
    onPlayback: (PlaybackCommand) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val report = view.item.report
    val rid = ReportId(view.reportId)
    val geometry = remember(report.location, track, view.edited) {
        GeometryView.of(report.location, track, userSet = "/location" in view.edited || report.location?.explanation == USER_SET)
    }
    var adjusting by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ChipModel?>(null) }
    var fixing by remember { mutableStateOf<Pair<Segment, Token>?>(null) }
    var discardPending by remember { mutableStateOf(false) }
    var saying by remember { mutableStateOf(false) }
    var checklist by remember { mutableStateOf<Template?>(null) }
    val catalogue = LocalCatalogue.current
    var discardLeft by remember { mutableFloatStateOf(1f) }
    val submit by rememberUpdatedState(onRevision)

    // A pending discard goes out after its undo window (counted on frames, shown as a draining bar), or
    // when the screen leaves with it pending.
    LaunchedEffect(discardPending) {
        if (discardPending) {
            val start = withFrameMillis { it }
            do {
                val elapsed = withFrameMillis { it } - start
                discardLeft = 1f - elapsed.toFloat() / DISCARD_UNDO_MS
            } while (elapsed < DISCARD_UNDO_MS)
            discardPending = false
            submit(Revision.Discard(newId(), rid, view.version, Revision.Via.SCREEN))
        }
    }
    DisposableEffect(Unit) {
        onDispose { if (discardPending) submit(Revision.Discard(newId(), rid, view.version, Revision.Via.SCREEN)) }
    }

    BackHandler(enabled = adjusting) { adjusting = false }

    if (adjusting) {
        val start = geometry.anchor
        if (start != null) {
            PinEditor(start, geometry, onCancel = { adjusting = false }, onUse = { p ->
                adjusting = false
                onRevision(Revision.PinMove(newId(), rid, view.version, p.lat, p.lon))
            }, modifier = modifier)
            return
        }
    }

    val sevLabel = stringResource(R.string.review_severity)
    val sevDisplay = severityName(report.severity)
    val chips = remember(view, sevLabel, sevDisplay) { ReviewModel.chips(view, sevLabel, sevDisplay) }
    val canEdit = ReviewModel.canEdit(view)
    // No tile host: no pin editor either (see LocationSection).
    val basemap = LocalMapStyleUrl.current != null

    // The design's order: what it is, the recording, what was heard, the fields, where.
    Column(modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag(ReviewTags.LIST),
            contentPadding = PaddingValues(FieldSpacing.page),
            verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg),
        ) {
            item { Header(view, ReviewModel.movement(track)?.first, onClose) }
            // A question gets its answer first, and nothing to confirm, edit or place.
            val answer = ReviewModel.answer(view)
            if (answer != null) item { AnswerSection(answer.first, answer.second) }
            item { AudioBar(playback, onPlayback) }
            item { TranscriptSection(view, playback, canEdit, onPlayback, onFix = { s, t -> fixing = s to t }) }
            if (answer == null) item {
                FieldsSection(chips, canEdit, severeKey = report.severity >= Severity.HIGH) { c ->
                    when {
                        !canEdit -> c.evidenceMs?.let { onPlayback(PlaybackCommand.PlayFrom((it - ReviewModel.PRE_ROLL_MS).coerceAtLeast(0))) }
                        c.action == ChipAction.Location -> if (basemap) adjusting = true
                            else c.evidenceMs?.let { onPlayback(PlaybackCommand.PlayFrom((it - ReviewModel.PRE_ROLL_MS).coerceAtLeast(0))) }
                        c.action == ChipAction.None -> c.evidenceMs?.let { onPlayback(PlaybackCommand.PlayFrom((it - ReviewModel.PRE_ROLL_MS).coerceAtLeast(0))) }
                        else -> editing = c
                    }
                }
            }
            // The ten-second assessment (T8.2), once the org's catalogue is on the phone.
            if (answer == null && canEdit && catalogue != null) item {
                AssessmentSection(
                    catalogue, report.type, report.fields, report.severity,
                    onChanges = { changes -> changes.forEach { onRevision(Revision.FieldEdit(newId(), rid, view.version, it.path, it.value)) } },
                    onSay = { saying = true },
                    onChecklist = { checklist = it },
                )
            }
            val photos = report.details.photoRefs
            if (answer == null && photos.isNotEmpty()) item { PhotoRefsSection(photos) }
            if (answer == null) item {
                LocationSection(geometry, canEdit, onAdjust = { adjusting = true }, onPick = { i ->
                    val c = geometry.candidates[i]
                    onRevision(Revision.PinMove(newId(), rid, view.version, c.at.lat, c.at.lon))
                })
            }
        }
        if (ReviewModel.canDecide(view)) {
            ActionBar(
                severity = report.severity,
                escalation = ReviewModel.offersEscalation(view),
                discardPending = discardPending,
                discardLeft = { discardLeft },
                onConfirm = { escalate -> onRevision(Revision.Confirm(newId(), rid, view.version, implicit = false, escalate = escalate, via = Revision.Via.SCREEN)) },
                onDiscard = { discardPending = true },
                onUndo = { discardPending = false },
            )
        }
    }

    editing?.let { c ->
        when (val a = c.action) {
            is ChipAction.EditText -> TextEditDialog(c.label, a.current, evidence = c.evidenceMs, onPlayback = onPlayback, onDismiss = { editing = null }) { text ->
                editing = null
                if (text != a.current) {
                    val value = if (text.isBlank()) JsonNull else JsonPrimitive(text.trim())
                    onRevision(Revision.FieldEdit(newId(), rid, view.version, a.path, value))
                }
            }
            is ChipAction.AssetId -> {
                val finder = LocalAssetFinder.current
                val save: (String) -> Unit = { text ->
                    editing = null
                    if (text != a.current) {
                        val value = if (text.isBlank()) JsonNull else JsonPrimitive(text.trim())
                        onRevision(Revision.FieldEdit(newId(), rid, view.version, a.path, value))
                    }
                }
                if (finder == null) {
                    TextEditDialog(c.label, a.current, evidence = c.evidenceMs, onPlayback = onPlayback, onDismiss = { editing = null }, onSave = save)
                } else {
                    AssetPickerDialog(c.label, a.current, geometry.anchor, a.assetType, finder, c.evidenceMs, onPlayback, onDismiss = { editing = null }, onSave = save)
                }
            }
            ChipAction.Severity -> SeverityDialog(report.severity, onDismiss = { editing = null }) { s ->
                editing = null
                if (s != report.severity) onRevision(Revision.FieldEdit(newId(), rid, view.version, Revision.SEVERITY, JsonPrimitive(s.name.lowercase(Locale.US))))
            }
            else -> editing = null
        }
    }
    if (saying && catalogue != null) {
        SentenceDialog(catalogue, onDismiss = { saying = false }) { a ->
            saying = false
            QuickAssessment.changes(a, report.severity, report.fields).forEach { onRevision(Revision.FieldEdit(newId(), rid, view.version, it.path, it.value)) }
        }
    }
    checklist?.let { t ->
        ChecklistDialog(t, Checklists.answersOf(report.fields, t), onDismiss = { checklist = null }) { answers ->
            checklist = null
            val stored = Checklists.encode(t, answers)
            if (stored != report.fields["checklist"]) onRevision(Revision.FieldEdit(newId(), rid, view.version, Checklists.PATH, stored))
        }
    }
    fixing?.let { (seg, tok) ->
        val tid = view.item.transcript?.id
        TextEditDialog(stringResource(R.string.review_fix_word, tok.text), tok.text, evidence = tok.startMs, onPlayback = onPlayback, onDismiss = { fixing = null }) { text ->
            fixing = null
            if (tid != null && text.isNotBlank() && text != tok.text) {
                onRevision(Revision.WordFix(newId(), rid, view.version, tid, seg.idx, tok.index, tok.index + 1, text.trim()))
            }
        }
    }
}

/** The server's own explanation of a pin the worker set (reports.py move_pin), as LocalEdits writes it too. */
private const val USER_SET = "Set by you on the map."

@Composable
private fun severityName(s: Severity) = stringResource(
    when (s) {
        Severity.INFO -> R.string.severity_info
        Severity.LOW -> R.string.severity_low
        Severity.MEDIUM -> R.string.severity_medium
        Severity.HIGH -> R.string.severity_high
        Severity.CRITICAL -> R.string.severity_critical
    },
)

@Composable
internal fun stateLabel(v: ReviewView): String = stringResource(
    when {
        v.conflict -> R.string.review_conflict
        v.phase == ReportPhase.DISCARDED -> R.string.review_discarded
        ReviewModel.isAnswer(v) -> R.string.review_answer
        v.phase == ReportPhase.NEEDS_REVIEW || v.phase == ReportPhase.DRAFT -> R.string.review_needs_review
        v.phase == ReportPhase.CONFIRMED || v.phase == ReportPhase.AUTO_PENDING -> if (v.unsent > 0) R.string.review_sending else R.string.review_sent
        else -> R.string.review_acknowledged
    },
)

/**
 * Back, the title, "9:14 AM · Needs review", and the flags as badges: urgent, a best guess, and how far
 * the worker moved while recording (never how fast: it isn't a speed check).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Header(v: ReviewView, movedMeters: Double?, onClose: () -> Unit) {
    val r = v.item.report
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
            IconButton(onClick = onClose, modifier = Modifier.size(SECONDARY_TARGET)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.review_back))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    r.title ?: ReviewModel.typeName(r.type),
                    style = MaterialTheme.typography.headlineSmall,
                    color = cs.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                // The one line the dispatcher's feed shows (T7.27), when it says more than the title.
                r.details.headline?.takeIf { it != r.title }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, modifier = Modifier.testTag(ReviewTags.HEADLINE))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    v.recordedUtcMs?.let {
                        Text(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it)), style = MonoSmall, color = cs.onSurfaceVariant)
                        Text(" · ", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                    }
                    Text(stateLabel(v), style = MaterialTheme.typography.labelLarge, color = cs.primary)
                }
            }
        }
        val moved = movedMeters?.takeIf { it >= MOVED_MIN_METERS }
        val guess = ReviewModel.bestGuess(r.confidence.overall)
        if (r.urgent || guess || moved != null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                if (r.urgent) StatusBadge(stringResource(R.string.review_urgent), BadgeTone.Error, icon = Icons.Outlined.PriorityHigh)
                // A percentage reads as precision nobody has: below the bar, say it's a guess; above, nothing.
                if (guess) {
                    val said = stringResource(R.string.review_best_guess_a11y, (r.confidence.overall * 100).toInt())
                    StatusBadge(
                        stringResource(R.string.review_best_guess), BadgeTone.Attention, icon = Icons.Outlined.AutoAwesome,
                        modifier = Modifier.clearAndSetSemantics { contentDescription = said },
                    )
                }
                if (moved != null) {
                    StatusBadge(stringResource(R.string.review_moved, GeometryView.distance(moved)), BadgeTone.Neutral, icon = Icons.AutoMirrored.Outlined.DirectionsWalk)
                }
            }
        }
    }
}

/** A Q&A answer: what it says, and the document it comes from (or that none covers it). */
@Composable
private fun AnswerSection(text: String, source: String) {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm), modifier = Modifier.testTag(ReviewTags.ANSWER)) {
        SectionHeader(stringResource(R.string.review_answer), modifier = Modifier.semantics { heading() })
        FieldCard {
            if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyLarge, color = cs.onSurface)
            if (source.isNotEmpty()) {
                Text(stringResource(R.string.review_answer_source, source), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            }
        }
    }
}

/**
 * The photos the scouter named while speaking ("the second photo shows the wire"), by their number in the
 * order taken, and what the scouter said each shows (T7.27). The office sees them on the report page.
 */
@Composable
private fun PhotoRefsSection(refs: List<PhotoRef>) {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm), modifier = Modifier.testTag(ReviewTags.PHOTO_REFS)) {
        SectionHeader(stringResource(R.string.review_photos_named), modifier = Modifier.semantics { heading() })
        FieldCard {
            refs.forEach { p ->
                Column(Modifier.semantics(mergeDescendants = true) {}) {
                    Text(stringResource(R.string.review_photo_number, p.photo), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                    if (p.about.isNotEmpty()) Text(p.about, style = MaterialTheme.typography.titleMedium, color = cs.onSurface)
                }
            }
        }
    }
}

/** Below this, moving while recording isn't worth a word. */
private const val MOVED_MIN_METERS = 15.0

/**
 * The report's fields as a list in one card: label over value, "Edited" or "Uncertain" at the right.
 * A row plays its evidence when it can't be edited.
 */
@Composable
private fun FieldsSection(chips: List<ChipModel>, canEdit: Boolean, severeKey: Boolean, onTap: (ChipModel) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
        SectionHeader(stringResource(R.string.review_fields), modifier = Modifier.semantics { heading() }) {
            if (canEdit) Text(stringResource(R.string.review_tap_to_edit), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        }
        FieldCard(contentPadding = PaddingValues(0.dp), verticalSpacing = 0.dp) {
            chips.forEachIndexed { i, c ->
                if (i > 0) GroupDivider()
                FieldRow(c, enabled = canEdit || c.evidenceMs != null, severe = severeKey && c.action == ChipAction.Severity) { onTap(c) }
            }
        }
    }
}

@Composable
private fun FieldRow(c: ChipModel, enabled: Boolean, severe: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = if (c.unsure && !c.edited) FieldVoice.colors.warning.copy(alpha = 0.08f) else Color.Transparent,
        modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).testTag(ReviewTags.CHIP + c.key),
    ) {
        Row(
            Modifier.padding(horizontal = FieldSpacing.lg, vertical = FieldSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md),
        ) {
            Column(Modifier.weight(1f)) {
                Text(c.label, style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                Text(c.display, style = MaterialTheme.typography.titleMedium, color = if (severe) cs.error else cs.onSurface)
            }
            when {
                c.edited -> StatusBadge(stringResource(R.string.review_edited), BadgeTone.Primary, icon = Icons.Outlined.Edit)
                c.unsure -> StatusBadge(stringResource(R.string.review_unsure), BadgeTone.Attention, icon = Icons.Outlined.WarningAmber)
            }
        }
    }
}

/**
 * The location: on the map with the radius and explanation under it, and the actions. Without a basemap
 * (no tile host configured) a map is a grey box with pins in it, so the section is text first: the
 * explanation, each candidate as a large named button, the accuracy, and no pin editor (dragging a pin
 * over nothing places nothing).
 */
@Composable
private fun LocationSection(g: GeometryView, canEdit: Boolean, onAdjust: () -> Unit, onPick: (Int) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val basemap = LocalMapStyleUrl.current != null
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm), modifier = Modifier.testTag(ReviewTags.LOCATION)) {
        SectionHeader(stringResource(R.string.review_location), modifier = Modifier.semantics { heading() })
        FieldCard {
            // The selected place: its radius (or "set by you") and the server's reasons.
            val line = listOfNotNull(
                if (g.userSet) stringResource(R.string.review_user_set) else g.radiusLabel,
                g.explanation?.takeUnless { g.userSet },
            ).joinToString(" · ")
            if (line.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                    IconDisc(Icons.Outlined.Place, size = 40.dp)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.review_selected_place), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        Text(line, style = MaterialTheme.typography.bodyLarge, color = cs.onSurface)
                    }
                }
            }
            if (basemap && g.extent().isNotEmpty()) {
                GeometryMap(
                    g,
                    Modifier.fillMaxWidth().height(200.dp).clip(MaterialTheme.shapes.medium).border(1.dp, cs.outlineVariant, MaterialTheme.shapes.medium).testTag(ReviewTags.MAP),
                    onPickCandidate = if (canEdit) onPick else null,
                )
            }
            if (!canEdit) return@FieldCard
            if (!basemap) {
                when {
                    g.needsLocation -> Text(stringResource(R.string.review_no_map_unclear), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                    g.verdict == GeoVerdict.CANDIDATES -> {
                        val names = ReviewModel.candidateNames(g.explanation)
                        NearbyLabel()
                        g.candidates.forEachIndexed { i, c ->
                            CandidateButton(
                                names[c.label]?.let { stringResource(R.string.review_pick_named, c.label, it) } ?: stringResource(R.string.review_pick_candidate, c.label),
                                Modifier.testTag(ReviewTags.CANDIDATE + c.label),
                            ) { onPick(i) }
                        }
                    }
                    else -> Text(stringResource(R.string.review_no_map_adjust), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
                return@FieldCard
            }
            when {
                g.needsLocation && g.anchor == null -> Text(stringResource(R.string.review_no_location), style = MaterialTheme.typography.bodyMedium, color = cs.error)
                g.needsLocation -> Button(onClick = onAdjust, modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).testTag(ReviewTags.ADJUST)) {
                    Icon(Icons.Outlined.EditLocationAlt, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(FieldSpacing.sm))
                    Text(stringResource(R.string.review_set_location))
                }
                else -> {
                    if (g.verdict == GeoVerdict.CANDIDATES) {
                        NearbyLabel()
                        g.candidates.forEachIndexed { i, c ->
                            CandidateButton(stringResource(R.string.review_pick_candidate, c.label), Modifier.testTag(ReviewTags.CANDIDATE + c.label)) { onPick(i) }
                        }
                    }
                    FilledTonalButton(onClick = onAdjust, colors = neutralTonal(), modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).testTag(ReviewTags.ADJUST)) {
                        Icon(Icons.Outlined.EditLocationAlt, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(FieldSpacing.sm))
                        Text(stringResource(R.string.review_adjust))
                    }
                }
            }
        }
    }
}

@Composable
private fun NearbyLabel() {
    Text(stringResource(R.string.review_nearby_places), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** One of the places the report might be: a full-width row with a pin, the whole row the target. */
@Composable
private fun CandidateButton(text: String, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        contentPadding = PaddingValues(horizontal = FieldSpacing.lg, vertical = FieldSpacing.sm),
        modifier = modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET),
    ) {
        Icon(Icons.Outlined.Place, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(FieldSpacing.md))
        Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun TranscriptSection(v: ReviewView, playback: PlaybackState, canEdit: Boolean, onPlayback: (PlaybackCommand) -> Unit, onFix: (Segment, Token) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val segments = v.item.transcript?.segments.orEmpty()
    FieldCard(verticalSpacing = FieldSpacing.sm) {
        Text(stringResource(R.string.review_transcript), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (segments.isEmpty()) {
            val draft = v.draft
            if (draft == null) {
                Text(stringResource(R.string.review_no_transcript), style = MaterialTheme.typography.bodyMedium)
            } else {
                DraftTranscript(draft, onPlayback)
            }
            return@FieldCard
        }
        Text(stringResource(if (canEdit) R.string.review_transcript_hint else R.string.review_transcript_hint_listen), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        val unsure = stringResource(R.string.review_unsure)
        for (seg in segments) {
            val tokens = remember(seg) { TranscriptTokens.of(seg) }
            FlowRow {
                for (t in tokens) {
                    val low = ReviewModel.lowConfidence(t.conf)
                    val current = playback.playing && playback.positionMs in t.startMs until t.endMs
                    val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                    // "Check this", not "wrong": the design's amber, with the ⚠ for those who can't tell colours.
                    val underline = FieldVoice.colors.warning
                    Text(
                        (if (low) "⚠" else "") + t.text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = cs.onSurface,
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .background(
                                when {
                                    current -> cs.primaryContainer
                                    low -> FieldVoice.colors.warning.copy(alpha = 0.14f)
                                    else -> Color.Transparent
                                },
                                RoundedCornerShape(4.dp),
                            )
                            .drawBehind {
                                if (low) drawLine(underline, Offset(0f, size.height - 6f), Offset(size.width, size.height - 6f), 3f, pathEffect = dash)
                            }
                            .combinedClickable(
                                onClick = { onPlayback(PlaybackCommand.PlayFrom((t.startMs - ReviewModel.PRE_ROLL_MS).coerceAtLeast(0))) },
                                onLongClick = if (canEdit) ({ onFix(seg, t) }) else null,
                            )
                            .semantics { if (low) contentDescription = "${t.text}, $unsure" }
                            .padding(horizontal = 3.dp, vertical = 8.dp)
                            .testTag(ReviewTags.WORD + "${seg.idx}_${t.index}"),
                    )
                }
            }
        }
    }
}

/**
 * The phone's draft while the server's transcript is on its way (T5.17): marked as a draft and set in a
 * muted, italic style so it isn't read as the record. Words play from their time; they can't be corrected
 * (a fix goes to the server's transcript, which replaces this one).
 */
@Composable
private fun DraftTranscript(d: DraftPreview, onPlayback: (PlaybackCommand) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.testTag(ReviewTags.DRAFT), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        StatusBadge(stringResource(R.string.review_draft_badge), BadgeTone.Neutral, icon = Icons.Outlined.Edit)
        Text(stringResource(R.string.review_draft_hint), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        if (d.words.isEmpty()) {
            Text(d.text, style = MaterialTheme.typography.bodyLarge, fontStyle = FontStyle.Italic, color = cs.onSurfaceVariant)
            return@Column
        }
        FlowRow {
            d.words.forEachIndexed { i, w ->
                val label = stringResource(R.string.review_draft_word, w.w)
                Text(
                    w.w,
                    style = MaterialTheme.typography.bodyLarge,
                    fontStyle = FontStyle.Italic,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier
                        .heightIn(min = 40.dp)
                        .clickable { onPlayback(PlaybackCommand.PlayFrom((w.startMs - ReviewModel.PRE_ROLL_MS).coerceAtLeast(0))) }
                        .semantics { contentDescription = label }
                        .padding(horizontal = 3.dp, vertical = 8.dp)
                        .testTag(ReviewTags.WORD + "draft_$i"),
                )
            }
        }
    }
}

/** The recording: a big play button beside the scrubber, then −10 s, +10 s and the speed. */
@Composable
private fun AudioBar(p: PlaybackState, onPlayback: (PlaybackCommand) -> Unit) {
    val cs = MaterialTheme.colorScheme
    FieldCard(verticalSpacing = FieldSpacing.sm) {
        if (!p.loaded) {
            Text(stringResource(R.string.review_no_audio), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
            return@FieldCard
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
            val playLabel = stringResource(if (p.playing) R.string.review_pause else R.string.review_play)
            Button(
                onClick = { onPlayback(if (p.playing) PlaybackCommand.Pause else PlaybackCommand.PlayFrom(if (p.positionMs >= p.durationMs) 0 else p.positionMs)) },
                shape = CircleShape,
                modifier = Modifier.size(PRIMARY_TARGET).testTag(ReviewTags.PLAY),
                contentPadding = PaddingValues(0.dp),
            ) { Icon(if (p.playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, playLabel, Modifier.size(36.dp)) }
            Column(Modifier.weight(1f)) {
                Slider(
                    value = if (p.durationMs > 0) p.positionMs.toFloat() / p.durationMs else 0f,
                    onValueChange = { f -> onPlayback(PlaybackCommand.SeekBy((f * p.durationMs).toLong() - p.positionMs)) },
                    colors = SliderDefaults.colors(inactiveTrackColor = cs.surfaceContainerHighest),
                    modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET),
                )
                Row(Modifier.fillMaxWidth()) {
                    Text(clock(p.positionMs), style = MonoSmall, color = cs.onSurfaceVariant)
                    Spacer(Modifier.weight(1f))
                    Text(clock(p.durationMs), style = MonoSmall, color = cs.onSurfaceVariant)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            val pill = Modifier.weight(1f).heightIn(min = SECONDARY_TARGET)
            FilledTonalButton(colors = neutralTonal(), onClick = { onPlayback(PlaybackCommand.SeekBy(-10_000)) }, contentPadding = TIGHT, modifier = pill.testTag(ReviewTags.BACK10)) {
                val d = stringResource(R.string.review_back10)
                Text("−10 s", maxLines = 1, softWrap = false, modifier = Modifier.semantics { contentDescription = d })
            }
            FilledTonalButton(colors = neutralTonal(), onClick = { onPlayback(PlaybackCommand.SeekBy(10_000)) }, contentPadding = TIGHT, modifier = pill.testTag(ReviewTags.FWD10)) {
                val d = stringResource(R.string.review_fwd10)
                Text("+10 s", maxLines = 1, softWrap = false, modifier = Modifier.semantics { contentDescription = d })
            }
            val next = if (p.speed < 1.25f) 1.5f else 1f
            FilledTonalButton(colors = neutralTonal(), onClick = { onPlayback(PlaybackCommand.Speed(next)) }, contentPadding = TIGHT, modifier = pill.testTag(ReviewTags.SPEED)) {
                val shown = if (p.speed < 1.25f) "1×" else "1.5×"
                val d = stringResource(R.string.review_speed, shown)
                Text(shown, maxLines = 1, softWrap = false, modifier = Modifier.semantics { contentDescription = d })
            }
        }
    }
}

/** A quiet tonal button (grey, not the accent): the design's secondary pills. */
@Composable
private fun neutralTonal() = ButtonDefaults.filledTonalButtonColors(
    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor = MaterialTheme.colorScheme.onSurface,
)

private val TIGHT = PaddingValues(horizontal = 10.dp, vertical = 8.dp)

private fun clock(ms: Long): String = "%d:%02d".format(Locale.US, ms / 60_000, (ms / 1000) % 60)

@Composable
private fun ActionBar(
    severity: Severity,
    escalation: Boolean,
    discardPending: Boolean,
    discardLeft: () -> Float,
    onConfirm: (Boolean) -> Unit,
    onDiscard: () -> Unit,
    onUndo: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surfaceContainerLowest, shadowElevation = 8.dp) {
        Column(Modifier.fillMaxWidth().padding(FieldSpacing.page), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            if (discardPending) {
                // The design's snackbar: dark panel, the undo window draining under the words.
                Surface(shape = MaterialTheme.shapes.large, color = cs.inverseSurface, contentColor = cs.inverseOnSurface) {
                    Column(Modifier.fillMaxWidth().padding(FieldSpacing.lg), verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                            Icon(Icons.Outlined.Delete, null, Modifier.size(20.dp))
                            Text(stringResource(R.string.review_discarding), style = MaterialTheme.typography.titleMedium)
                        }
                        LinearProgressIndicator(
                            progress = discardLeft,
                            modifier = Modifier.fillMaxWidth(),
                            color = cs.inversePrimary,
                            trackColor = cs.inverseOnSurface.copy(alpha = 0.25f),
                            drawStopIndicator = {},
                        )
                        Button(
                            onClick = onUndo,
                            colors = ButtonDefaults.buttonColors(containerColor = cs.inversePrimary, contentColor = cs.inverseSurface),
                            modifier = Modifier.fillMaxWidth().height(PRIMARY_TARGET).testTag(ReviewTags.UNDO),
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.Undo, null)
                            Spacer(Modifier.width(FieldSpacing.sm))
                            Text(stringResource(R.string.review_undo), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                return@Column
            }
            // One label either way; a high-severity report is held, and says so under the button.
            val confirm = stringResource(R.string.review_confirm)
            if (ReviewModel.holdToConfirm(severity)) {
                HoldButton(confirm, Modifier.testTag(ReviewTags.CONFIRM)) { onConfirm(false) }
                Text(
                    stringResource(R.string.review_hold_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().testTag(ReviewTags.HOLD_HINT),
                    textAlign = TextAlign.Center,
                )
            } else {
                Button(onClick = { onConfirm(false) }, modifier = Modifier.fillMaxWidth().height(PRIMARY_TARGET).testTag(ReviewTags.CONFIRM)) {
                    Icon(Icons.Outlined.CheckCircle, null)
                    Spacer(Modifier.width(FieldSpacing.sm))
                    Text(confirm, style = MaterialTheme.typography.titleMedium)
                }
            }
            val discard: @Composable (Modifier) -> Unit = { m ->
                FilledTonalButton(
                    onClick = onDiscard,
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = cs.surfaceContainerHigh, contentColor = cs.error),
                    modifier = m.heightIn(min = SECONDARY_TARGET).testTag(ReviewTags.DISCARD),
                ) {
                    Icon(Icons.Outlined.Delete, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(FieldSpacing.sm))
                    Text(stringResource(R.string.review_discard), textAlign = TextAlign.Center)
                }
            }
            val escalate: @Composable (Modifier) -> Unit = { m ->
                FilledTonalButton(
                    onClick = { onConfirm(true) },
                    modifier = m.heightIn(min = SECONDARY_TARGET).testTag(ReviewTags.ESCALATE),
                ) {
                    Icon(Icons.Outlined.Campaign, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(FieldSpacing.sm))
                    Text(stringResource(R.string.review_escalate), textAlign = TextAlign.Center)
                }
            }
            // Side by side at normal size; stacked at large font so "Confirm and alert dispatch" shows whole.
            if (escalation && LocalDensity.current.fontScale >= STACK_FONT_SCALE) {
                escalate(Modifier.fillMaxWidth())
                discard(Modifier.fillMaxWidth())
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    discard(Modifier.weight(1f))
                    if (escalation) escalate(Modifier.weight(1f))
                }
            }
        }
    }
}

/** At or above this font scale the action bar's secondary buttons stack. */
private const val STACK_FONT_SCALE = 1.3f

/**
 * Confirm by holding for [HOLD_MS] (a high-severity report, 04 §2.3 item 7); the fill shows progress and
 * releasing early cancels. Screen readers get a plain click action (holding isn't possible there).
 */
@Composable
private fun HoldButton(label: String, modifier: Modifier, onDone: () -> Unit) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    Box(
        modifier
            .fillMaxWidth()
            .height(PRIMARY_TARGET)
            .background(cs.primary, RoundedCornerShape(36.dp))
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick(label) { onDone(); true }
            }
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    val run = scope.launch {
                        progress.snapTo(0f)
                        progress.animateTo(1f, tween(HOLD_MS.toInt(), easing = LinearEasing))
                        onDone()
                    }
                    tryAwaitRelease()
                    if (progress.value < 1f) {
                        run.cancel()
                        scope.launch { progress.animateTo(0f, tween(150)) }
                    }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        LinearProgressIndicator(
            progress = { progress.value },
            modifier = Modifier.fillMaxSize().padding(4.dp).background(cs.primary, RoundedCornerShape(32.dp)),
            color = cs.onPrimary.copy(alpha = 0.45f),
            trackColor = cs.primary,
            drawStopIndicator = {},
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Icon(Icons.Outlined.CheckCircle, null, tint = cs.onPrimary)
            Text(label, color = cs.onPrimary, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun TextEditDialog(
    title: String,
    initial: String,
    evidence: Long?,
    onPlayback: (PlaybackCommand) -> Unit,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                evidence?.let { ms ->
                    OutlinedButton(onClick = { onPlayback(PlaybackCommand.PlayFrom((ms - ReviewModel.PRE_ROLL_MS).coerceAtLeast(0))) }, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) {
                        Text("▶ " + stringResource(R.string.review_play))
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { onSave(text) }, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_save)) } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_cancel)) } },
    )
}

@Composable
private fun SeverityDialog(current: Severity, onDismiss: () -> Unit, onPick: (Severity) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.review_severity)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ReviewModel.severityChoices(current).forEach { (s, allowed) ->
                    val selected = s == current
                    OutlinedButton(
                        onClick = { onPick(s) },
                        enabled = allowed,
                        border = androidx.compose.foundation.BorderStroke(if (selected) 3.dp else 1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET),
                    ) { Text((if (selected) "✓ " else "") + severityName(s)) }
                }
                if (current != Severity.INFO) Text(stringResource(R.string.review_lower_severity), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_cancel)) } },
    )
}

/** Full-screen pin editor: drag to move, zoom with buttons, then use it or cancel (04 §2.3 item 3). */
@Composable
private fun PinEditor(start: LatLon, context: GeometryView, onCancel: () -> Unit, onUse: (LatLon) -> Unit, modifier: Modifier) {
    var pin by remember { mutableStateOf(start) }
    var zoom by remember { mutableDoubleStateOf(0.0) }
    Column(modifier.fillMaxSize()) {
        PinAdjustMap(pin, context, zoom, onMove = { pin = it }, modifier = Modifier.weight(1f).fillMaxWidth())
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.review_drag_hint), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { zoom -= 1 }, modifier = Modifier.size(SECONDARY_TARGET), contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                    val d = stringResource(R.string.review_zoom_out)
                    Text("−", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { contentDescription = d })
                }
                OutlinedButton(onClick = { zoom += 1 }, modifier = Modifier.size(SECONDARY_TARGET), contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                    val d = stringResource(R.string.review_zoom_in)
                    Text("+", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { contentDescription = d })
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_cancel)) }
            }
            Button(onClick = { onUse(pin) }, modifier = Modifier.fillMaxWidth().height(PRIMARY_TARGET).testTag(ReviewTags.USE_LOCATION)) {
                Text(stringResource(R.string.review_use_location), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
