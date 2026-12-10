package com.dropline.autodj.ui.theme

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/** DropLine brand palette (same tokens as web/style.css). */
object DL {
    val Bg = Color(0xFF07070C)
    val Bg2 = Color(0xFF0E0E17)
    val Panel = Color(0xFF12121D)
    val PanelHi = Color(0xFF191927)
    val Line = Color(0xFF23233A)
    val LineHi = Color(0xFF34345A)
    val Text = Color(0xFFECEBFF)
    val Dim = Color(0xFF8B8AA8)
    val Faint = Color(0xFF5C5B78)
    val Pink = Color(0xFFFF2D95)      // deck A
    val PinkSoft = Color(0xFFFF8AC4)
    val Cyan = Color(0xFF19E3FF)      // deck B
    val CyanSoft = Color(0xFF8FF1FF)
    val Violet = Color(0xFFB26BFF)
    val Ok = Color(0xFF3DFFA8)
    val Warn = Color(0xFFFFB84D)
    val Err = Color(0xFFFF5A6E)
    val Hook = Color(0xFFFFD24D)

    val brandBrush get() = Brush.linearGradient(listOf(Pink, Violet))
    val brandH get() = Brush.horizontalGradient(listOf(Pink, Violet, Cyan))

    fun deck(i: Int) = if (i == 0) Pink else Cyan
    fun deckSoft(i: Int) = if (i == 0) PinkSoft else CyanSoft
}

/** Port of web/app.js camelotColor(): hsl(((num-1)*30+140) % 360, 85%, 62%). */
fun camelotColor(camelot: String?): Color {
    val num = camelot?.dropLast(1)?.toIntOrNull() ?: return Color(0xFF444444)
    return Color.hsl((((num - 1) * 30 + 140) % 360).toFloat(), 0.85f, 0.62f)
}
