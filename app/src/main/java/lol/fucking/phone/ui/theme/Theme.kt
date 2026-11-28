package lol.fucking.phone.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val ClaudeDarkScheme = darkColorScheme(
    primary = ClaudeColors.Coral,
    onPrimary = Color(0xFFFFF8F4),
    primaryContainer = Color(0xFF5B2B1B),
    onPrimaryContainer = ClaudeColors.Peach,
    inversePrimary = ClaudeColors.CoralDeep,
    secondary = ClaudeColors.Peach,
    onSecondary = ClaudeColors.Ink,
    secondaryContainer = Color(0xFF3B2F28),
    onSecondaryContainer = Color(0xFFF7DCCB),
    tertiary = ClaudeColors.Violet,
    onTertiary = ClaudeColors.Ink,
    tertiaryContainer = Color(0xFF2F2A47),
    onTertiaryContainer = Color(0xFFDDD6FF),
    background = ClaudeColors.Night,
    onBackground = ClaudeColors.Text,
    surface = ClaudeColors.Night,
    onSurface = ClaudeColors.Text,
    surfaceVariant = ClaudeColors.CardHigh,
    onSurfaceVariant = ClaudeColors.TextMuted,
    surfaceTint = ClaudeColors.Coral,
    inverseSurface = ClaudeColors.Text,
    inverseOnSurface = ClaudeColors.Ink,
    error = ClaudeColors.Error,
    onError = ClaudeColors.Ink,
    errorContainer = Color(0xFF5C201B),
    onErrorContainer = Color(0xFFFFDAD5),
    outline = Color(0xFF5A5751),
    outlineVariant = ClaudeColors.Outline,
    scrim = Color.Black,
    surfaceBright = ClaudeColors.CardHighest,
    surfaceDim = ClaudeColors.Night,
    surfaceContainerLowest = ClaudeColors.Ink,
    surfaceContainerLow = Color(0xFF1F1E1C),
    surfaceContainer = ClaudeColors.Card,
    surfaceContainerHigh = ClaudeColors.CardHigh,
    surfaceContainerHighest = ClaudeColors.CardHighest,
)

/** Always dark, like Gemini's overlay: the card has to read well over any app and over the lock screen. */
@Composable
fun ClaudeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ClaudeDarkScheme,
        typography = ClaudeTypography,
        content = content,
    )
}
