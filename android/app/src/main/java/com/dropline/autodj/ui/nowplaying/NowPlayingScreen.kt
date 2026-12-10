package com.dropline.autodj.ui.nowplaying

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.dropline.autodj.state.AppState
import com.dropline.autodj.state.DropLineController
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.QueueItem
import com.dropline.autodj.ui.components.Artwork
import com.dropline.autodj.ui.components.DeckStrip
import com.dropline.autodj.ui.components.EngineFrames
import com.dropline.autodj.ui.components.EqualizerIcon
import com.dropline.autodj.ui.components.EnergyBar
import com.dropline.autodj.ui.components.KeyChip
import com.dropline.autodj.ui.components.PulseDot
import com.dropline.autodj.ui.components.SectionHeader
import com.dropline.autodj.ui.components.SpectrumVisualizer
import com.dropline.autodj.ui.components.ValuePill
import com.dropline.autodj.ui.components.cleanTitle
import com.dropline.autodj.ui.components.fmtTime
import com.dropline.autodj.ui.components.rememberArtworkColor
import com.dropline.autodj.ui.components.rememberHaptic
import com.dropline.autodj.ui.theme.DL
import com.dropline.core.engine.EngineSnapshot

@Composable
fun NowPlayingScreen(
    state: AppState,
    controller: DropLineController,
    frames: EngineFrames,
    slow: State<EngineSnapshot?>,
    onPlayPause: () -> Unit,
    onSkip: () -> Unit,
    onMixNow: () -> Unit,
    onOpenParty: () -> Unit,
    onAddMusic: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    scroll: ScrollState = rememberScrollState(),
) {
    val np = state.nowPlaying
    val seed = np?.title ?: "DropLine"
    val art by rememberArtworkColor(np?.thumbnailUrl, seed)
    val ambient by animateColorAsState(if (np == null) DL.Violet else art, tween(900), label = "ambient")
    Box(modifier.fillMaxSize().background(DL.Bg)) {
        AmbientBackdrop(np?.thumbnailUrl, ambient)
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll)
                .padding(bottom = contentPadding.calculateBottomPadding()),
        ) {
            TopBar(state, onOpenParty)
            if (state.engine == null || np == null) {
                IdleHero(state, onPlayPause, onAddMusic)
            } else {
                PlayingHeader(np, slow, ambient)
                Spacer(Modifier.height(18.dp))
                Transport(state.engine.running, onPlayPause, onSkip, onMixNow)
                VolumeRow(controller, state.volume)
                Spacer(Modifier.height(8.dp))
                TransitionCard(state.transition, state.upNext, state.mixDetail ?: state.statusText, controller::pickAnotherNext, Modifier.padding(horizontal = 20.dp))
                Spacer(Modifier.height(20.dp))
                Column(Modifier.padding(horizontal = 20.dp)) {
                    SectionHeader("Live mix") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PulseDot(DL.Ok, live = state.engine.running)
                            Spacer(Modifier.width(6.dp))
                            Text(if (state.engine.running) "ON AIR" else "PAUSED", style = MaterialTheme.typography.labelSmall, color = if (state.engine.running) DL.Ok else DL.Dim)
                        }
                    }
                    SpectrumVisualizer(frames, Modifier.fillMaxWidth().height(92.dp))
                    Spacer(Modifier.height(12.dp))
                    DeckStrip(0, frames, slow, Modifier.fillMaxWidth())
                    Spacer(Modifier.height(10.dp))
                    DeckStrip(1, frames, slow, Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(16.dp))
                PartyEntry(state, onOpenParty, Modifier.padding(horizontal = 20.dp))
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun AmbientBackdrop(url: String?, color: Color) {
    Box(Modifier.fillMaxWidth().aspectRatio(0.8f)) {
        if (url != null && Build.VERSION.SDK_INT >= 31 && !LocalInspectionMode.current) {
            AsyncImage(
                model = url, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0.55f }.blur(70.dp),
            )
        }
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.radialGradient(listOf(color.copy(alpha = 0.55f), color.copy(alpha = 0.18f), Color.Transparent), Offset(size.width * 0.5f, size.height * 0.28f), size.width * 0.95f))
            drawRect(Brush.radialGradient(listOf(DL.Cyan.copy(alpha = 0.10f), Color.Transparent), Offset(size.width, 0f), size.width * 0.7f))
            drawRect(Brush.verticalGradient(0f to Color.Transparent, 0.55f to DL.Bg.copy(alpha = 0.55f), 1f to DL.Bg))
        }
    }
}

@Composable
private fun TopBar(state: AppState, onOpenParty: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 8.dp, top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Wordmark()
        Spacer(Modifier.weight(1f))
        val party = state.party
        val live = party.hosting && party.code != null
        IconButton(onClick = onOpenParty, modifier = Modifier.size(48.dp)) {
            BadgedBox(badge = {
                if (live) Badge(containerColor = DL.Pink, contentColor = DL.Text) { Text("${party.listeners}") }
                else if (party.joining) Badge(containerColor = DL.Cyan)
            }) {
                Icon(Icons.Rounded.Groups, contentDescription = if (live) "Listen Together: live, ${party.listeners} listening" else "Listen Together", tint = if (live) DL.Pink else DL.Text)
            }
        }
    }
}

@Composable
fun Wordmark(modifier: Modifier = Modifier) {
    Row(modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(12.dp).shadow(8.dp, CircleShape, ambientColor = DL.Pink, spotColor = DL.Pink)
                .clip(CircleShape).background(Brush.sweepGradient(listOf(DL.Pink, DL.Violet, DL.Cyan, DL.Pink)))
        )
        Spacer(Modifier.width(8.dp))
        Text("DROP", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.5.sp, color = DL.Text)
        Text(
            "LINE", fontWeight = FontWeight.ExtraBold, letterSpacing = 2.5.sp,
            style = MaterialTheme.typography.titleMedium.copy(brush = Brush.horizontalGradient(listOf(DL.Pink, DL.Cyan))),
        )
    }
}

@Composable
private fun PlayingHeader(np: QueueItem, slow: State<EngineSnapshot?>, ambient: Color) {
    // Size the artwork so title, chips, timeline and transport stay above the fold (like Spotify).
    val cfg = LocalConfiguration.current
    val artSize = minOf(cfg.screenWidthDp - 48, cfg.screenHeightDp - 470).coerceAtLeast(150).dp
    Column(Modifier.padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(10.dp))
        AnimatedContent(
            targetState = np,
            contentKey = { it.uid },
            transitionSpec = { (fadeIn(tween(450)) + scaleIn(tween(450), initialScale = 0.94f)) togetherWith fadeOut(tween(250)) },
            label = "art",
        ) { item ->
            Artwork(
                item.thumbnailUrl, item.title,
                Modifier.fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).size(artSize)
                    .shadow(32.dp, RoundedCornerShape(18.dp), ambientColor = ambient, spotColor = ambient),
                corner = 18.dp, iconSize = 64.dp,
            )
        }
        Spacer(Modifier.height(22.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                AnimatedContent(np.title, transitionSpec = { fadeIn(tween(350)) togetherWith fadeOut(tween(200)) }, label = "title") { t ->
                    Text(cleanTitle(t), style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(np.artist, style = MaterialTheme.typography.bodyLarge, color = DL.Dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            EqualizerIcon(size = 20.dp, playing = slow.value?.running == true)
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            LiveBpm(slow)
            KeyChip(np.camelot, np.keyName, large = true)
            if (np.energy != null) {
                Row(
                    Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.08f)).padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("ENERGY", style = MaterialTheme.typography.labelSmall, fontSize = 9.sp, color = DL.Dim)
                    Spacer(Modifier.width(6.dp))
                    EnergyBar(np.energy, width = 34.dp)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        TrackTimeline(slow)
    }
}

@Composable
private fun LiveBpm(slow: State<EngineSnapshot?>) {
    val bpm = slow.value?.masterBpm
    ValuePill(if (bpm != null) "%.1f".format(bpm) else "--", "BPM", Modifier.semantics { contentDescription = "Live tempo ${bpm?.let { "%.0f".format(it) } ?: "unknown"} BPM" })
}

/** Spotify-style (read-only) position line of the live deck. */
@Composable
private fun TrackTimeline(slow: State<EngineSnapshot?>) {
    val snap = slow.value
    val live = snap?.decks?.firstOrNull { it.role == "LIVE" } ?: snap?.decks?.firstOrNull { it.track?.track?.uid == snap.current?.track?.uid }
    val dur = live?.track?.a?.duration ?: 0.0
    val pos = live?.position ?: 0.0
    val p by animateFloatAsState(if (dur > 0) (pos / dur).toFloat() else 0f, tween(260), label = "pos")
    Column {
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.15f))) {
            Box(Modifier.fillMaxWidth(p.coerceIn(0f, 1f)).height(4.dp).background(Color.White.copy(alpha = 0.9f)))
        }
        Spacer(Modifier.height(6.dp))
        Row {
            Text(fmtTime(pos), style = MaterialTheme.typography.bodySmall, color = DL.Dim)
            Spacer(Modifier.weight(1f))
            Text("-" + fmtTime(dur - pos), style = MaterialTheme.typography.bodySmall, color = DL.Dim)
        }
    }
}

@Composable
private fun Transport(running: Boolean, onPlayPause: () -> Unit, onSkip: () -> Unit, onMixNow: () -> Unit) {
    val haptic = rememberHaptic()
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        SideButton(Icons.Rounded.SwapHoriz, "Mix now", "Mix into the next track now") { haptic(false); onMixNow() }
        BigPlayButton(running, 76.dp) { haptic(true); onPlayPause() }
        SideButton(Icons.Rounded.SkipNext, "Skip", "Skip to the next track") { haptic(false); onSkip() }
    }
}

@Composable
private fun SideButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, description: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.9f else 1f, spring(0.5f, 800f), label = "sb")
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(min = 72.dp)) {
        Box(
            Modifier.size(56.dp).scale(s).clip(CircleShape).background(Color.White.copy(alpha = 0.08f))
                .border(1.dp, Color.White.copy(alpha = 0.1f), CircleShape)
                .clickable(interactionSource = src, indication = androidx.compose.material.ripple.rememberRipple(bounded = true), role = Role.Button, onClickLabel = description, onClick = onClick)
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) { Icon(icon, contentDescription = null, tint = DL.Text, modifier = Modifier.size(28.dp)) }
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = DL.Dim)
    }
}

@Composable
fun BigPlayButton(running: Boolean, size: Dp, label: String? = null, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.92f else 1f, spring(0.45f, 700f), label = "pp")
    Box(
        Modifier.size(size).scale(s)
            .shadow(24.dp, CircleShape, ambientColor = DL.Pink, spotColor = DL.Pink)
            .clip(CircleShape).background(Brush.linearGradient(listOf(DL.Pink, DL.Violet)))
            .clickable(interactionSource = src, indication = androidx.compose.material.ripple.rememberRipple(color = Color.White), role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label ?: if (running) "Pause" else "Play"; stateDescription = if (running) "Playing" else "Paused" },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(running, transitionSpec = { (fadeIn(tween(160)) + scaleIn(tween(160), 0.7f)) togetherWith fadeOut(tween(120)) }, label = "ppi") { r ->
            Icon(if (r) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 0.5f))
        }
    }
}

@Composable
private fun VolumeRow(controller: DropLineController, saved: Float) {
    var vol by rememberSaveable { mutableFloatStateOf(saved) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Rounded.VolumeDown, contentDescription = null, tint = DL.Dim, modifier = Modifier.size(20.dp))
        Slider(
            value = vol, onValueChange = { vol = it; controller.setVolume(it) },
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "Volume" },
            colors = SliderDefaults.colors(thumbColor = DL.Text, activeTrackColor = DL.Text, inactiveTrackColor = Color.White.copy(alpha = 0.15f)),
        )
        Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, tint = DL.Dim, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun PartyEntry(state: AppState, onOpenParty: () -> Unit, modifier: Modifier = Modifier) {
    val p = state.party
    val live = p.hosting && p.code != null
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier.fillMaxWidth().clip(shape)
            .background(Brush.horizontalGradient(listOf(DL.Pink.copy(alpha = 0.16f), DL.Violet.copy(alpha = 0.10f), DL.Cyan.copy(alpha = 0.12f))))
            .border(1.dp, if (live) DL.Pink.copy(alpha = 0.6f) else DL.Line, shape)
            .clickable(role = Role.Button, onClick = onOpenParty)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(DL.Pink.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Groups, contentDescription = null, tint = DL.Pink)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(if (live) "Listen Together · LIVE" else if (p.joining) "Listening along" else "Listen Together", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    live -> "Code ${p.code} · ${p.listeners} listening"
                    p.joining -> p.status ?: "Connected"
                    else -> "Friends hear this mix live with a 6-character code"
                },
                style = MaterialTheme.typography.bodySmall, color = DL.Dim,
            )
        }
    }
}

@Composable
private fun IdleHero(state: AppState, onStart: () -> Unit, onAddMusic: () -> Unit) {
    val ready = state.queue.count { it.status == ItemStatus.READY || it.status == ItemStatus.NEXT }
    val empty = state.queue.isEmpty()
    val first = state.queue.firstOrNull { it.status == ItemStatus.READY }
    Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(36.dp))
        Box(contentAlignment = Alignment.Center) {
            // stacked "record sleeves" of the first songs in the set
            val stack = state.queue.take(3).reversed()
            if (stack.isEmpty()) {
                Artwork(null, "DropLine", Modifier.size(220.dp).shadow(32.dp, RoundedCornerShape(24.dp), ambientColor = DL.Violet, spotColor = DL.Violet), corner = 24.dp, iconSize = 72.dp)
            } else {
                stack.forEachIndexed { i, it ->
                    val k = stack.size - 1 - i
                    Artwork(
                        it.thumbnailUrl, it.title,
                        Modifier.size(220.dp - (k * 22).dp).graphicsLayer { translationY = -k * 26f * density; rotationZ = k * -4f; alpha = 1f - k * 0.25f }
                            .shadow(24.dp, RoundedCornerShape(22.dp), ambientColor = DL.Pink, spotColor = DL.Pink),
                        corner = 22.dp, iconSize = 56.dp,
                    )
                }
            }
        }
        Spacer(Modifier.height(36.dp))
        Text(
            when { empty -> "Your set is empty"; state.engine?.running == true -> "Warming up"; state.engine != null -> "Paused"; else -> "Ready to drop" },
            style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (empty) "Paste YouTube links, playlists or song names — or pick audio files. DropLine finds the hooks and mixes them like a club DJ."
            else state.statusText,
            style = MaterialTheme.typography.bodyMedium, color = DL.Dim, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(28.dp))
        if (empty) {
            PrimaryPill("Add music", Icons.Rounded.Add, onAddMusic)
        } else if (state.engine != null) {
            // engine exists but nothing is on air (loading the first track, waiting for analysis, set ended)
            BigPlayButton(state.engine.running, 84.dp, label = if (state.engine.running) "Pause" else "Resume", onClick = onStart)
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.engine.running && ready > 0) {
                    CircularProgressIndicator(color = DL.Pink, trackColor = DL.Line, strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (state.engine.running) "Loading the decks…" else "Paused", style = MaterialTheme.typography.labelLarge, color = DL.Text)
            }
        } else {
            BigPlayButton(false, 84.dp, label = "Start the mix", onClick = onStart)
            Spacer(Modifier.height(12.dp))
            Text(if (ready > 0) "Start the mix" else "Waiting for the first track…", style = MaterialTheme.typography.labelLarge, color = DL.Text)
            if (first != null) {
                Spacer(Modifier.height(4.dp))
                Text("First up: ${cleanTitle(first.title)}", style = MaterialTheme.typography.bodySmall, color = DL.Dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
fun PrimaryPill(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector?, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val haptic = rememberHaptic()
    Row(
        modifier.height(52.dp).clip(RoundedCornerShape(50))
            .background(if (enabled) Brush.horizontalGradient(listOf(DL.Pink, DL.Violet)) else Brush.horizontalGradient(listOf(DL.Line, DL.Line)))
            .clickable(enabled = enabled, role = Role.Button) { haptic(false); onClick() }
            .padding(horizontal = 26.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) { Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (enabled) Color.White else DL.Dim)
    }
}
