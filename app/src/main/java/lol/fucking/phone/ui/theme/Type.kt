package lol.fucking.phone.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Material 3 type scale with slightly tighter, calmer headings. All sizes are sp, so system font scale applies. */
val ClaudeTypography: Typography = Typography().run {
    copy(
        headlineMedium = headlineMedium.copy(fontWeight = FontWeight.Medium, letterSpacing = (-0.25).sp),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.Medium),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp),
        bodyLarge = bodyLarge.copy(letterSpacing = 0.1.sp),
        bodyMedium = bodyMedium.copy(letterSpacing = 0.1.sp),
        labelLarge = labelLarge.copy(letterSpacing = 0.1.sp),
    )
}

/** Text styles for the takeover card. */
object ClaudeText {
    /** What Claude says: large and easy to read at arm's length. */
    val Reply = TextStyle(fontSize = 22.sp, lineHeight = 31.sp, fontWeight = FontWeight.Normal, letterSpacing = 0.sp)
    val Notice = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Normal)
    val Thinking = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
    val Status = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp)
    val Chip = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp)
    val Badge = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp)
}
