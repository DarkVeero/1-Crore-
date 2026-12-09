package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Immutable
data class AppColorPalette(
    val themeMode: AppThemeMode,
    val canvasBackground: Color,
    val canvasGridHairline: Color,
    val onCanvas: Color,
    val onCanvasSubtext: Color,
    val cardSurface: Color,
    val subtleSurface: Color,
    val onCard: Color,
    val onCardSubtext: Color,
    val hairline: Color,
    val track: Color,
    val strongBorder: Color,
    val accent: Color,
    val onAccent: Color,
    val navContainer: Color,
    val navDivider: Color,
    val navSelectedIcon: Color,
    val navSelectedText: Color,
    val navIndicator: Color,
    val navUnselected: Color,
    val splashWave: Color,
    val scrim: Color,
    val error: Color,
    val onError: Color
)

val BlackAndWhiteAppPalette = AppColorPalette(
    themeMode = AppThemeMode.BLACK_AND_WHITE,
    canvasBackground = PureWhite,
    canvasGridHairline = CleanerGridHairline,
    onCanvas = PureBlack,
    onCanvasSubtext = SubtextGrey,
    cardSurface = PureWhite,
    subtleSurface = OffWhite,
    onCard = PureBlack,
    onCardSubtext = SubtextGrey,
    hairline = HairlineGrey,
    track = TrackGrey,
    strongBorder = PureBlack,
    accent = PureBlack,
    onAccent = PureWhite,
    navContainer = PureWhite,
    navDivider = HairlineGrey,
    navSelectedIcon = PureBlack,
    navSelectedText = PureBlack,
    navIndicator = FaintGridGrey,
    navUnselected = SubtextGrey,
    splashWave = PureBlack,
    scrim = PureBlack.copy(alpha = 0.45f),
    error = ErrorRed,
    onError = PureWhite
)

val LocalAppPalette = staticCompositionLocalOf { BlackAndWhiteAppPalette }

// Fix 323 Item F (9 Dec 2026, owner order): the system-dark palette —
// the light B&W palette inverted, nothing else. Phone dark → app dark,
// phone light → app light, automatic, no manual toggle.
val DarkBlackAndWhiteAppPalette = AppColorPalette(
    themeMode = AppThemeMode.BLACK_AND_WHITE,
    canvasBackground = PureBlack,
    canvasGridHairline = DarkGridHairline,
    onCanvas = PureWhite,
    onCanvasSubtext = DarkSubtextGrey,
    cardSurface = DarkCardGrey,
    subtleSurface = DarkSubtleGrey,
    onCard = PureWhite,
    onCardSubtext = DarkSubtextGrey,
    hairline = DarkHairlineGrey,
    track = DarkTrackGrey,
    strongBorder = PureWhite,
    accent = PureWhite,
    onAccent = PureBlack,
    navContainer = PureBlack,
    navDivider = DarkHairlineGrey,
    navSelectedIcon = PureWhite,
    navSelectedText = PureWhite,
    navIndicator = DarkNavIndicatorGrey,
    navUnselected = DarkSubtextGrey,
    splashWave = PureWhite,
    scrim = PureBlack.copy(alpha = 0.45f),
    error = DarkErrorRed,
    onError = PureBlack
)

object AppThemeColors {
    val palette: AppColorPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalAppPalette.current
}

@Composable
fun appOutlinedTextFieldColors(): TextFieldColors {
    val palette = AppThemeColors.palette
    return OutlinedTextFieldDefaults.colors(
        focusedBorderColor = palette.accent,
        unfocusedBorderColor = palette.hairline,
        focusedLabelColor = palette.accent,
        unfocusedLabelColor = palette.onCardSubtext,
        focusedTextColor = palette.onCard,
        unfocusedTextColor = palette.onCard,
        focusedPlaceholderColor = palette.onCardSubtext,
        unfocusedPlaceholderColor = palette.onCardSubtext,
        focusedTrailingIconColor = palette.onCardSubtext,
        unfocusedTrailingIconColor = palette.onCardSubtext,
        cursorColor = palette.accent,
        errorBorderColor = palette.error,
        errorLabelColor = palette.error,
        errorTextColor = palette.onCard,
        errorSupportingTextColor = palette.error,
        errorCursorColor = palette.error,
        errorTrailingIconColor = palette.onCardSubtext
    )
}

private val MonochromeLightColorScheme = lightColorScheme(
    primary = PureBlack,
    onPrimary = PureWhite,
    primaryContainer = OffWhite,
    onPrimaryContainer = PureBlack,
    secondary = PureBlack,
    onSecondary = PureWhite,
    secondaryContainer = FaintGridGrey,
    onSecondaryContainer = PureBlack,
    tertiary = SubtextGrey,
    onTertiary = PureWhite,
    background = PureWhite,
    onBackground = PureBlack,
    surface = PureWhite,
    onSurface = PureBlack,
    surfaceVariant = OffWhite,
    onSurfaceVariant = SubtextGrey,
    outline = HairlineGrey,
    outlineVariant = FaintGridGrey,
    error = PureBlack,
    onError = PureWhite
)

private val MonochromeDarkColorScheme = darkColorScheme(
    primary = PureWhite,
    onPrimary = PureBlack,
    primaryContainer = DarkCardGrey,
    onPrimaryContainer = PureWhite,
    secondary = PureWhite,
    onSecondary = PureBlack,
    secondaryContainer = DarkNavIndicatorGrey,
    onSecondaryContainer = PureWhite,
    tertiary = DarkSubtextGrey,
    onTertiary = PureBlack,
    background = PureBlack,
    onBackground = PureWhite,
    surface = PureBlack,
    onSurface = PureWhite,
    surfaceVariant = DarkSubtleGrey,
    onSurfaceVariant = DarkSubtextGrey,
    outline = DarkHairlineGrey,
    outlineVariant = DarkNavIndicatorGrey,
    error = DarkErrorRed,
    onError = PureBlack
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(16.dp)
)

@Composable
fun OneCroreTheme(
    themeMode: AppThemeMode = AppThemeMode.BLACK_AND_WHITE,
    // Fix 323 Item F (owner order 9 Dec 2026): the app follows the
    // SYSTEM theme — phone dark → app dark, phone light → app light,
    // automatic, no manual toggle. Strict inverted B&W, no new palette.
    // The stored themeMode stays single-value "bw" (ThemePreferenceStore);
    // only the light/dark choice is read from the system.
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    // B&W is the only theme (user order 28 Nov 2026); themeMode is kept
    // only so existing call sites keep compiling.
    val palette = if (darkTheme) {
        DarkBlackAndWhiteAppPalette
    } else {
        when (themeMode) {
            AppThemeMode.BLACK_AND_WHITE -> BlackAndWhiteAppPalette
        }
    }
    val colorScheme = if (darkTheme) {
        MonochromeDarkColorScheme
    } else {
        when (themeMode) {
            AppThemeMode.BLACK_AND_WHITE -> MonochromeLightColorScheme
        }
    }
    CompositionLocalProvider(LocalAppPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content
        )
    }
}
