package fieldvoice.app.fieldcrew

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import fieldvoice.ui.components.FieldSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** A photo as the camera gave it: an upright JPEG with no metadata, and when it was taken. */
class TakenPhoto(val jpeg: ByteArray, val takenAtUtcMs: Long, val preview: Bitmap)

/**
 * The in-app camera for fault photos (plan 14 T6.10): a preview, a 72 dp shutter, then "Use photo" or
 * "Retake". The picture never touches the disk here: CameraX hands it over in memory, it is turned upright
 * and re-encoded (which drops EXIF, so no hidden location or device details go with it) and the caller
 * seals it. Assumes the camera permission is granted.
 */
@Composable
fun PhotoCapture(title: String, hint: String, onUse: (TakenPhoto) -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onCancel)
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var taken by remember { mutableStateOf<TakenPhoto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val preview = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
    val capture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy(Size(2048, 1536), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                    .build(),
            )
            .build()
    }

    // The camera is open only while the preview shows; the review step lets it go.
    val reviewing = taken != null
    DisposableEffect(reviewing) {
        var provider: ProcessCameraProvider? = null
        val job = if (reviewing) null else scope.launch {
            runCatching {
                val p = ProcessCameraProvider.awaitInstance(context)
                provider = p
                val use = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, use, capture)
            }.onFailure { failed = true }
        }
        onDispose {
            job?.cancel()
            provider?.unbindAll()
        }
    }

    fun shoot() {
        busy = true
        capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val at = System.currentTimeMillis()
                scope.launch {
                    taken = runCatching { withContext(Dispatchers.Default) { upright(image, at) } }.getOrNull()
                    if (taken == null) failed = true
                    busy = false
                }
            }

            override fun onError(exception: ImageCaptureException) {
                busy = false
                failed = true
            }
        })
    }

    Column(modifier.fillMaxSize().padding(FieldSpacing.page), verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            val shot = taken
            if (shot != null) {
                Image(
                    shot.preview.asImageBitmap(), stringResource(R.string.photo_review_description),
                    Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                )
            } else {
                AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
                if (busy) CircularProgressIndicator()
            }
        }
        if (failed) {
            Text(stringResource(R.string.photo_camera_failed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        val shot = taken
        if (shot != null) {
            Button(onClick = { onUse(shot) }, modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)) {
                Text(stringResource(R.string.photo_use), style = MaterialTheme.typography.titleMedium)
            }
            OutlinedButton(onClick = { taken = null; failed = false }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text(stringResource(R.string.photo_retake))
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                FilledIconButton(onClick = ::shoot, enabled = !busy, modifier = Modifier.size(72.dp), shape = CircleShape) {
                    Icon(Icons.Outlined.PhotoCamera, stringResource(R.string.photo_take), Modifier.size(32.dp))
                }
            }
        }
        TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.faults_cancel), textAlign = TextAlign.Center)
        }
    }
}

/** Decodes the camera's JPEG, turns it upright, caps it at [MAX_EDGE] px and re-encodes it without EXIF. */
private fun upright(image: ImageProxy, at: Long): TakenPhoto = image.use {
    val buf = it.planes[0].buffer
    val raw = ByteArray(buf.remaining()).also(buf::get)
    val rotation = it.imageInfo.rotationDegrees
    val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: error("not a JPEG")
    val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(decoded.width, decoded.height))
    val m = Matrix().apply { postScale(scale, scale); postRotate(rotation.toFloat()) }
    val bmp = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
    TakenPhoto(out.toByteArray(), at, bmp)
}

private const val MAX_EDGE = 2048
private const val QUALITY = 85
