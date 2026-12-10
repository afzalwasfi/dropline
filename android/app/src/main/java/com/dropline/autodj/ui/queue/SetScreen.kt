package com.dropline.autodj.ui.queue

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dropline.autodj.state.AppState
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.QueueItem
import com.dropline.autodj.ui.components.Artwork
import com.dropline.autodj.ui.components.EnergyBar
import com.dropline.autodj.ui.components.EqualizerIcon
import com.dropline.autodj.ui.components.KeyChip
import com.dropline.autodj.ui.components.StatusChip
import com.dropline.autodj.ui.components.cleanTitle
import com.dropline.autodj.ui.components.fmtTime
import com.dropline.autodj.ui.components.rememberHaptic
import com.dropline.autodj.ui.nowplaying.PrimaryPill
import com.dropline.autodj.ui.theme.DL

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SetScreen(
    state: AppState,
    onRemove: (Long) -> Unit,
    onTogglePin: (Long) -> Unit,
    onClearPlayed: () -> Unit,
    onAddMusic: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val q = state.queue
    Column(modifier.fillMaxSize().background(DL.Bg)) {
        SetHeader(state, onClearPlayed)
        if (q.isEmpty()) {
            EmptySet(onAddMusic, Modifier.weight(1f).padding(bottom = contentPadding.calculateBottomPadding()))
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = contentPadding.calculateBottomPadding() + 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(q, key = { it.uid }) { item ->
                    SwipeRow(item, onRemove, onTogglePin, Modifier.animateItemPlacement())
                }
            }
        }
    }
}

@Composable
private fun SetHeader(state: AppState, onClearPlayed: () -> Unit) {
    val q = state.queue
    val ready = q.count { it.status == ItemStatus.READY || it.status == ItemStatus.NEXT }
    val working = q.count { it.status in setOf(ItemStatus.RESOLVING, ItemStatus.QUEUED, ItemStatus.DOWNLOADING, ItemStatus.DECODING, ItemStatus.ANALYZING) }
    val played = q.count { it.status == ItemStatus.PLAYED || it.status == ItemStatus.ERROR }
    val total = q.sumOf { it.durationSec ?: 0.0 }
    Column(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 8.dp, top = 16.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Your set", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.weight(1f))
            if (played > 0) {
                TextButton(onClick = onClearPlayed, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Clear played")
                }
            }
        }
        Text(
            buildString {
                append("${q.size} song${if (q.size == 1) "" else "s"}")
                if (ready > 0) append(" · $ready ready")
                if (working > 0) append(" · $working preparing")
                if (total > 0) append(" · ${(total / 60).toInt()} min")
            },
            style = MaterialTheme.typography.bodyMedium, color = DL.Dim,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(item: QueueItem, onRemove: (Long) -> Unit, onTogglePin: (Long) -> Unit, modifier: Modifier) {
    val haptic = rememberHaptic()
    val canRemove = item.status != ItemStatus.PLAYING
    val current by rememberUpdatedState(item)          // the state below keeps its first lambda
    val st = rememberSwipeToDismissBoxState(confirmValueChange = {
        if (it != SwipeToDismissBoxValue.Settled && current.status != ItemStatus.PLAYING) { haptic(true); onRemove(current.uid); true } else false
    }, positionalThreshold = { it * 0.4f })
    // The controller may refuse (track still on a deck): if the row is still here, slide it back.
    LaunchedEffect(st.currentValue) {
        if (st.currentValue != SwipeToDismissBoxValue.Settled) { delay(700); st.reset() }
    }
    SwipeToDismissBox(
        state = st,
        enableDismissFromStartToEnd = canRemove,
        enableDismissFromEndToStart = canRemove,
        modifier = modifier,
        backgroundContent = {
            val active = st.targetValue != SwipeToDismissBoxValue.Settled
            val bg by animateColorAsState(if (active) DL.Err.copy(alpha = 0.9f) else DL.Err.copy(alpha = 0.25f), label = "swipeBg")
            Row(
                Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).background(bg).padding(horizontal = 22.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (st.dismissDirection == SwipeToDismissBoxValue.StartToEnd) Arrangement.Start else Arrangement.End,
            ) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = Color.White)
                Spacer(Modifier.width(8.dp))
                Text("Remove", style = MaterialTheme.typography.labelLarge, color = Color.White)
            }
        },
    ) {
        QueueRow(item, onTogglePin, onRemove)
    }
}

@Composable
fun QueueRow(item: QueueItem, onTogglePin: (Long) -> Unit, onRemove: (Long) -> Unit) {
    val playing = item.status == ItemStatus.PLAYING
    val next = item.status == ItemStatus.NEXT
    val played = item.status == ItemStatus.PLAYED
    val err = item.status == ItemStatus.ERROR
    val shape = RoundedCornerShape(16.dp)
    val borderColor = when { playing -> DL.Ok.copy(alpha = 0.55f); next -> DL.Cyan.copy(alpha = 0.5f); else -> Color.Transparent }
    val bg = when {
        playing -> Brush.horizontalGradient(listOf(DL.Ok.copy(alpha = 0.12f), DL.Panel))
        next -> Brush.horizontalGradient(listOf(DL.Cyan.copy(alpha = 0.10f), DL.Panel))
        else -> Brush.horizontalGradient(listOf(DL.Panel, DL.Panel))
    }
    Row(
        Modifier.fillMaxWidth().clip(shape).background(DL.Bg).background(bg).border(1.dp, borderColor, shape)
            .padding(start = 10.dp, top = 10.dp, bottom = 10.dp, end = 2.dp)
            .semantics(mergeDescendants = true) {
                customActions = listOf(
                    CustomAccessibilityAction(if (item.pinned) "Unpin" else "Play next") { onTogglePin(item.uid); true },
                    CustomAccessibilityAction("Remove from set") { onRemove(item.uid); true },
                )
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp).alpha(if (played) 0.45f else 1f), contentAlignment = Alignment.Center) {
            Artwork(item.thumbnailUrl, item.title, Modifier.size(52.dp), corner = 10.dp, iconSize = 18.dp)
            if (playing) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                    EqualizerIcon(size = 20.dp)
                }
            }
            if (item.status == ItemStatus.DOWNLOADING || item.status == ItemStatus.ANALYZING || item.status == ItemStatus.RESOLVING || item.status == ItemStatus.DECODING) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    val p = item.progress
                    if (p != null) CircularProgressIndicator(progress = { p }, color = DL.Warn, trackColor = Color.White.copy(alpha = 0.15f), strokeWidth = 3.dp, modifier = Modifier.size(26.dp))
                    else CircularProgressIndicator(color = if (item.status == ItemStatus.ANALYZING) DL.Violet else DL.Warn, strokeWidth = 3.dp, modifier = Modifier.size(26.dp))
                }
            }
            if (err) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = DL.Err)
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).alpha(if (played) 0.55f else 1f)) {
            Text(cleanTitle(item.title), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (err) DL.Dim else DL.Text)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusChip(item.status, item.progress)
                if (item.bpm != null) Text("${item.bpm.toInt()} BPM", style = MaterialTheme.typography.bodySmall, color = DL.Dim, maxLines = 1)
                KeyChip(item.camelot)
                EnergyBar(item.energy, width = 22.dp)
                if (item.matchPct != null) Text("${item.matchPct}%", style = MaterialTheme.typography.bodySmall, color = matchColor(item.matchPct), maxLines = 1)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                if (err) item.error ?: "Couldn’t load this one" else item.artist,
                style = MaterialTheme.typography.bodySmall, color = if (err) DL.Err else DL.Dim, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            IconToggleButton(checked = item.pinned, onCheckedChange = { onTogglePin(item.uid) }, enabled = !playing && !err, modifier = Modifier.size(48.dp)) {
                Icon(
                    if (item.pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                    contentDescription = if (item.pinned) "Pinned to play next. Unpin" else "Play next",
                    tint = when { item.pinned -> DL.Cyan; playing || err -> DL.Line; else -> DL.Dim },
                    modifier = Modifier.size(20.dp),
                )
            }
            if (item.durationSec != null) Text(fmtTime(item.durationSec), style = MaterialTheme.typography.bodySmall, color = DL.Faint, modifier = Modifier.padding(end = 12.dp))
        }
    }
}

private fun matchColor(p: Int) = when { p >= 75 -> DL.Ok; p >= 50 -> DL.Warn; else -> DL.Dim }

@Composable
private fun EmptySet(onAddMusic: () -> Unit, modifier: Modifier) {
    Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(Modifier.size(96.dp).clip(CircleShape).background(DL.Panel).border(1.dp, DL.Line, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = null, tint = DL.Violet, modifier = Modifier.size(44.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text("No songs yet", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        Text(
            "Add YouTube links, playlists, song names or audio files. DropLine works out the BPM, key and hooks, then orders the set for you.",
            style = MaterialTheme.typography.bodyMedium, color = DL.Dim, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        PrimaryPill("Add music", Icons.Rounded.Add, onAddMusic)
    }
}

