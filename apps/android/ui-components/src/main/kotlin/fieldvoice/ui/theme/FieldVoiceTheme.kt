package fieldvoice.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 04 §2.1: light, dark for night crews, and high contrast (7:1 on state text) for sunlight. */
enum class FieldVoiceContrast { LIGHT, DARK, HIGH }

private val Light = lightColorScheme(
    primary = Color(0xFF1F57C3), onPrimary = Color.White,
    tertiary = Color(0xFF8A4F00), onTertiary = Color.White,
    error = Color(0xFFB3261E),
    background = Color(0xFFFAFAFC), onBackground = Color(0xFF15181D),
    surface = Color(0xFFFAFAFC), onSurface = Color(0xFF15181D),
    secondaryContainer = Color(0xFFDCE5F5), onSecondaryContainer = Color(0xFF0F1A2E),
    surfaceVariant = Color(0xFFE4E8EE), onSurfaceVariant = Color(0xFF3D434C), outline = Color(0xFF6B7280),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF9CC2FF), onPrimary = Color(0xFF002A6B),
    tertiary = Color(0xFFFFB866), onTertiary = Color(0xFF3D2200),
    error = Color(0xFFFFB4AB),
    background = Color(0xFF111418), onBackground = Color(0xFFE4E7EB),
    surface = Color(0xFF111418), onSurface = Color(0xFFE4E7EB),
    secondaryContainer = Color(0xFF2C3A52), onSecondaryContainer = Color(0xFFDCE5F5),
    surfaceVariant = Color(0xFF2A2F36), onSurfaceVariant = Color(0xFFC3C8D0), outline = Color(0xFF9AA3AE),
)

/** Black on white, saturated accents and dark outlines: every text pair ≥ 7:1. */
private val High = lightColorScheme(
    primary = Color(0xFF002A80), onPrimary = Color.White,
    secondary = Color(0xFF000000), onSecondary = Color.White,
    tertiary = Color(0xFF5A2E00), onTertiary = Color.White,
    error = Color(0xFF8C0009), onError = Color.White,
    background = Color.White, onBackground = Color.Black,
    surface = Color.White, onSurface = Color.Black,
    surfaceVariant = Color(0xFFF1F1F1), onSurfaceVariant = Color.Black,
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFF5F5F5), surfaceContainerHighest = Color(0xFFEDEDED),
    secondaryContainer = Color(0xFFDDE6FF), onSecondaryContainer = Color.Black,
    primaryContainer = Color(0xFFDDE6FF), onPrimaryContainer = Color.Black,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color.Black,
    outline = Color.Black, outlineVariant = Color(0xFF444444),
)

fun colorScheme(contrast: FieldVoiceContrast): ColorScheme = when (contrast) {
    FieldVoiceContrast.LIGHT -> Light
    FieldVoiceContrast.DARK -> Dark
    FieldVoiceContrast.HIGH -> High
}

@Composable
fun FieldVoiceTheme(contrast: FieldVoiceContrast = FieldVoiceContrast.LIGHT, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colorScheme(contrast), content = content)
}
