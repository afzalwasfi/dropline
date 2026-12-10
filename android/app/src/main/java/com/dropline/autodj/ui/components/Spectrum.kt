package com.dropline.autodj.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.dropline.autodj.ui.theme.DL
import kotlin.math.max

private class SpecState(n: Int) {
    val level = FloatArray(n)
    val peak = FloatArray(n)
    var lastNanos = 0L
    var lastStill = 0L
}

/**
 * 64-band spectrum (pink → violet → cyan) with falling peak caps and a soft floor reflection.
 * Smoothing (fast attack / slow release) runs in the draw phase. With reduced motion the bars
 * update twice a second without smoothing or peaks.
 */
@Composable
fun SpectrumVisualizer(frames: EngineFrames, modifier: Modifier = Modifier, reducedMotion: Boolean = rememberReducedMotion()) {
    val st = remember { SpecState(64) }
    val brush = remember { Brush.horizontalGradient(listOf(DL.Pink, DL.Violet, DL.Cyan)) }
    Canvas(modifier.semantics { contentDescription = "Live spectrum visualiser" }) {
        frames.tick.value
        val spec = frames.spectrum
        val n = 64
        val now = frames.frameNanos
        if (reducedMotion) {
            if (now == 0L || now - st.lastStill > 500_000_000L) {
                st.lastStill = now
                for (i in 0 until n) st.level[i] = spec?.getOrNull(i) ?: 0f
            }
        } else {
            val dt = if (st.lastNanos == 0L || now == 0L) 1f else ((now - st.lastNanos) / 16_666_667f).coerceIn(0.2f, 4f)
            st.lastNanos = now
            for (i in 0 until n) {
                val target = spec?.getOrNull(i) ?: 0f
                val cur = st.level[i]
                st.level[i] = if (target > cur) cur + (target - cur) * 0.6f * dt.coerceAtMost(1.6f) else max(target, cur - 0.022f * dt)
                if (now == 0L) st.level[i] = target
                st.peak[i] = if (st.level[i] >= st.peak[i]) st.level[i] else max(st.level[i], st.peak[i] - 0.006f * dt)
            }
        }
        val gap = size.width / n
        val bw = gap * 0.62f
        val base = size.height * 0.78f
        val radius = CornerRadius(bw / 2)
        for (i in 0 until n) {
            val v = st.level[i].coerceIn(0f, 1f)
            val h = max(bw, v * base * 0.98f)
            val x = i * gap + (gap - bw) / 2
            drawRoundRect(brush, Offset(x, base - h), Size(bw, h), radius)
            // reflection
            drawRoundRect(brush, Offset(x, base + 2f), Size(bw, h * 0.22f), radius, alpha = 0.18f)
            if (!reducedMotion && st.peak[i] > 0.04f) {
                val py = base - max(bw, st.peak[i] * base * 0.98f) - bw * 1.4f
                drawRoundRect(Color.White.copy(alpha = 0.55f), Offset(x, py), Size(bw, bw * 0.7f), radius)
            }
        }
    }
}
