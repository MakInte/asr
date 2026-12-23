package fieldvoice.ui.review

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import fieldvoice.core.assets.AssetIds
import fieldvoice.core.faults.FaultGeo
import fieldvoice.ui.components.R
import fieldvoice.ui.map.LatLon
import kotlin.math.roundToInt

/** One register asset the picker offers: [id] is the external id a pick writes to `/fields/asset_id`. */
data class AssetChoice(val id: String, val type: String, val name: String?, val distanceM: Double)

/** Assets near a point, nearest first. [fresh] false: the last list found, the server not reachable. */
data class AssetChoices(val assets: List<AssetChoice>, val attributions: List<String>, val fresh: Boolean)

/** Where the picker's list comes from; the app backs it with the asset register (Rscribe T8.1). */
fun interface AssetFinder {
    suspend fun near(lat: Double, lon: Double, preferType: String?): AssetChoices
}

/** Null, the default: the asset id is a plain text field, as before T8.1. */
val LocalAssetFinder = compositionLocalOf<AssetFinder?> { null }

object AssetPickerTags {
    const val FIELD = "asset_picker_field"
    const val LIST = "asset_picker_list"
    fun row(id: String) = "asset_row_$id"
}

/**
 * The asset id editor (Rscribe T8.1, T6.16's phone half): the register's assets near the report, nearest
 * first with the report's asset type ahead. Tapping one saves its id; typing or dictating ("pole four four
 * one seven") narrows the list the way the server's verifier reads ids. Save keeps whatever was typed, for
 * an asset the register doesn't have yet: the verifier flags it for the dispatcher.
 */
@Composable
internal fun AssetPickerDialog(
    title: String,
    initial: String,
    near: LatLon?,
    assetType: String?,
    finder: AssetFinder,
    evidence: Long?,
    onPlayback: (PlaybackCommand) -> Unit,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    var choices by remember { mutableStateOf<AssetChoices?>(null) }
    LaunchedEffect(near, assetType) {
        choices = near?.let { finder.near(it.lat, it.lon, assetType) } ?: AssetChoices(emptyList(), emptyList(), fresh = true)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.review_asset_hint), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag(AssetPickerTags.FIELD))
                evidence?.let { ms ->
                    OutlinedButton(onClick = { onPlayback(PlaybackCommand.PlayFrom((ms - ReviewModel.PRE_ROLL_MS).coerceAtLeast(0))) }, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) {
                        Text("▶ " + stringResource(R.string.review_play))
                    }
                }
                val c = choices
                // While editing, the current id is what's typed: a list that still has only it would say nothing new.
                val typed = text.takeUnless { it == initial }.orEmpty()
                val shown = c?.assets?.filter { AssetIds.matches(it.id, typed) }.orEmpty()
                when {
                    c == null -> Text(stringResource(R.string.review_asset_loading), style = MaterialTheme.typography.bodySmall)
                    c.assets.isEmpty() -> Text(stringResource(R.string.review_asset_none), style = MaterialTheme.typography.bodySmall)
                    shown.isEmpty() -> Text(stringResource(R.string.review_asset_no_match), style = MaterialTheme.typography.bodySmall)
                }
                if (c != null && !c.fresh) Text(stringResource(R.string.review_asset_offline), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                if (shown.isNotEmpty()) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp).testTag(AssetPickerTags.LIST)) {
                        items(shown, key = { it.id }) { a ->
                            AssetRow(a, selected = AssetIds.normalize(a.id) == AssetIds.normalize(initial)) { onSave(a.id) }
                            HorizontalDivider()
                        }
                    }
                }
                c?.attributions?.takeIf { it.isNotEmpty() && shown.isNotEmpty() }?.let {
                    Text(it.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = { Button(onClick = { onSave(text) }, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_save)) } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = SECONDARY_TARGET)) { Text(stringResource(R.string.review_cancel)) } },
    )
}

@Composable
private fun AssetRow(a: AssetChoice, selected: Boolean, onPick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = SECONDARY_TARGET).clickable(role = Role.Button, onClick = onPick)
            .padding(horizontal = 4.dp, vertical = 8.dp).testTag(AssetPickerTags.row(a.id)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text((if (selected) "✓ " else "") + a.id, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(listOfNotNull(a.type.replace('_', ' '), a.name).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        }
        Text(distanceText(a.distanceM), style = MaterialTheme.typography.bodyMedium)
    }
}

/** US units: feet up to 1,000 ft, then tenths of a mile. */
@Composable
internal fun distanceText(m: Double): String {
    val ft = m * FaultGeo.FEET_PER_M
    return if (ft < 1000) stringResource(R.string.review_asset_feet, ((ft / 10).roundToInt() * 10).coerceAtLeast(10))
    else stringResource(R.string.review_asset_miles, m / FaultGeo.M_PER_MILE)
}
