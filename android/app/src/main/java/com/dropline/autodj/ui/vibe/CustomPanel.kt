package com.dropline.autodj.ui.vibe

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dropline.autodj.ui.components.rememberHaptic
import com.dropline.autodj.ui.theme.DL
import com.dropline.core.engine.CustomVibe
import java.util.Locale
import kotlin.math.roundToInt

/*
 * The Custom vibe's controls (the web app's web/custom.js, same groups, names and limits).
 * Sliders show their value while dragged and report it once, when the finger lifts.
 */

internal fun timeText(s: Int): String = if (s < 60) "$s s" else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
internal fun barsText(n: Int): String = if (n == 1) "1 bar" else "$n bars"

private val ModeNames = mapOf(
    "blend" to "blends", "drums" to "drums-only blends", "mashupIn" to "new-vocal mashups", "mashupOut" to "old-vocal mashups",
    "cut-echo" to "echo drops", "cut-reverb" to "reverb drops", "cut-filter" to "filter drops",
)

private fun lengthText(c: CustomVibe) = if (c.whole) "Whole songs" else "${timeText(c.minSec)} – ${timeText(c.maxSec)}"

/** One line for the Custom card: "40 s – 50 s per song · only blends · 8-bar blends". */
internal fun customSummary(c: CustomVibe, fx: Boolean): String {
    val top = c.shares(fx).maxBy { it.value }
    return lengthText(c) + (if (c.whole) "" else " per song") + " · ${if (top.value == 100) "only" else "mostly"} ${ModeNames.getValue(top.key)}" +
        " · ${if (c.vary) "up to " else ""}${c.blend}-bar blends"
}

private fun modesText(c: CustomVibe, fx: Boolean): String {
    val used = c.shares(fx).filter { it.value > 0 }
    return if (used.size == 1) "Only ${ModeNames.getValue(used.keys.first())}" else "${used.size} kinds"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CustomPanel(vibe: CustomVibe, fx: Boolean, onChange: (CustomVibe) -> Unit, modifier: Modifier = Modifier, allOpen: Boolean = false) {
    val haptic = rememberHaptic()
    var live by remember(vibe) { mutableStateOf(vibe) }       // values while a slider is being dragged
    var undo by remember { mutableStateOf<CustomVibe?>(null) }
    val c = live
    fun settle(v: CustomVibe) { live = v; if (v != vibe) { undo = null; onChange(v) } }
    fun tap(v: CustomVibe) { haptic(false); settle(v) }
    val shares = c.shares(fx)

    @Composable fun slide(label: String, value: Int, r: CustomVibe.Range, text: String, help: String? = null, enabled: Boolean = true, spoken: String = text, set: (Int) -> CustomVibe) =
        SliderRow(label, value, r, text, help, enabled, spoken, onDrag = { live = set(it) }, onDone = { settle(live) })
    @Composable fun weight(label: String, mode: String, value: Int, enabled: Boolean = true, set: (Int) -> CustomVibe) {
        val t = if (enabled) "${shares.getValue(mode)}%" else "off"
        slide(label, value, CustomVibe.WEIGHT, t, enabled = enabled, spoken = if (enabled) "$t of transitions" else t, set = set)
    }

    val shape = RoundedCornerShape(20.dp)
    Column(modifier.fillMaxWidth().clip(shape).background(DL.Panel).border(1.dp, DL.Line, shape)) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Start from", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                undo?.let { u -> TextButton(onClick = { haptic(false); undo = null; live = u; onChange(u) }) { Text("Undo", color = DL.Cyan) } }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((style, preset) in CustomVibe.PRESETS) {
                    Pill(style.label, selected = c == preset) { if (c != preset) { haptic(false); val was = c; live = preset; onChange(preset); undo = was } }
                }
            }
        }

        Group("Song length", lengthText(c), open = true) {
            SwitchRow("Play whole songs", "blends each outro into the next song", c.whole) { tap(c.copy(whole = it)) }
            slide("Shortest", c.minSec, CustomVibe.MIN_SEC, timeText(c.minSec), enabled = !c.whole) { c.withMinSec(it) }
            slide("Longest", c.maxSec, CustomVibe.MAX_SEC, timeText(c.maxSec), enabled = !c.whole) { c.withMaxSec(it) }
            if (!c.whole && c.needsSec > c.maxSec) Note("${barsText(c.blend)} of blending need about ${timeText(c.needsSec)}, so some songs will play longer than this.")
            SwitchRow("Random length", "a new length for every song, inside those limits", c.randomLen, enabled = !c.whole) { tap(c.copy(randomLen = it)) }
            Choice("Bring songs in at", listOf("hook" to "The hook", "entry" to "Main beat", "mix" to "Either"), c.entry) { tap(c.copy(entry = it)) }
            Choice("Open the set at", listOf("hook" to "The hook", "start" to "The start"), c.firstEntry) { tap(c.copy(firstEntry = it)) }
        }
        Group("Transitions", modesText(c, fx), open = true) {
            Text("How often each kind is used. If two songs can’t be mixed that way, the DJ picks one that works.", style = MaterialTheme.typography.bodySmall, color = DL.Dim)
            weight("Beatmatched blend", "blend", c.wBlend) { c.copy(wBlend = it) }
            weight("Drums-only blend", "drums", c.wDrums) { c.copy(wDrums = it) }
            weight("Mashup: new vocal, old beat", "mashupIn", c.wMashIn) { c.copy(wMashIn = it) }
            weight("Mashup: old vocal, new beat", "mashupOut", c.wMashOut) { c.copy(wMashOut = it) }
            weight("Echo out + drop", "cut-echo", c.wEcho, enabled = fx) { c.copy(wEcho = it) }
            weight("Reverb wash + drop", "cut-reverb", c.wReverb, enabled = fx) { c.copy(wReverb = it) }
            weight("Filter fade + drop", "cut-filter", c.wFilter) { c.copy(wFilter = it) }
            if (!fx) FxNote()
        }
        Group("Blending", if (c.vary) "Up to ${barsText(c.blend)}" else barsText(c.blend), open = allOpen) {
            slide("Blend length", c.blend, CustomVibe.BLEND, barsText(c.blend)) { c.copy(blend = it) }
            SwitchRow("Vary the length", "a different blend length every time, up to this", c.vary) { tap(c.copy(vary = it)) }
            slide("Fade-out", c.fade, CustomVibe.FADE, barsText(c.fade), "how long the old song stays after the bass swap") { c.copy(fade = it) }
            slide("New vocal before the swap", c.vocal, CustomVibe.VOCAL, "${c.vocal}%", "higher lets the next singer in early") { c.copy(vocal = it) }
            slide("Biggest tempo change", c.tempo, CustomVibe.TEMPO, if (c.tempo == 0) "none" else "${c.tempo}%", "songs further apart than this drop in instead of blending") { c.copy(tempo = it) }
            SwitchRow("Filter sweeps", "opens the new song up, thins the old one out", c.sweep) { tap(c.copy(sweep = it)) }
            SwitchRow("Level matching", "evens out loud and quiet songs at the swap", c.ride) { tap(c.copy(ride = it)) }
        }
        Group("Drops & effects", if (fx) "${barsText(c.build)}, FX ${c.fxAmt}%" else barsText(c.build), open = allOpen) {
            slide("Build-up before a drop", c.build, CustomVibe.BUILD, barsText(c.build)) { c.copy(build = it) }
            slide("Echo & reverb amount", c.fxAmt, CustomVibe.FX_AMT, if (fx) "${c.fxAmt}%" else "off", enabled = fx) { c.copy(fxAmt = it) }
            SwitchRow("Echo tail after blends", "the old song echoes away", c.tail, enabled = fx) { tap(c.copy(tail = it)) }
            if (!fx) FxNote()
        }
        val energy = when (c.flow) { "down" -> "Winding down"; "peak" -> "Peak energy"; else -> "Natural energy" }
        Group("Next song", if (c.wild > 0) "$energy, ${c.wild}% surprises" else energy, open = allOpen) {
            Choice("Energy", listOf("down" to "Wind down", "natural" to "Natural", "peak" to "Peak"), c.flow) { tap(c.copy(flow = it)) }
            slide("Surprise picks", c.wild, CustomVibe.WILD, "${c.wild}%", "how often any song can come next, not just a good match") { c.copy(wild = it) }
        }
    }
}

@Composable
private fun FxNote() = Note("Turn on FX transitions below to use echo and reverb.")

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = DL.Warn)

@Composable
private fun Group(title: String, summary: String, open: Boolean, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable(title) { mutableStateOf(open) }
    HorizontalDivider(color = DL.Line)
    Column(Modifier.fillMaxWidth().animateContentSize(tween(200))) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse" else "Expand") { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.width(12.dp))
            Text(summary, style = MaterialTheme.typography.bodySmall, color = DL.Dim, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(6.dp))
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null, tint = DL.Dim, modifier = Modifier.size(22.dp))
        }
        if (expanded) Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SliderRow(label: String, value: Int, range: CustomVibe.Range, text: String, help: String?, enabled: Boolean, spoken: String, onDrag: (Int) -> Unit, onDone: () -> Unit) {
    Column(Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.45f)) {
        Row(Modifier.fillMaxWidth().clearAndSetSemantics { }) {   // the slider itself says both
            Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
        if (help != null) Text(help, style = MaterialTheme.typography.bodySmall, color = DL.Dim)
        Slider(
            value = value.toFloat(), onValueChange = { onDrag(range.fit(it.roundToInt())) }, onValueChangeFinished = onDone,
            valueRange = range.min.toFloat()..range.max.toFloat(), steps = (range.max - range.min) / range.step - 1, enabled = enabled,
            modifier = Modifier.semantics { contentDescription = label; stateDescription = spoken },
            colors = SliderDefaults.colors(
                thumbColor = Color.White, activeTrackColor = DL.Pink, inactiveTrackColor = DL.LineHi, activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent,
                disabledThumbColor = DL.Dim, disabledActiveTrackColor = DL.Dim, disabledInactiveTrackColor = DL.LineHi, disabledActiveTickColor = Color.Transparent, disabledInactiveTickColor = Color.Transparent,
            ),
        )
    }
}

@Composable
private fun SwitchRow(title: String, help: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).alpha(if (enabled) 1f else 0.45f)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(help, style = MaterialTheme.typography.bodySmall, color = DL.Dim)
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
private fun Choice(label: String, options: List<Pair<String, String>>, value: String, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp))
        val shape = RoundedCornerShape(14.dp)
        Row(Modifier.fillMaxWidth().clip(shape).background(DL.Bg2).border(1.dp, DL.Line, shape).padding(4.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((id, text) in options) {
                val on = id == value
                val bg by animateColorAsState(if (on) DL.LineHi else Color.Transparent, tween(150), label = "seg")
                Box(
                    Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).background(bg)
                        .selectable(selected = on, role = Role.RadioButton) { if (!on) onPick(id) }.padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) { Text(text, style = MaterialTheme.typography.labelLarge, color = if (on) DL.Text else DL.Dim, textAlign = TextAlign.Center) }
            }
        }
    }
}

@Composable
private fun Pill(text: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.heightIn(min = 48.dp).clip(shape).background(if (selected) DL.Pink.copy(alpha = 0.14f) else DL.Bg2)
            .border(1.dp, if (selected) DL.Pink else DL.Line, shape)
            .selectable(selected = selected, role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, color = if (selected) DL.Text else DL.Dim) }
}
