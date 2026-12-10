package com.dropline.autodj.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.dropline.autodj.R

val Jakarta = FontFamily(
    Font(R.font.jakarta_regular, FontWeight.Normal),
    Font(R.font.jakarta_medium, FontWeight.Medium),
    Font(R.font.jakarta_semibold, FontWeight.SemiBold),
    Font(R.font.jakarta_bold, FontWeight.Bold),
    Font(R.font.jakarta_extrabold, FontWeight.ExtraBold),
)

private fun s(size: Int, weight: FontWeight, line: Int, track: Double = 0.0) = TextStyle(
    fontFamily = Jakarta, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp, letterSpacing = track.em,
)

val DropLineTypography = Typography(
    displayLarge = s(52, FontWeight.ExtraBold, 56, -0.02),
    displayMedium = s(42, FontWeight.ExtraBold, 48, -0.02),
    displaySmall = s(34, FontWeight.ExtraBold, 40, -0.015),
    headlineLarge = s(30, FontWeight.ExtraBold, 36, -0.01),
    headlineMedium = s(26, FontWeight.ExtraBold, 32, -0.01),
    headlineSmall = s(22, FontWeight.Bold, 28, -0.005),
    titleLarge = s(20, FontWeight.Bold, 26),
    titleMedium = s(16, FontWeight.Bold, 22),
    titleSmall = s(14, FontWeight.SemiBold, 20),
    bodyLarge = s(16, FontWeight.Normal, 24),
    bodyMedium = s(14, FontWeight.Normal, 20),
    bodySmall = s(12, FontWeight.Medium, 16),
    labelLarge = s(14, FontWeight.Bold, 20, 0.01),
    labelMedium = s(12, FontWeight.SemiBold, 16, 0.02),
    labelSmall = s(10, FontWeight.Bold, 14, 0.12),
)

private val Scheme = darkColorScheme(
    primary = DL.Pink,
    onPrimary = DL.Text,
    primaryContainer = DL.Pink.copy(alpha = 0.18f),
    onPrimaryContainer = DL.PinkSoft,
    secondary = DL.Cyan,
    onSecondary = DL.Bg,
    secondaryContainer = DL.PanelHi,
    onSecondaryContainer = DL.Text,
    tertiary = DL.Violet,
    background = DL.Bg,
    onBackground = DL.Text,
    surface = DL.Bg,
    onSurface = DL.Text,
    surfaceVariant = DL.Panel,
    onSurfaceVariant = DL.Dim,
    surfaceContainerLowest = DL.Bg,
    surfaceContainerLow = DL.Bg2,
    surfaceContainer = DL.Panel,
    surfaceContainerHigh = DL.PanelHi,
    surfaceContainerHighest = DL.Line,
    surfaceBright = DL.PanelHi,
    surfaceDim = DL.Bg,
    inverseSurface = DL.Text,
    inverseOnSurface = DL.Bg,
    outline = DL.LineHi,
    outlineVariant = DL.Line,
    error = DL.Err,
    onError = DL.Bg,
    scrim = DL.Bg,
)

val DropLineShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun DropLineTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, typography = DropLineTypography, shapes = DropLineShapes) {
        CompositionLocalProvider(LocalContentColor provides DL.Text, content = content)
    }
}
