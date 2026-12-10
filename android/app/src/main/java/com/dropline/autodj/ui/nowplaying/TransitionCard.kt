package com.dropline.autodj.ui.nowplaying

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dropline.autodj.state.QueueItem
import com.dropline.autodj.state.TransitionUi
import com.dropline.autodj.state.TransitionUi.Phase
import com.dropline.autodj.ui.components.Artwork
import com.dropline.autodj.ui.components.GradientProgress
import com.dropline.autodj.ui.components.KeyChip
import com.dropline.autodj.ui.components.cleanTitle
import com.dropline.autodj.ui.components.fmtTime
import com.dropline.autodj.ui.theme.DL

/** The "next mix" card: what the DJ is about to do, where it is, and a way to re-roll it. */
@Composable
fun TransitionCard(
    transition: TransitionUi?,
    upNext: QueueItem?,
    idleText: String,
    onPickAnother: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(20.dp)
    val active = transition?.phase == Phase.BLENDING
    val border by animateColorAsState(if (active) DL.Violet.copy(alpha = 0.7f) else DL.Line, tween(500), label = "tcBorder")
    Column(
        modifier.fillMaxWidth().clip(shape)
            .background(Brush.verticalGradient(listOf(DL.PanelHi, DL.Panel)))
            .border(1.dp, border, shape)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("THE MIX", style = MaterialTheme.typography.labelSmall, color = DL.Dim, modifier = Modifier.weight(1f))
            PhaseSteps(transition?.phase)
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                AnimatedContent(transition?.label ?: "Planning the next mix…", transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(200)) }, label = "tcLabel") { l ->
                    Text(l, style = MaterialTheme.typography.titleMedium, color = DL.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(4.dp))
                Text(transition?.detail ?: idleText, style = MaterialTheme.typography.bodySmall, color = DL.Dim, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val secs = transition?.secondsToStart
            if (transition?.phase == Phase.WAITING && secs != null) {
                Spacer(Modifier.width(12.dp))
                Column(horizontalAlignment = Alignment.End) {
                    Text(fmtTime(secs), style = MaterialTheme.typography.headlineSmall, color = DL.Text)
                    Text("TO MIX", style = MaterialTheme.typography.labelSmall, fontSize = 9.sp, color = DL.Dim)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        val p by animateFloatAsState(transition?.progress ?: 0f, tween(300), label = "tcProg")
        GradientProgress(p, height = 5.dp)
        if (upNext != null) {
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Artwork(upNext.thumbnailUrl, upNext.title, Modifier.size(40.dp), corner = 8.dp, iconSize = 16.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("UP NEXT", style = MaterialTheme.typography.labelSmall, fontSize = 9.sp, color = DL.Cyan)
                    Text(cleanTitle(upNext.title), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                KeyChip(upNext.camelot)
                Spacer(Modifier.width(4.dp))
                TextButton(onClick = onPickAnother, enabled = transition == null || transition.phase == Phase.WAITING, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Another")
                }
            }
        }
    }
}

@Composable
private fun PhaseSteps(phase: Phase?) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        val order = Phase.entries
        order.forEachIndexed { i, ph ->
            val idx = phase?.ordinal ?: -1
            val state = when { i < idx -> 0; i == idx -> 1; else -> 2 }   // done, current, todo
            val bg by animateColorAsState(
                when (state) { 1 -> phaseColor(ph); 0 -> phaseColor(ph).copy(alpha = 0.16f); else -> Color.Transparent }, tween(400), label = "ph$i",
            )
            val fg = when (state) { 1 -> DL.Bg; 0 -> phaseColor(ph); else -> DL.Faint }
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(bg)
                    .border(1.dp, if (state == 2) DL.Line else Color.Transparent, RoundedCornerShape(50))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state == 0) { Icon(Icons.Rounded.Check, null, tint = fg, modifier = Modifier.size(10.dp)); Spacer(Modifier.width(3.dp)) }
                Text(ph.name, style = MaterialTheme.typography.labelSmall, fontSize = 8.5.sp, color = fg)
            }
            if (i < order.size - 1) Box(Modifier.width(6.dp).height(1.dp).background(DL.Line))
        }
    }
}

private fun phaseColor(p: Phase) = when (p) { Phase.WAITING -> DL.Warn; Phase.BLENDING -> DL.Violet; Phase.SWAPPED -> DL.Ok }
