package fieldvoice.app.fieldcrew.devtools

import android.app.Activity
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import fieldvoice.capture.sdk.bench.BenchConfig

/**
 * Release: no dev tools (T1.10). No sampler, no export, no shell-driven shift start. The real ones live in
 * `src/devtools` (debug and bench builds only); checkReleaseMergedManifest proves no FileProvider here.
 */
object DevTools {
    val bench: BenchConfig? = null

    @Suppress("UNUSED_PARAMETER")
    fun handle(activity: Activity, intent: Intent?) = Unit

    @Suppress("UNUSED_PARAMETER")
    @Composable
    fun HomeTools(modifier: Modifier = Modifier) = Unit
}
