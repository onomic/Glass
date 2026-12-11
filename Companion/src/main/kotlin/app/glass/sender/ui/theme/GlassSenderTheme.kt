package app.glass.sender.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object CompanionColors {
    val Canvas = Color(0xFF05070B)
    val Surface = Color(0xFF0C121C)
    val CardTop = Color(0xFF172234)
    val CardBottom = Color(0xFF0E1522)
    val CardElevated = Color(0xFF1C293E)
    val Hairline = Color(0x1FFFFFFF)

    val Accent = Color(0xFF38BDF8)
    val AccentSoft = Color(0x2638BDF8)

    val Ready = Color(0xFF34D399)
    val ReadySoft = Color(0x2434D399)
    val Caution = Color(0xFFFBBF24)
    val CautionSoft = Color(0x24FBBF24)
    val Danger = Color(0xFFF87171)
    val DangerSoft = Color(0x24F87171)

    val TextPrimary = Color(0xFFF4F7FB)
    val TextSecondary = Color(0xFF93A3B8)
    val TextTertiary = Color(0xFF5D6E85)
}

private val CompanionColorScheme = darkColorScheme(
    primary = CompanionColors.Accent,
    onPrimary = Color(0xFF031724),
    secondary = CompanionColors.Ready,
    onSecondary = Color(0xFF032117),
    background = CompanionColors.Canvas,
    onBackground = CompanionColors.TextPrimary,
    surface = CompanionColors.Surface,
    onSurface = CompanionColors.TextPrimary,
    surfaceVariant = CompanionColors.CardElevated,
    onSurfaceVariant = CompanionColors.TextSecondary,
    outline = CompanionColors.Hairline,
    error = CompanionColors.Danger,
)

private val CompanionTypography = Typography(
    displaySmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.6).sp,
    ),
    headlineMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.4).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
)

@Composable
fun GlassSenderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CompanionColorScheme,
        typography = CompanionTypography,
        content = content,
    )
}
