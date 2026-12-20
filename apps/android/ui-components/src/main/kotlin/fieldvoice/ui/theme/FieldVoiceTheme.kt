package fieldvoice.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 04 §2.1: light, dark for night crews, and high contrast (7:1 on state text) for sunlight. */
enum class FieldVoiceContrast { LIGHT, DARK, HIGH }

/*
 * The Field Crew design (Stitch project "Field Crew Android App"): a deep teal primary, amber for
 * attention (hazard, urgent, paused), red only for errors and recording, on cool grey-green surfaces.
 */

private val Light = lightColorScheme(
    primary = Color(0xFF005C55), onPrimary = Color.White,
    primaryContainer = Color(0xFF0F766E), onPrimaryContainer = Color(0xFFA3FAEF),
    secondary = Color(0xFF904D00), onSecondary = Color.White,
    secondaryContainer = Color(0xFFFE932C), onSecondaryContainer = Color(0xFF663500),
    tertiary = Color(0xFF7F4025), onTertiary = Color.White,
    tertiaryContainer = Color(0xFF9C573A), onTertiaryContainer = Color(0xFFFFE5DB),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF93000A),
    background = Color(0xFFF7FAF8), onBackground = Color(0xFF181C1C),
    surface = Color(0xFFF7FAF8), onSurface = Color(0xFF181C1C),
    surfaceDim = Color(0xFFD7DBD9), surfaceBright = Color(0xFFF7FAF8),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF1F4F3),
    surfaceContainer = Color(0xFFEBEFED), surfaceContainerHigh = Color(0xFFE5E9E7),
    surfaceContainerHighest = Color(0xFFE0E3E1),
    surfaceVariant = Color(0xFFD9E5E2), onSurfaceVariant = Color(0xFF3E4947),
    outline = Color(0xFF6E7977), outlineVariant = Color(0xFFBDC9C6),
    inverseSurface = Color(0xFF2D3130), inverseOnSurface = Color(0xFFEEF1F0), inversePrimary = Color(0xFF80D5CB),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF80D5CB), onPrimary = Color(0xFF003733),
    primaryContainer = Color(0xFF0F766E), onPrimaryContainer = Color(0xFFA3FAEF),
    secondary = Color(0xFFFFB77D), onSecondary = Color(0xFF4D2600),
    secondaryContainer = Color(0xFFD97707), onSecondaryContainer = Color(0xFF3C1C00),
    tertiary = Color(0xFFFFB598), onTertiary = Color(0xFF552007),
    tertiaryContainer = Color(0xFF9C573A), onTertiaryContainer = Color(0xFFFFE5DB),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF101414), onBackground = Color(0xFFE0E3E1),
    surface = Color(0xFF101414), onSurface = Color(0xFFE0E3E1),
    surfaceDim = Color(0xFF101414), surfaceBright = Color(0xFF363A39),
    surfaceContainerLowest = Color(0xFF0B0F0E), surfaceContainerLow = Color(0xFF181C1C),
    surfaceContainer = Color(0xFF1C2020), surfaceContainerHigh = Color(0xFF262B2A),
    surfaceContainerHighest = Color(0xFF313635),
    surfaceVariant = Color(0xFF3E4947), onSurfaceVariant = Color(0xFFBDC9C6),
    outline = Color(0xFF889391), outlineVariant = Color(0xFF3E4947),
    inverseSurface = Color(0xFFE0E3E1), inverseOnSurface = Color(0xFF2D3130), inversePrimary = Color(0xFF006A63),
)

/** Black on white, saturated accents and dark outlines: every text pair ≥ 7:1. */
private val High = lightColorScheme(
    primary = Color(0xFF003A35), onPrimary = Color.White,
    primaryContainer = Color(0xFFCFF5F0), onPrimaryContainer = Color.Black,
    secondary = Color(0xFF5A2E00), onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDCBE), onSecondaryContainer = Color.Black,
    tertiary = Color(0xFF4F1F0B), onTertiary = Color.White,
    error = Color(0xFF8C0009), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color.Black,
    background = Color.White, onBackground = Color.Black,
    surface = Color.White, onSurface = Color.Black,
    surfaceVariant = Color(0xFFF1F1F1), onSurfaceVariant = Color.Black,
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFF5F5F5), surfaceContainerHighest = Color(0xFFEDEDED),
    outline = Color.Black, outlineVariant = Color(0xFF444444),
)

/** Colours the Material scheme has no slot for: "done / connected" green and "check this" amber. */
@Immutable
data class FieldVoiceExtraColors(
    val success: Color,
    val onSuccess: Color,
    val warning: Color,
    val onWarning: Color,
)

private val LightExtra = FieldVoiceExtraColors(Color(0xFF15803D), Color.White, Color(0xFFB45309), Color.White)
private val DarkExtra = FieldVoiceExtraColors(Color(0xFF4ADE80), Color(0xFF003914), Color(0xFFFBBF24), Color(0xFF3C1C00))
private val HighExtra = FieldVoiceExtraColors(Color(0xFF0B5A2A), Color.White, Color(0xFF6B3200), Color.White)

val LocalFieldVoiceColors = staticCompositionLocalOf { LightExtra }

/** `FieldVoice.colors.success` etc., beside `MaterialTheme.colorScheme`. */
object FieldVoice {
    val colors: FieldVoiceExtraColors
        @Composable @ReadOnlyComposable get() = LocalFieldVoiceColors.current
}

fun colorScheme(contrast: FieldVoiceContrast): ColorScheme = when (contrast) {
    FieldVoiceContrast.LIGHT -> Light
    FieldVoiceContrast.DARK -> Dark
    FieldVoiceContrast.HIGH -> High
}

private fun extraColors(contrast: FieldVoiceContrast) = when (contrast) {
    FieldVoiceContrast.LIGHT -> LightExtra
    FieldVoiceContrast.DARK -> DarkExtra
    FieldVoiceContrast.HIGH -> HighExtra
}

/*
 * The design's type scale (Work Sans headings, Source Sans 3 body, Source Code Pro numbers). The APK
 * bundles no fonts and fetches none (on-prem: no outside services), so the families are the system's
 * sans and mono; sizes, weights and line heights follow the design.
 */
private val Heading = FontFamily.SansSerif
private val Body = FontFamily.SansSerif

/** Timers and clock times: tabular figures so a running timer doesn't jitter. */
val MonoTimer = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 28.sp, fontFeatureSettings = "tnum")
val MonoSmall = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum")

private val FieldTypography = Typography().let { base ->
    base.copy(
        displaySmall = base.displaySmall.copy(fontFamily = Heading, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp, letterSpacing = (-0.25).sp),
        headlineLarge = base.headlineLarge.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = (-0.2).sp),
        headlineMedium = base.headlineMedium.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = (-0.2).sp),
        headlineSmall = base.headlineSmall.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
        titleLarge = base.titleLarge.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
        titleMedium = base.titleMedium.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
        titleSmall = base.titleSmall.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
        bodyLarge = base.bodyLarge.copy(fontFamily = Body, fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp),
        bodyMedium = base.bodyMedium.copy(fontFamily = Body, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
        bodySmall = base.bodySmall.copy(fontFamily = Body, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
        labelLarge = base.labelLarge.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp),
        labelMedium = base.labelMedium.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.2.sp),
        labelSmall = base.labelSmall.copy(fontFamily = Heading, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.2.sp),
    )
}

/** sm 8, md 12, lg 16 (cards), xl 20 (dialogs); buttons and badges are pills. */
private val FieldShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

@Composable
fun FieldVoiceTheme(contrast: FieldVoiceContrast = FieldVoiceContrast.LIGHT, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalFieldVoiceColors provides extraColors(contrast)) {
        MaterialTheme(colorScheme = colorScheme(contrast), typography = FieldTypography, shapes = FieldShapes, content = content)
    }
}
