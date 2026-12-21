package fieldvoice.app.fieldcrew

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.guides.Guide
import fieldvoice.sync.guides.GuideKind
import fieldvoice.sync.guides.GuideRepository
import fieldvoice.sync.guides.GuideShelf
import fieldvoice.sync.guides.GuideSync
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.components.StatusBadge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * How-to guides (plan 14 T6.18): the org's guides for this worker's work functions, kept on the phone so they
 * open with no signal. Search by title; Refresh syncs now; a `guide` server event syncs too. Guides are org
 * reference documents, not the worker's recordings, so they sit outside the read gate.
 */
@Composable
fun GuidesRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var shelf by remember { mutableStateOf<GuideShelf?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var syncing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    fun sync() = scope.launch {
        syncing = true
        message = when (val r = CaptureSdk.guides?.sync()) {
            is GuideSync.Synced -> if (r.corrupt > 0) R.string.guides_some_failed else null
            is GuideSync.Failed, null -> R.string.guides_offline_sync
        }
        syncing = false
        reload++
    }

    LaunchedEffect(reload) { shelf = CaptureSdk.guides?.shelf() }
    LaunchedEffect(Unit) {
        sync()
        CaptureSdk.serverChanges.filter { it == "guide" }.collect { sync() }
    }

    val opened = open?.let { id -> shelf?.guides?.firstOrNull { it.id == id && it.file != null } }
    if (opened != null) {
        BackHandler { open = null }
        GuideViewer(opened, onBack = { open = null }, modifier)
        return
    }
    BackHandler { go(Route.Home) }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(FieldSpacing.page),
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg),
    ) {
        ScreenHeader(stringResource(R.string.guides_title), onBack = { go(Route.Home) }, backLabel = stringResource(R.string.gate_back)) {
            OutlinedButton(
                onClick = { sync() }, enabled = !syncing,
                modifier = Modifier.heightIn(min = 56.dp),
                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            ) {
                if (syncing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(FieldSpacing.xs))
                Text(stringResource(R.string.guides_refresh))
            }
        }
        val s = shelf
        val status = when {
            s == null || s.syncedUtcMs == null -> stringResource(if (syncing) R.string.guides_loading else R.string.guides_never)
            else -> stringResource(R.string.guides_as_of, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(s.syncedUtcMs!!)))
        }
        Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        message?.let { FieldBanner(stringResource(it), icon = Icons.Outlined.CloudOff, tone = BannerTone.Info) }
        if (s != null && s.waiting > 0) {
            FieldBanner(stringResource(R.string.guides_waiting, s.waiting), icon = Icons.Outlined.Wifi, tone = BannerTone.Info)
        }

        OutlinedTextField(
            value = query, onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            label = { Text(stringResource(R.string.guides_search)) },
        )

        val guides = s?.guides?.let { GuideRepository.matching(it, query) }.orEmpty()
        when {
            s == null -> Unit
            s.guides.isEmpty() && s.syncedUtcMs != null -> Text(stringResource(R.string.guides_none), style = MaterialTheme.typography.bodyLarge)
            guides.isEmpty() && query.isNotBlank() -> Text(stringResource(R.string.guides_no_match, query.trim()), style = MaterialTheme.typography.bodyLarge)
        }
        guides.forEach { g -> GuideCard(g, onOpen = { open = g.id }) }
    }
}

@Composable
private fun GuideCard(g: Guide, onOpen: () -> Unit) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    FieldCard(onClick = if (g.file != null) onOpen else null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
            Icon(kindIcon(g.kind), null, Modifier.size(24.dp), tint = cs.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                Text(g.title, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(kindLabel(g.kind)) + " · " + Formatter.formatShortFileSize(context, g.entry.size),
                    style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                )
            }
        }
        when {
            g.file == null -> StatusBadge(stringResource(R.string.guides_not_yet), BadgeTone.Neutral)
            g.previous -> StatusBadge(stringResource(R.string.guides_previous), BadgeTone.Attention)
        }
    }
}

private fun kindIcon(k: GuideKind): ImageVector = when (k) {
    GuideKind.PDF -> Icons.Outlined.PictureAsPdf
    GuideKind.IMAGE -> Icons.Outlined.Image
    GuideKind.VIDEO -> Icons.Outlined.Movie
    GuideKind.TEXT, GuideKind.OTHER -> Icons.AutoMirrored.Outlined.MenuBook
}

private fun kindLabel(k: GuideKind): Int = when (k) {
    GuideKind.PDF -> R.string.guides_kind_pdf
    GuideKind.IMAGE -> R.string.guides_kind_image
    GuideKind.VIDEO -> R.string.guides_kind_video
    GuideKind.TEXT -> R.string.guides_kind_text
    GuideKind.OTHER -> R.string.guides_kind_other
}

/** Opens a guide inside the app (no other app sees the file): PDF pages, a picture, a video or text. */
@Composable
private fun GuideViewer(g: Guide, onBack: () -> Unit, modifier: Modifier) {
    val file = g.file!!
    Column(modifier.fillMaxSize().padding(FieldSpacing.page), verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
        ScreenHeader(g.title, onBack = onBack, backLabel = stringResource(R.string.gate_back))
        if (g.previous) FieldBanner(stringResource(R.string.guides_previous_note), icon = Icons.Outlined.Info, tone = BannerTone.Info)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (g.kind) {
                GuideKind.PDF -> PdfPages(file)
                GuideKind.IMAGE -> Picture(file)
                GuideKind.VIDEO -> Video(file)
                GuideKind.TEXT -> PlainText(file)
                GuideKind.OTHER -> Text(stringResource(R.string.guides_cant_open), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** PDF pages rendered at the screen's width, each when it scrolls into view. PdfRenderer is one page at a time. */
@Composable
private fun PdfPages(file: File) {
    val renderer = remember(file) {
        runCatching { PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) }.getOrNull()
    }
    val lock = remember(file) { Mutex() }
    DisposableEffect(renderer) { onDispose { closeWhenIdle(lock, renderer) } }
    if (renderer == null) {
        Text(stringResource(R.string.guides_cant_open), style = MaterialTheme.typography.bodyLarge)
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceIn(320, 1600)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            items((0 until renderer.pageCount).toList()) { index ->
                val page by produceState<Bitmap?>(null, renderer, index, widthPx) {
                    value = withContext(Dispatchers.IO) {
                        lock.withLock {
                            runCatching {
                                renderer.openPage(index).use { p ->
                                    val h = (widthPx.toLong() * p.height / p.width).toInt().coerceAtLeast(1)
                                    Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888).also {
                                        it.eraseColor(Color.WHITE)
                                        p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    }
                                }
                            }.getOrNull()
                        }
                    }
                }
                val b = page
                val description = stringResource(R.string.guides_page, index + 1, renderer.pageCount)
                if (b == null) {
                    Box(Modifier.fillMaxWidth().aspectRatio(0.77f).background(MaterialTheme.colorScheme.surfaceContainerLow))
                } else {
                    Image(b.asImageBitmap(), description, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
                }
            }
        }
    }
}

/** Closes the renderer once no page is being drawn (a page render can't be interrupted). */
private fun closeWhenIdle(lock: Mutex, renderer: PdfRenderer?) {
    renderer ?: return
    CoroutineScope(Dispatchers.IO).launch { lock.withLock { runCatching { renderer.close() } } }
}

@Composable
private fun Picture(file: File) {
    val bitmap by produceState<Bitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }
    bitmap?.let {
        Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), contentScale = ContentScale.FillWidth)
    }
}

@Composable
private fun Video(file: File) {
    AndroidView(
        factory = { ctx ->
            VideoView(ctx).apply {
                setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                setVideoPath(file.path)
                setOnPreparedListener { start() }
            }
        },
        onRelease = { it.stopPlayback() },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun PlainText(file: File) {
    val text by produceState("", file) { value = withContext(Dispatchers.IO) { runCatching { file.readText() }.getOrDefault("") } }
    Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()))
}
