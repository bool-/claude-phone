package lol.fucking.phone.ui.theme

import androidx.compose.ui.graphics.Color

/** Claude's warm dark palette, shared by the overlay and the settings screen. */
object ClaudeColors {
    val Coral = Color(0xFFD97757)
    val CoralDeep = Color(0xFFC15F3C)
    val Peach = Color(0xFFF2B38F)
    val Violet = Color(0xFFA99BF5)

    val Ink = Color(0xFF141413)
    val Night = Color(0xFF1A1918)
    val Card = Color(0xFF242321)
    val CardHigh = Color(0xFF302F2C)
    val CardHighest = Color(0xFF3A3935)
    val Outline = Color(0xFF45433E)

    val Text = Color(0xFFF5F4EE)
    val TextMuted = Color(0xFFBFBDB4)
    val TextFaint = Color(0xFF8C897F)

    val Success = Color(0xFF86D19F)
    val Amber = Color(0xFFE9B865)
    val Error = Color(0xFFF28B82)

    /** The listening glow, in the order it sweeps across the card. */
    val Aurora = listOf(Coral, Peach, Violet, Coral)
}
