package fieldvoice.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import fieldvoice.ui.theme.FieldVoice

/*
 * The Field Crew design's building blocks (Stitch: card-elevated, card-interactive, badge-status,
 * badge-numeric, banner-with-action, toggle-label, the grouped link list). Screens compose these so
 * a change to the look lands in one place. Spacing: 16 dp page margin, 24 dp between sections.
 */

object FieldSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val page = 16.dp
    val section = 24.dp
}

/** A white card with a hairline border: the design's `card-elevated` (flat, no shadow). */
@Composable
fun FieldCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    container: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    border: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(FieldSpacing.lg),
    verticalSpacing: Dp = FieldSpacing.md,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    val stroke = if (border) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null
    val body: @Composable () -> Unit = {
        Column(Modifier.padding(contentPadding), verticalArrangement = Arrangement.spacedBy(verticalSpacing), content = content)
    }
    if (onClick != null) {
        Surface(onClick = onClick, modifier = modifier.fillMaxWidth(), shape = shape, color = container, border = stroke, content = body)
    } else {
        Surface(modifier = modifier.fillMaxWidth(), shape = shape, color = container, border = stroke, content = body)
    }
}

enum class BadgeTone { Error, Success, Attention, Primary, Neutral }

@Composable
private fun toneColors(tone: BadgeTone): Pair<Color, Color> {
    val cs = MaterialTheme.colorScheme
    return when (tone) {
        BadgeTone.Error -> cs.errorContainer to cs.onErrorContainer
        BadgeTone.Success -> FieldVoice.colors.success to FieldVoice.colors.onSuccess
        BadgeTone.Attention -> cs.secondaryContainer to cs.onSecondaryContainer
        BadgeTone.Primary -> cs.primary to cs.onPrimary
        BadgeTone.Neutral -> cs.surfaceContainerHighest to cs.onSurfaceVariant
    }
}

/** A pill with a dot or an icon: "Recording", "Shift on", "Urgent · Uploading". */
@Composable
fun StatusBadge(text: String, tone: BadgeTone, modifier: Modifier = Modifier, icon: ImageVector? = null, dot: Boolean = icon == null) {
    val (bg, fg) = toneColors(tone)
    Row(
        modifier.background(bg, CircleShape).heightIn(min = 28.dp).padding(horizontal = FieldSpacing.md, vertical = FieldSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when {
            icon != null -> Icon(icon, null, Modifier.size(14.dp), tint = fg)
            dot -> Box(Modifier.size(8.dp).background(if (tone == BadgeTone.Error) MaterialTheme.colorScheme.error else fg, CircleShape))
        }
        Text(text, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
    }
}

/** A round count: "3" beside Reports, the waiting-to-send total. */
@Composable
fun CountBadge(count: Int, modifier: Modifier = Modifier, tone: BadgeTone = BadgeTone.Neutral) {
    val (bg, fg) = when (tone) {
        BadgeTone.Neutral -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurface
        else -> toneColors(tone)
    }
    Box(
        modifier.defaultMinSize(minWidth = 24.dp, minHeight = 24.dp).background(bg, CircleShape).padding(horizontal = FieldSpacing.sm),
        contentAlignment = Alignment.Center,
    ) { Text(count.toString(), style = MaterialTheme.typography.labelMedium, color = fg) }
}

/** A section's title with an optional right-hand word or badge ("Action needed", a count). */
@Composable
fun SectionHeader(title: String, modifier: Modifier = Modifier, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        trailing()
    }
}

enum class BannerTone { Error, Attention, Info }

/**
 * `banner-with-action`: an icon, a title, a line of help and one button. [Error] for something that
 * stops work (location off, signed out), [Attention] for something to check, [Info] for news.
 */
@Composable
fun FieldBanner(
    title: String,
    modifier: Modifier = Modifier,
    body: String? = null,
    icon: ImageVector? = null,
    tone: BannerTone = BannerTone.Error,
    action: (@Composable () -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (tone) {
        BannerTone.Error -> cs.errorContainer to cs.onErrorContainer
        BannerTone.Attention -> cs.surfaceContainerHigh to cs.onSurface
        BannerTone.Info -> cs.surfaceContainerLow to cs.onSurface
    }
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = bg, contentColor = fg) {
        Row(
            Modifier.padding(FieldSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md),
        ) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(20.dp), tint = if (tone == BannerTone.Attention) FieldVoice.colors.warning else fg)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (!body.isNullOrEmpty()) Text(body, style = MaterialTheme.typography.bodyMedium)
            }
            action?.invoke()
        }
    }
}

/** `card-interactive`: a whole-card link with an icon, a title, a line under it and a chevron. */
@Composable
fun NavCard(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    badge: Int? = null,
) {
    FieldCard(modifier, onClick = onClick) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(24.dp), tint = iconTint)
                Spacer(Modifier.width(FieldSpacing.md))
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (!subtitle.isNullOrEmpty()) {
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (badge != null && badge > 0) {
                CountBadge(badge, tone = BadgeTone.Primary)
                Spacer(Modifier.width(FieldSpacing.sm))
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A tinted panel that holds rows divided by hairlines: the design's grouped settings and link lists. */
@Composable
fun FieldGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(content = content)
    }
}

@Composable
fun GroupDivider() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

/** One row of a [FieldGroup] that opens something. 56 dp: a glove hits it. */
@Composable
fun LinkRow(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, supporting: String? = null, icon: ImageVector? = null) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = FieldSpacing.lg, vertical = FieldSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(FieldSpacing.md))
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (!supporting.isNullOrEmpty()) {
                Text(supporting, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A setting with a switch; the whole row toggles (a glove can't hit the switch's own 32 dp). */
@Composable
fun SwitchRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = FieldSpacing.lg, vertical = FieldSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (!supporting.isNullOrEmpty()) {
                Text(supporting, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(FieldSpacing.md))
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * The top of a screen below Home: a back arrow, a title and a line under it, and room on the right
 * for a status badge. [backLabel] is the arrow's spoken name.
 */
@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    backLabel: String = "",
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            IconButton(onBack, Modifier.size(48.dp).semantics { if (backLabel.isNotEmpty()) contentDescription = backLabel }) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, null)
            }
            Spacer(Modifier.width(FieldSpacing.xs))
        }
        Column(Modifier.weight(1f)) {
            Text(
                title, style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (!subtitle.isNullOrEmpty()) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        trailing()
    }
}

/** An icon in a tinted circle: the head of an empty state or a setup step. */
@Composable
fun IconDisc(icon: ImageVector, modifier: Modifier = Modifier, size: Dp = 56.dp, container: Color = MaterialTheme.colorScheme.primaryContainer, tint: Color = MaterialTheme.colorScheme.onPrimaryContainer) {
    Box(modifier.size(size).background(container, CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(size * 0.5f), tint = tint)
    }
}
