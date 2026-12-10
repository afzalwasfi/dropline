package com.dropline.autodj.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.ui.theme.DL
import com.dropline.autodj.ui.theme.camelotColor
import kotlin.math.sin

private val ChipShape = RoundedCornerShape(6.dp)

/** Camelot key, filled with the key's wheel colour (like the web app's .kc chip). */
@Composable
fun KeyChip(camelot: String?, keyName: String? = null, modifier: Modifier = Modifier, large: Boolean = false) {
    if (camelot == null) return
    val c = camelotColor(camelot)
    Row(
        modifier.clip(ChipShape).background(c).padding(horizontal = if (large) 10.dp else 6.dp, vertical = if (large) 4.dp else 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(camelot, color = Color(0xFF0A0A12), style = if (large) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium, fontWeight = FontWeight.ExtraBold)
        if (keyName != null) {
            Text(" · $keyName", color = Color(0xFF0A0A12).copy(alpha = 0.75f), style = if (large) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium)
        }
    }
}

/** Translucent pill with a value and a small unit: "128.0 BPM". */
@Composable
fun ValuePill(value: String, unit: String?, modifier: Modifier = Modifier, color: Color = DL.Text) {
    Row(
        modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.08f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(50))
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(value, color = color, style = MaterialTheme.typography.labelLarge)
        if (unit != null) Text(" $unit", color = DL.Dim, style = MaterialTheme.typography.labelSmall)
    }
}

data class StatusLook(val label: String, val fg: Color, val bg: Color, val busy: Boolean = false)

fun statusLook(s: ItemStatus): StatusLook = when (s) {
    ItemStatus.RESOLVING -> StatusLook("FINDING", DL.Warn, DL.Warn.copy(alpha = 0.14f), true)
    ItemStatus.QUEUED -> StatusLook("QUEUED", DL.Dim, Color.White.copy(alpha = 0.06f))
    ItemStatus.DOWNLOADING -> StatusLook("DOWNLOADING", DL.Warn, DL.Warn.copy(alpha = 0.14f), true)
    ItemStatus.DECODING -> StatusLook("DECODING", DL.Warn, DL.Warn.copy(alpha = 0.14f), true)
    ItemStatus.ANALYZING -> StatusLook("ANALYZING", DL.Violet, DL.Violet.copy(alpha = 0.16f), true)
    ItemStatus.READY -> StatusLook("READY", DL.Ok, DL.Ok.copy(alpha = 0.12f))
    ItemStatus.NEXT -> StatusLook("UP NEXT", DL.Bg, DL.Cyan)
    ItemStatus.PLAYING -> StatusLook("LIVE", DL.Bg, DL.Ok)
    ItemStatus.PLAYED -> StatusLook("PLAYED", DL.Faint, Color.White.copy(alpha = 0.05f))
    ItemStatus.ERROR -> StatusLook("ERROR", DL.Err, DL.Err.copy(alpha = 0.14f))
}

@Composable
fun StatusChip(status: ItemStatus, progress: Float?, modifier: Modifier = Modifier) {
    val look = statusLook(status)
    val label = if (status == ItemStatus.DOWNLOADING && progress != null) "${look.label} ${(progress * 100).toInt()}%" else look.label
    Box(modifier.clip(ChipShape).background(look.bg)) {
        if (status == ItemStatus.DOWNLOADING && progress != null) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(look.fg.copy(alpha = 0.22f)))
        }
        Text(
            label, color = look.fg, style = MaterialTheme.typography.labelSmall, fontSize = 9.5.sp,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), textAlign = TextAlign.Center,
        )
    }
}

/** Small horizontal energy meter (pink → violet → cyan). */
@Composable
fun EnergyBar(energy: Double?, modifier: Modifier = Modifier, width: Dp = 28.dp) {
    if (energy == null) return
    Box(modifier.width(width).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.1f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(energy.toFloat().coerceIn(0.05f, 1f)).background(DL.brandH))
    }
}

/** Three bouncing bars, the universal "this is playing" marker. */
@Composable
fun EqualizerIcon(modifier: Modifier = Modifier, color: Color = DL.Ok, playing: Boolean = true, size: Dp = 14.dp) {
    val still = LocalInspectionMode.current || !playing || rememberReducedMotion()
    val phase = if (still) {
        0.35f
    } else {
        val tr = rememberInfiniteTransition(label = "eq")
        val p by tr.animateFloat(0f, 6.2832f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart), label = "eqp")
        p
    }
    Canvas(modifier.size(size)) {
        val w = this.size.width / 5f
        val hs = floatArrayOf(0.55f + 0.45f * sin(phase), 0.5f + 0.5f * sin(phase * 2 + 1.7f), 0.5f + 0.45f * sin(phase + 3.3f))
        for (i in 0..2) {
            val h = this.size.height * hs[i].coerceIn(0.2f, 1f)
            drawRoundRect(color, Offset(i * 2 * w, this.size.height - h), Size(w, h), CornerRadius(w / 2))
        }
    }
}

/** Live dot that pulses. */
@Composable
fun PulseDot(color: Color, modifier: Modifier = Modifier, live: Boolean = true) {
    val still = LocalInspectionMode.current || !live || rememberReducedMotion()
    val a = if (still) 1f else {
        val tr = rememberInfiniteTransition(label = "pulse")
        val v by tr.animateFloat(1f, 0.35f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pa")
        v
    }
    Box(modifier.size(8.dp).clip(CircleShape).background(color.copy(alpha = if (live) a else 0.5f)))
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(text.uppercase(), style = MaterialTheme.typography.labelSmall, color = DL.Dim)
        trailing?.invoke()
    }
}

/** Gradient progress line (pink → cyan). */
@Composable
fun GradientProgress(progress: Float, modifier: Modifier = Modifier, height: Dp = 4.dp, track: Color = Color.White.copy(alpha = 0.1f)) {
    Box(modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(height)).background(track)) {
        Box(
            Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f))
                .background(Brush.horizontalGradient(listOf(DL.Pink, DL.Violet, DL.Cyan)), RoundedCornerShape(height))
        )
    }
}

/** Brush that fades an accent colour into the page background (ambient light). */
fun ambientBrush(c: Color, center: Offset, radius: Float) = Brush.radialGradient(listOf(c.copy(alpha = 0.45f), c.copy(alpha = 0.12f), Color.Transparent), center, radius)
