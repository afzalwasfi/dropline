package com.dropline.autodj.ui.shell

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dropline.autodj.state.QueueItem
import com.dropline.autodj.state.TransitionUi
import com.dropline.autodj.ui.components.Artwork
import com.dropline.autodj.ui.components.cleanTitle
import com.dropline.autodj.ui.components.rememberArtworkColor
import com.dropline.autodj.ui.components.rememberHaptic
import com.dropline.autodj.ui.theme.DL
import com.dropline.autodj.ui.theme.camelotColor
import com.dropline.core.engine.EngineSnapshot

/** Spotify-style mini player shown above the bottom navigation on every tab except Now Playing. */
@Composable
fun MiniPlayer(
    np: QueueItem,
    running: Boolean,
    transition: TransitionUi?,
    slow: State<EngineSnapshot?>,
    onOpen: () -> Unit,
    onPlayPause: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = rememberHaptic()
    val art by rememberArtworkColor(np.thumbnailUrl, np.title)
    val bg by animateColorAsState(lerp(art, DL.Bg, 0.74f), tween(700), label = "miniBg")
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(shape).background(bg)
            .clickable(role = Role.Button, onClickLabel = "Open Now Playing", onClick = onOpen),
    ) {
        Row(Modifier.height(60.dp).padding(start = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Artwork(np.thumbnailUrl, np.title, Modifier.size(44.dp), corner = 8.dp, iconSize = 16.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                AnimatedContent(np.uid, transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(200)) }, label = "miniTitle") { _ ->
                    Text(cleanTitle(np.title), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val bpm = slow.value?.masterBpm
                    if (transition?.phase == TransitionUi.Phase.BLENDING) {
                        Text("MIXING · ", style = MaterialTheme.typography.labelSmall, color = DL.Violet)
                    }
                    Text(if (bpm != null) "%.1f BPM".format(bpm) else np.artist, style = MaterialTheme.typography.bodySmall, color = DL.Text.copy(alpha = 0.72f), maxLines = 1)
                    if (np.camelot != null) {
                        Text("  ${np.camelot}", style = MaterialTheme.typography.bodySmall, color = camelotColor(np.camelot), fontWeight = FontWeight.ExtraBold)
                    }
                }
            }
            IconButton(onClick = { haptic(true); onPlayPause() }, modifier = Modifier.size(48.dp)) {
                Icon(if (running) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = if (running) "Pause" else "Play", tint = DL.Text, modifier = Modifier.size(30.dp))
            }
            IconButton(onClick = { haptic(false); onSkip() }, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.SkipNext, contentDescription = "Skip", tint = DL.Text, modifier = Modifier.size(28.dp))
            }
        }
        MiniProgress(slow)
    }
}

@Composable
private fun MiniProgress(slow: State<EngineSnapshot?>) {
    val s = slow.value
    val live = s?.decks?.firstOrNull { it.role == "LIVE" }
    val dur = live?.track?.a?.duration ?: 0.0
    val p by animateFloatAsState(if (dur > 0) (live!!.position / dur).toFloat() else 0f, tween(260), label = "miniP")
    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(2.dp).clip(RoundedCornerShape(1.dp)).background(Color.White.copy(alpha = 0.18f))) {
        Box(Modifier.fillMaxWidth(p.coerceIn(0f, 1f)).height(2.dp).background(Color.White))
    }
}

