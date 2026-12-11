package app.glass.receiver.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object GlassColors {
    val Canvas = Color(0xFF05070B)
    val Surface = Color(0xFF0C121C)
    val CardTop = Color(0xFF172234)
    val CardBottom = Color(0xFF0E1522)
    val CardElevated = Color(0xFF1C293E)
    val Hairline = Color(0x1FFFFFFF)
    val HairlineStrong = Color(0x33FFFFFF)

    val Accent = Color(0xFF38BDF8)
    val AccentDeep = Color(0xFF0284C7)
    val AccentSoft = Color(0x2638BDF8)

    val Ready = Color(0xFF34D399)
    val ReadySoft = Color(0x2434D399)
    val Searching = Color(0xFFFBBF24)
    val SearchingSoft = Color(0x24FBBF24)
    val Danger = Color(0xFFF87171)

    val TextPrimary = Color(0xFFF4F7FB)
    val TextSecondary = Color(0xFF93A3B8)
    val TextTertiary = Color(0xFF5D6E85)
}

private val GlassDarkColorScheme = darkColorScheme(
    primary = GlassColors.Accent,
    onPrimary = Color(0xFF031724),
    primaryContainer = GlassColors.AccentSoft,
    onPrimaryContainer = GlassColors.TextPrimary,
    secondary = GlassColors.Ready,
    onSecondary = Color(0xFF032117),
    background = GlassColors.Canvas,
    onBackground = GlassColors.TextPrimary,
    surface = GlassColors.Surface,
    onSurface = GlassColors.TextPrimary,
    surfaceVariant = GlassColors.CardElevated,
    onSurfaceVariant = GlassColors.TextSecondary,
    outline = GlassColors.Hairline,
    error = GlassColors.Danger,
)

private val GlassTypography = Typography(
    displaySmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.6).sp,
    ),
    headlineMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
)

@Composable
fun GlassReceiverTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = GlassDarkColorScheme,
        typography = GlassTypography,
        content = content,
    )
}
