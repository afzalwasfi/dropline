package com.dropline.autodj.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dropline.autodj.ui.theme.DL
import com.dropline.autodj.ui.theme.Jakarta
import com.dropline.autodj.ui.theme.camelotColor
import com.dropline.core.engine.DeckSnapshot
import com.dropline.core.engine.EngineSnapshot
import com.dropline.core.model.Analysis
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private const val SPAN_SEC = 8.0

/**
 * Compact deck: header (deck letter, title, role, tempo, remaining) + a scrolling 3-band waveform with
 * beat grid, section/hook markers, plan markers (MIX / OUT / DROP) and a centred playhead, plus a
 * whole-track overview. Canvas parts redraw every frame from [frames]; the header follows [slow].
 */
@Composable
fun DeckStrip(index: Int, frames: EngineFrames, slow: State<EngineSnapshot?>, modifier: Modifier = Modifier) {
    val deck = slow.value?.decks?.getOrNull(index)
    val accent = DL.deck(index)
    val live = deck?.role == "LIVE" || deck?.role == "MIXING IN"
    val border by animateColorAsState(if (live) accent.copy(alpha = 0.55f) else DL.Line, tween(400), label = "deckBorder")
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.clip(shape).background(DL.Panel).border(1.dp, border, shape).padding(12.dp)
            .semantics { contentDescription = "Deck ${if (index == 0) "A" else "B"}: ${deck?.track?.track?.title ?: "empty"}, ${deck?.role ?: "idle"}" },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(22.dp).clip(CircleShape).background(if (deck?.track != null) accent else DL.Line), contentAlignment = Alignment.Center) {
                Text(if (index == 0) "A" else "B", color = DL.Bg, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.ExtraBold)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    deck?.track?.track?.title?.let(::cleanTitle) ?: "Empty deck", style = MaterialTheme.typography.titleSmall,
                    color = if (deck?.track != null) DL.Text else DL.Faint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val a = deck?.track?.a
                if (a != null) {
                    val pct = (deck.rate - 1) * 100
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("%.1f".format(a.bpm * deck.rate), style = MaterialTheme.typography.bodySmall, color = DL.Text)
                        Text(" BPM", style = MaterialTheme.typography.labelSmall, color = DL.Dim)
                        if (kotlin.math.abs(pct) >= 0.05) Text("  ${if (pct > 0) "+" else ""}${"%.1f".format(pct)}%", style = MaterialTheme.typography.bodySmall, color = DL.Dim)
                        Text("  ${a.key.camelot}", style = MaterialTheme.typography.bodySmall, color = camelotColor(a.key.camelot), fontWeight = FontWeight.ExtraBold)
                        Text("  -${fmtTime(a.duration - deck.position)}", style = MaterialTheme.typography.bodySmall, color = DL.Dim)
                    }
                }
            }
            RoleTag(deck?.role ?: "IDLE", accent)
        }
        Spacer(Modifier.height(10.dp))
        WaveformCanvas(index, frames, Modifier.fillMaxWidth().height(58.dp))
        Spacer(Modifier.height(6.dp))
        OverviewCanvas(index, frames, Modifier.fillMaxWidth().height(14.dp))
    }
}

@Composable
private fun RoleTag(role: String, accent: Color) {
    val filled = role == "LIVE"
    val outlined = role == "CUED" || role == "MIXING IN" || role == "MIXING OUT"
    val fg = when { filled -> DL.Bg; outlined -> accent; else -> DL.Faint }
    Box(
        Modifier.clip(RoundedCornerShape(50))
            .background(if (filled) accent else Color.Transparent)
            .border(1.dp, if (filled) Color.Transparent else if (outlined) accent else DL.Line, RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) { Text(role, style = MaterialTheme.typography.labelSmall, fontSize = 9.sp, color = fg) }
}

private class WaveCache {
    val low = Path(); val mid = Path(); val high = Path()
    val labels = HashMap<String, TextLayoutResult>()
}

@Composable
private fun WaveformCanvas(index: Int, frames: EngineFrames, modifier: Modifier) {
    val measurer = rememberTextMeasurer(16)
    val cache = remember { WaveCache() }
    val labelStyle = remember { TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.ExtraBold, fontSize = 8.sp, letterSpacing = 0.08.sp) }
    val c = remember(index) { Triple(DL.deck(index), DL.deckSoft(index), Color.White) }
    Canvas(modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xFF08080E))) {
        frames.tick.value                                  // redraw every frame
        val snap = frames.snapshot
        val d = snap?.decks?.getOrNull(index)
        val a = d?.track?.a
        if (a == null) {
            drawLine(DL.Line, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx())
            return@Canvas
        }
        fun label(t: String) = cache.labels.getOrPut(t) { measurer.measure(t, labelStyle) }
        drawWave(a, d, snap, c, cache, ::label)
    }
}

private fun DrawScope.drawWave(
    a: Analysis, d: DeckSnapshot, snap: EngineSnapshot, col: Triple<Color, Color, Color>, cache: WaveCache,
    label: (String) -> TextLayoutResult,
) {
    val w = size.width; val h = size.height; val mid = h / 2
    val pos = d.position
    val t0 = pos - SPAN_SEC / 2
    fun x(t: Double) = ((t - t0) / SPAN_SEC * w).toFloat()
    val px = 1.dp.toPx()

    // beat grid
    val beats = a.beats
    var j = lowerBound(beats, t0)
    while (j < beats.size && beats[j] <= t0 + SPAN_SEC) {
        val isBar = ((j - a.downbeatPhase) % 4 + 4) % 4 == 0
        val xx = x(beats[j])
        drawLine(Color.White.copy(alpha = if (isBar) 0.16f else 0.06f), Offset(xx, if (isBar) 0f else h * 0.8f), Offset(xx, h), px)
        j++
    }
    // section starts
    for (s in a.sections) {
        val st = a.barTimes.getOrNull(s.start) ?: continue
        if (st < t0 - 2 || st > t0 + SPAN_SEC) continue
        val hook = s.label == "hook"
        val cc = if (hook) DL.Hook else Color.White.copy(alpha = 0.35f)
        drawRect(cc, Offset(x(st), 0f), Size(1.5f * px, h))
        drawText(label(s.label.uppercase()), color = cc, topLeft = Offset(x(st) + 3 * px, 2 * px))
    }
    // waveform as three mirrored filled paths (low wide, mid, high thin)
    val wave = a.wave; val fps = a.waveFps; val nF = wave.size / 3
    val step = max(1f, 1.5f * px)
    cache.low.reset(); cache.mid.reset(); cache.high.reset()
    val cols = (w / step).toInt() + 1
    // top edges left -> right
    for (pass in 0..1) {
        var i = if (pass == 0) 0 else cols
        while (if (pass == 0) i <= cols else i >= 0) {
            val xx = i * step
            val f = floor((t0 + xx / w * SPAN_SEC) * fps).toInt()
            var lo = 0f; var mi = 0f; var hi = 0f
            if (f in 0 until nF) {
                lo = (wave[f * 3].toInt() and 0xFF) / 255f
                mi = (wave[f * 3 + 1].toInt() and 0xFF) / 255f
                hi = (wave[f * 3 + 2].toInt() and 0xFF) / 255f
            }
            val sgn = if (pass == 0) -1f else 1f
            val yl = mid + sgn * lo * mid * 0.95f
            val ym = mid + sgn * mi * mid * 0.68f
            val yh = mid + sgn * hi * mid * 0.42f
            if (pass == 0 && i == 0) { cache.low.moveTo(xx, yl); cache.mid.moveTo(xx, ym); cache.high.moveTo(xx, yh) }
            else { cache.low.lineTo(xx, yl); cache.mid.lineTo(xx, ym); cache.high.lineTo(xx, yh) }
            i += if (pass == 0) 1 else -1
        }
    }
    cache.low.close(); cache.mid.close(); cache.high.close()
    drawPath(cache.low, col.first)
    drawPath(cache.mid, col.second)
    drawPath(cache.high, col.third.copy(alpha = 0.9f))
    // dim the past half
    drawRect(Color(0xFF08080E).copy(alpha = 0.5f), Offset.Zero, Size(w / 2, h))

    // plan markers
    val plan = snap.plan
    if (plan != null) {
        fun mark(t: Double, text: String, cc: Color) {
            if (t < t0 || t > t0 + SPAN_SEC) return
            drawRect(cc, Offset(x(t) - px, 0f), Size(2 * px, h))
            val l = label(text)
            drawText(l, color = cc, topLeft = Offset(x(t) + 3 * px, h - l.size.height - 2 * px))
        }
        if (plan.outDeck == d.index && plan.exitBar != null && !plan.swapped) {
            if (plan.kind == "blend") a.barTimes.getOrNull(plan.exitBar!! - plan.bars)?.let { mark(it, "MIX", DL.Cyan) }
            a.barTimes.getOrNull(plan.exitBar!!)?.let { mark(it, "OUT", DL.Err) }
        }
        if (plan.inDeck == d.index) a.barTimes.getOrNull(plan.entryBar)?.let { mark(it, "DROP", DL.Ok) }
    }
    // playhead
    drawRect(Color.White, Offset(w / 2 - px, 0f), Size(2 * px, h))
}

@Composable
private fun OverviewCanvas(index: Int, frames: EngineFrames, modifier: Modifier) {
    val accent = DL.deck(index)
    val peaks = remember { arrayOfNulls<Any>(2) }   // [track uid, FloatArray]
    Canvas(modifier.clip(RoundedCornerShape(4.dp))) {
        frames.tick.value
        val d = frames.snapshot?.decks?.getOrNull(index)
        val a = d?.track?.a
        drawRect(Color.White.copy(alpha = 0.04f))
        if (a == null) return@Canvas
        val uid = d.track!!.track.uid
        if (peaks[0] != uid) { peaks[0] = uid; peaks[1] = overviewPeaks(a, 160) }
        val pk = peaks[1] as FloatArray
        val dur = a.duration
        for (s in a.sections) {
            val xs = (a.barTimes.getOrElse(s.start) { 0.0 } / dur * size.width).toFloat()
            val xe = (a.barTimes.getOrElse(s.end) { dur } / dur * size.width).toFloat()
            if (s.label == "hook") drawRect(DL.Hook.copy(alpha = 0.16f), Offset(xs, 0f), Size(xe - xs, size.height))
        }
        val bw = size.width / pk.size
        val prog = (d.position / dur).toFloat()
        for (i in pk.indices) {
            val hh = pk[i] * size.height * 0.48f
            val past = (i + 0.5f) / pk.size < prog
            drawRect(if (past) accent.copy(alpha = 0.35f) else accent.copy(alpha = 0.9f), Offset(i * bw, size.height / 2 - hh), Size(max(1f, bw * 0.7f), hh * 2))
        }
        drawRect(Color.White, Offset(prog * size.width - 1f, 0f), Size(2f, size.height))
    }
}

private fun overviewPeaks(a: Analysis, n: Int): FloatArray {
    val nF = a.wave.size / 3
    val out = FloatArray(n)
    for (i in 0 until n) {
        val f0 = i * nF / n; val f1 = min(nF, (i + 1) * nF / n)
        var m = 0
        var f = f0
        while (f < f1) { m = max(m, max(a.wave[f * 3].toInt() and 0xFF, a.wave[f * 3 + 1].toInt() and 0xFF)); f += 2 }
        out[i] = m / 255f
    }
    return out
}

private fun lowerBound(arr: DoubleArray, v: Double): Int {
    var lo = 0; var hi = arr.size
    while (lo < hi) { val m = (lo + hi) ushr 1; if (arr[m] < v) lo = m + 1 else hi = m }
    return lo
}
