package com.dropline.autodj.ui.vibe

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Casino
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Nightlife
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dropline.autodj.state.AppState
import com.dropline.autodj.state.LogLine
import com.dropline.autodj.ui.components.SectionHeader
import com.dropline.autodj.ui.components.rememberHaptic
import com.dropline.autodj.ui.theme.DL
import com.dropline.core.engine.CustomVibe
import com.dropline.core.engine.Style
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

fun styleIcon(s: Style): ImageVector = when (s) {
    Style.HOOKS -> Icons.Rounded.LocalFireDepartment
    Style.ENERGY -> Icons.Rounded.Bolt
    Style.CLUB -> Icons.Rounded.Nightlife
    Style.FULL -> Icons.Rounded.Album
    Style.AUTO -> Icons.Rounded.Casino
    Style.CUSTOM -> Icons.Rounded.Tune
}

private fun styleAccent(s: Style): Color = when (s) {
    Style.HOOKS -> DL.Pink
    Style.ENERGY -> DL.Warn
    Style.CLUB -> DL.Violet
    Style.FULL -> DL.Cyan
    Style.AUTO -> DL.Ok
    Style.CUSTOM -> DL.PinkSoft
}

/** How long the Custom panel takes to open. */
private const val OPEN_MS = 220

@Composable
fun VibeScreen(
    state: AppState,
    onStyle: (Style) -> Unit,
    onOption: (smart: Boolean?, harmonic: Boolean?, fx: Boolean?, replay: Boolean?, shuffle: Boolean?) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    versionName: String = "",
    onCustom: (CustomVibe) -> Unit = {},
) {
    val haptic = rememberHaptic()
    val scroll = rememberScrollState()
    var customTop by remember { mutableStateOf(0) }           // where the Custom card is on the page, in px
    var showCustom by remember { mutableStateOf(false) }      // Custom was just tapped: its panel opens below the fold, so bring it up
    val gap = with(LocalDensity.current) { 56.dp.roundToPx() }
    LaunchedEffect(showCustom) {
        if (!showCustom) return@LaunchedEffect
        delay(OPEN_MS.toLong())                                // the page is only long enough to scroll once the panel is open
        scroll.animateScrollTo((customTop - gap).coerceAtLeast(0), tween(280))
        showCustom = false
    }
    Column(
        modifier.fillMaxSize().background(DL.Bg).verticalScroll(scroll)
            .padding(bottom = contentPadding.calculateBottomPadding()),
    ) {
        Column(Modifier.statusBarsPadding().padding(start = 20.dp, end = 20.dp, top = 16.dp)) {
            Text("Vibe", style = MaterialTheme.typography.headlineLarge)
            Spacer(Modifier.height(2.dp))
            Text("How DropLine mixes your set", style = MaterialTheme.typography.bodyMedium, color = DL.Dim)
            Spacer(Modifier.height(18.dp))
            SectionHeader("Set style")
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (s in Style.entries) {
                    val on = state.settings.style == s
                    StyleCard(s, selected = on, desc = if (on && s == Style.CUSTOM) customSummary(state.settings.custom ?: CustomVibe(), state.settings.fx) else s.desc,
                        modifier = if (s == Style.CUSTOM) Modifier.onGloballyPositioned { customTop = it.positionInRoot().y.toInt() + scroll.value } else Modifier,
                    ) { haptic(false); if (s == Style.CUSTOM && !on) showCustom = true; onStyle(s) }
                }
            }
            AnimatedVisibility(
                visible = state.settings.style == Style.CUSTOM,
                enter = expandVertically(tween(OPEN_MS)) + fadeIn(tween(OPEN_MS)), exit = shrinkVertically(tween(160)) + fadeOut(tween(120)),
            ) {
                Column {
                    Spacer(Modifier.height(10.dp))
                    CustomPanel(state.settings.custom ?: CustomVibe(), state.settings.fx, onCustom)
                }
            }
            Spacer(Modifier.height(24.dp))
            SectionHeader("Mixing")
            Column(Modifier.clip(RoundedCornerShape(20.dp)).background(DL.Panel).border(1.dp, DL.Line, RoundedCornerShape(20.dp))) {
                ToggleRow(Icons.Rounded.AutoAwesome, "Smart order", "Picks the next song by tempo, key & energy", state.settings.smart) { onOption(it, null, null, null, null) }
                HorizontalDivider(color = DL.Line, modifier = Modifier.padding(start = 64.dp))
                ToggleRow(Icons.Rounded.Shuffle, "Shuffle", "A different order every set, still only songs that mix well", state.settings.shuffle) { onOption(null, null, null, null, it) }
                HorizontalDivider(color = DL.Line, modifier = Modifier.padding(start = 64.dp))
                ToggleRow(Icons.Rounded.MusicNote, "Harmonic mixing", "Camelot-aware, avoids key clashes", state.settings.harmonic) { onOption(null, it, null, null, null) }
                HorizontalDivider(color = DL.Line, modifier = Modifier.padding(start = 64.dp))
                ToggleRow(Icons.Rounded.Waves, "FX transitions", "Echo outs, filter sweeps, reverb washes", state.settings.fx) { onOption(null, null, it, null, null) }
                HorizontalDivider(color = DL.Line, modifier = Modifier.padding(start = 64.dp))
                ToggleRow(Icons.Rounded.AllInclusive, "Never stop", "Re-plays the set when the queue runs out", state.replay) { onOption(null, null, null, it, null) }
            }
            Spacer(Modifier.height(24.dp))
            MixLog(state.log)
            Spacer(Modifier.height(24.dp))
            val ctx = androidx.compose.ui.platform.LocalContext.current
            // the real installed version (a hard-coded default went stale: it said 2.0 for several releases)
            val shown = remember(versionName) { versionName.ifBlank { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty() } }
            About(shown)
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun StyleCard(style: Style, selected: Boolean, desc: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val accent = styleAccent(style)
    val shape = RoundedCornerShape(20.dp)
    val border by animateColorAsState(if (selected) accent else DL.Line, tween(250), label = "sb")
    Row(
        modifier.fillMaxWidth().clip(shape).background(DL.Panel)
            .background(if (selected) Brush.horizontalGradient(listOf(accent.copy(alpha = 0.22f), accent.copy(alpha = 0.04f))) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent)))
            .border(if (selected) 1.5.dp else 1.dp, border, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(if (selected) accent else accent.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) { Icon(styleIcon(style), contentDescription = null, tint = if (selected) DL.Bg else accent, modifier = Modifier.size(26.dp)) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(style.label, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(2.dp))
            Text(desc, style = MaterialTheme.typography.bodySmall, color = DL.Dim)
        }
        Spacer(Modifier.width(8.dp))
        if (selected) Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = accent)
        else Box(Modifier.size(22.dp).border(1.5.dp, DL.LineHi, CircleShape))
    }
}

@Composable
private fun ToggleRow(icon: ImageVector, title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (checked) DL.Pink else DL.Dim, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(24.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = DL.Dim)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked, onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White, checkedTrackColor = DL.Pink, checkedBorderColor = DL.Pink,
                uncheckedThumbColor = DL.Dim, uncheckedTrackColor = DL.Bg2, uncheckedBorderColor = DL.LineHi,
            ),
        )
    }
}

@Composable
private fun MixLog(log: List<LogLine>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val shown = if (expanded) log.take(80) else log.take(5)
    SectionHeader("Mix log") {
        if (log.size > 5) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 40.dp)) {
                Text(if (expanded) "Show less" else "Show all ${log.size}")
                Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(DL.Panel).border(1.dp, DL.Line, RoundedCornerShape(20.dp))
            .animateContentSize().padding(vertical = 8.dp),
    ) {
        if (shown.isEmpty()) {
            Text("Nothing yet — the DJ narrates every mix here.", style = MaterialTheme.typography.bodySmall, color = DL.Dim, modifier = Modifier.padding(16.dp))
        }
        val fmt = DateFormat.getTimeInstance(DateFormat.SHORT)
        for (l in shown) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Box(Modifier.padding(top = 6.dp).size(6.dp).clip(CircleShape).background(if (l.isError) DL.Err else DL.Violet))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(l.text, style = MaterialTheme.typography.bodyMedium, color = if (l.isError) DL.Err else DL.Text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(fmt.format(Date(l.timeMs)), style = MaterialTheme.typography.bodySmall, color = DL.Faint)
                }
            }
        }
    }
}

private val Licenses = listOf(
    "yt-dlp" to "Unlicense — YouTube resolving & download",
    "Chaquopy" to "MIT — embedded Python runtime",
    "AndroidX, Jetpack Compose, Media3" to "Apache License 2.0",
    "Coil" to "Apache License 2.0 — artwork loading",
    "Kotlin, kotlinx.coroutines, kotlinx.serialization" to "Apache License 2.0",
    "Plus Jakarta Sans" to "SIL Open Font License 1.1 — Tokotype",
    "Material Symbols" to "Apache License 2.0 — Google",
)

@Composable
private fun About(versionName: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    SectionHeader("About")
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(DL.Panel).border(1.dp, DL.Line, RoundedCornerShape(20.dp)).animateContentSize(),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Brush.linearGradient(listOf(DL.Pink, DL.Violet, DL.Cyan))))
            Spacer(Modifier.width(14.dp))
            Column {
                Text("DropLine Auto DJ", style = MaterialTheme.typography.titleSmall)
                Text((if (versionName.isBlank()) "" else "Version $versionName · ") + "Mixes on-device, no account", style = MaterialTheme.typography.bodySmall, color = DL.Dim)
            }
        }
        HorizontalDivider(color = DL.Line)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button) { open = !open }.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Open-source licences", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = if (open) "Collapse" else "Expand", tint = DL.Dim)
        }
        if (open) {
            for ((n, l) in Licenses) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(n, style = MaterialTheme.typography.bodyMedium)
                    Text(l, style = MaterialTheme.typography.bodySmall, color = DL.Dim)
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}
