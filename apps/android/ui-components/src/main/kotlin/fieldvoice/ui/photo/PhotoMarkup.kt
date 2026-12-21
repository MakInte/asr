package fieldvoice.ui.photo

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.ArrowOutward
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.R

/** The tools of [PhotoMarkup]. */
enum class MarkTool { ARROW, RING, NOTE }

object PhotoMarkupTags {
    const val CANVAS = "markup_canvas"
    const val NOTE_FIELD = "markup_note_field"
    const val NOTE_ADD = "markup_note_add"
    const val UNDO = "markup_undo"
    const val SAVE = "markup_save"
    const val SKIP = "markup_skip"
}

/**
 * Marks on a photo (plan 14 T6.11): drag for an arrow (tail to head) or a ring (corner to corner), tap to
 * place a short note. The photo is never changed: [onDone] gets the marks, and the caller uploads them as a
 * separate transparent layer ([MarkPainter.layer]). "Skip" keeps the photo without marks.
 */
@Composable
fun PhotoMarkup(
    photo: ImageBitmap,
    onDone: (List<Mark>) -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
    initial: List<Mark> = emptyList(),
) {
    val marks = remember { mutableStateListOf<Mark>().apply { addAll(initial) } }
    var tool by remember { mutableStateOf(MarkTool.ARROW) }
    var drawing by remember { mutableStateOf<Mark?>(null) }
    var noteAt by remember { mutableStateOf<At?>(null) }
    var noteText by remember { mutableStateOf("") }
    var box by remember { mutableStateOf(IntSize.Zero) }
    val described = stringResource(R.string.fv_markup_canvas, marks.size)

    fun at(o: Offset) = At(o.x / box.width.coerceAtLeast(1), o.y / box.height.coerceAtLeast(1)).clamp()

    Column(modifier.fillMaxSize().padding(FieldSpacing.page), verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
        Text(stringResource(R.string.fv_markup_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Text(stringResource(R.string.fv_markup_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            ToolChip(MarkTool.ARROW, tool, Icons.Outlined.ArrowOutward, R.string.fv_markup_arrow) { tool = it; noteAt = null }
            ToolChip(MarkTool.RING, tool, Icons.Outlined.Circle, R.string.fv_markup_ring) { tool = it; noteAt = null }
            ToolChip(MarkTool.NOTE, tool, Icons.Outlined.TextFields, R.string.fv_markup_note) { tool = it }
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = { marks.removeLastOrNull() }, enabled = marks.isNotEmpty(),
                modifier = Modifier.heightIn(min = 56.dp).testTag(PhotoMarkupTags.UNDO),
            ) {
                Icon(Icons.AutoMirrored.Outlined.Undo, null, Modifier.size(18.dp))
                Spacer(Modifier.width(FieldSpacing.xs))
                Text(stringResource(R.string.fv_markup_undo))
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .aspectRatio(photo.width.toFloat() / photo.height)
                    .testTag(PhotoMarkupTags.CANVAS)
                    .onSizeChanged { box = it }
                    .semantics { contentDescription = described }
                    .pointerInput(tool) {
                        if (tool == MarkTool.NOTE) {
                            detectTapGestures { noteAt = at(it) }
                        } else {
                            var start = At(0f, 0f)
                            detectDragGestures(
                                onDragStart = { start = at(it) },
                                onDrag = { change, _ ->
                                    val end = at(change.position)
                                    drawing = if (tool == MarkTool.ARROW) Mark.Arrow(start, end) else Mark.Ring(start, end)
                                },
                                onDragEnd = {
                                    drawing?.let { m ->
                                        val (a, b) = when (m) { is Mark.Arrow -> m.from to m.to; is Mark.Ring -> m.a to m.b; else -> start to start }
                                        if (MarkPainter.isDrag(a, b, photo.width, photo.height)) marks += m
                                    }
                                    drawing = null
                                },
                                onDragCancel = { drawing = null },
                            )
                        }
                    }
                    .drawWithContent {
                        drawContent()
                        val shown = marks + listOfNotNull(drawing)
                        drawIntoCanvas { MarkPainter.draw(it.nativeCanvas, this.size.width.toInt(), this.size.height.toInt(), shown) }
                    },
            ) {
                Image(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            }
        }
        noteAt?.let { place ->
            Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    noteText, { noteText = it.take(MAX_NOTE) }, Modifier.weight(1f).testTag(PhotoMarkupTags.NOTE_FIELD),
                    label = { Text(stringResource(R.string.fv_markup_note_label)) }, singleLine = true,
                )
                Button(
                    onClick = { marks += Mark.Note(place, noteText.trim()); noteText = ""; noteAt = null },
                    enabled = noteText.isNotBlank(),
                    modifier = Modifier.heightIn(min = 56.dp).testTag(PhotoMarkupTags.NOTE_ADD),
                ) { Text(stringResource(R.string.fv_markup_note_add)) }
            }
        }
        Button(
            onClick = { onDone(marks.toList()) }, enabled = marks.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).testTag(PhotoMarkupTags.SAVE),
        ) { Text(stringResource(R.string.fv_markup_save), style = MaterialTheme.typography.titleMedium) }
        OutlinedButton(onClick = onSkip, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(PhotoMarkupTags.SKIP)) {
            Text(stringResource(R.string.fv_markup_skip))
        }
    }
}

@Composable
private fun ToolChip(me: MarkTool, current: MarkTool, icon: androidx.compose.ui.graphics.vector.ImageVector, label: Int, pick: (MarkTool) -> Unit) {
    val on = me == current
    val state = stringResource(if (on) R.string.fv_markup_tool_on else R.string.fv_markup_tool_off)
    FilterChip(
        selected = on, onClick = { pick(me) },
        label = { Text(stringResource(label)) },
        leadingIcon = { Icon(icon, null, Modifier.size(18.dp)) },
        modifier = Modifier.heightIn(min = 56.dp).semantics { stateDescription = state },
    )
}

/** Notes are a few words on the photo; longer text belongs in the report. */
private const val MAX_NOTE = 40
