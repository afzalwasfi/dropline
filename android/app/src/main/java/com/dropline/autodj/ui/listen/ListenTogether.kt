package com.dropline.autodj.ui.listen

import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dropline.autodj.state.PartyUi
import com.dropline.autodj.ui.components.PulseDot
import com.dropline.autodj.ui.components.rememberHaptic
import com.dropline.autodj.ui.nowplaying.PrimaryPill
import com.dropline.autodj.ui.theme.DL
import com.dropline.autodj.ui.theme.Jakarta

/** Body of the Listen Together bottom sheet (kept free of sheet/dialog APIs so it can be screenshot-tested). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListenTogetherContent(
    party: PartyUi,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onJoin: (String) -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
    initialTab: Int = 0,
    onChat: (String) -> Unit = {},
    onRequest: (String) -> Unit = {},
    onName: (String) -> Unit = {},
    onAllowRequests: (Boolean) -> Unit = {},
) {
    var tab by rememberSaveable { mutableStateOf(if (party.joining) 1 else initialTab) }
    val locked = party.hosting || party.joining
    val shownTab = when { party.hosting -> 0; party.joining -> 1; else -> tab }
    Column(modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Groups, contentDescription = null, tint = DL.Pink, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Listen Together", style = MaterialTheme.typography.headlineSmall)
                Text("The same mix, in sync, on your friends’ phones", style = MaterialTheme.typography.bodySmall, color = DL.Dim)
            }
        }
        Spacer(Modifier.height(20.dp))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            val colors = SegmentedButtonDefaults.colors(
                activeContainerColor = DL.Pink.copy(alpha = 0.2f), activeContentColor = DL.Text, activeBorderColor = DL.Pink.copy(alpha = 0.6f),
                inactiveContainerColor = Color.Transparent, inactiveContentColor = DL.Dim, inactiveBorderColor = DL.Line,
                disabledInactiveContainerColor = Color.Transparent, disabledInactiveContentColor = DL.Faint, disabledInactiveBorderColor = DL.Line,
                disabledActiveContainerColor = DL.Pink.copy(alpha = 0.2f), disabledActiveContentColor = DL.Text, disabledActiveBorderColor = DL.Pink.copy(alpha = 0.6f),
            )
            SegmentedButton(selected = shownTab == 0, onClick = { tab = 0 }, enabled = !locked, shape = SegmentedButtonDefaults.itemShape(0, 2), colors = colors, icon = {}) {
                Text("Host a party")
            }
            SegmentedButton(selected = shownTab == 1, onClick = { tab = 1 }, enabled = !locked, shape = SegmentedButtonDefaults.itemShape(1, 2), colors = colors, icon = {}) {
                Text("Join")
            }
        }
        Spacer(Modifier.height(20.dp))
        AnimatedContent(shownTab, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "lt") { t ->
            if (t == 0) HostPane(party, onStart, onStop, onChat, onName, onAllowRequests) else JoinPane(party, onJoin, onLeave, onChat, onRequest, onName)
        }
        val err = party.error
        if (err != null) {
            Spacer(Modifier.height(12.dp))
            Text(err, color = DL.Err, style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
        }
    }
}

@Composable
private fun HostPane(party: PartyUi, onStart: () -> Unit, onStop: () -> Unit, onChat: (String) -> Unit, onName: (String) -> Unit, onAllowRequests: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val haptic = rememberHaptic()
    val code = party.code
    if (!party.hosting || code == null) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Rings(Modifier.fillMaxWidth(0.55f).aspectRatio(1f), Icons.Rounded.Groups)
            Spacer(Modifier.height(16.dp))
            Text(
                "Start a party and anyone with the code can listen to this exact mix live — in the DropLine app or any browser.",
                style = MaterialTheme.typography.bodyMedium, color = DL.Dim, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            PrimaryPill(if (party.hosting) "Starting…" else "Start a party", null, onClick = onStart, enabled = !party.hosting, modifier = Modifier.fillMaxWidth())
        }
        return
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            PulseDot(DL.Pink)
            Spacer(Modifier.width(8.dp))
            Text("LIVE · ${party.listeners} listening", style = MaterialTheme.typography.labelLarge, color = DL.Pink)
        }
        val st = party.status
        if (st != null && !st.startsWith("Live")) {
            Spacer(Modifier.height(4.dp))
            Text(st, style = MaterialTheme.typography.bodySmall, color = DL.Dim, textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(16.dp))
        CodeTiles(code)
        Spacer(Modifier.height(10.dp))
        Text(party.shareUrl ?: "", style = MaterialTheme.typography.bodySmall, color = DL.Dim, maxLines = 1)
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            PrimaryPill("Share invite", Icons.Rounded.Share, modifier = Modifier.weight(1f), onClick = {
                val text = "Listen to my DropLine mix live: ${party.shareUrl ?: code} (code $code)"
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                runCatching { ctx.startActivity(Intent.createChooser(send, "Invite friends")) }
            })
            OutlinedButton(
                onClick = { haptic(false); clipboard.setText(AnnotatedString(party.shareUrl ?: code)) },
                modifier = Modifier.height(52.dp), shape = RoundedCornerShape(50),
                border = androidx.compose.foundation.BorderStroke(1.dp, DL.LineHi),
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp), tint = DL.Text)
                Spacer(Modifier.width(8.dp))
                Text("Copy link", color = DL.Text)
            }
        }
        Spacer(Modifier.height(20.dp))
        NameField(party.userName, onName)
        Spacer(Modifier.height(12.dp))
        AllowRequestsRow(party.requestsAvailable, onAllowRequests)
        Spacer(Modifier.height(16.dp))
        ChatPanel(party.chat, party.userName, hosting = true, onSend = onChat)
        Spacer(Modifier.height(16.dp))
        OutlinedButton(
            onClick = { haptic(true); onStop() }, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(50),
            border = androidx.compose.foundation.BorderStroke(1.dp, DL.Err.copy(alpha = 0.5f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = DL.Err),
        ) { Text("End party") }
    }
}

@Composable
private fun CodeTiles(code: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = "Party code ${code.toCharArray().joinToString(" ")}" },
    ) {
        for (ch in code) {
            Box(
                Modifier.size(width = 44.dp, height = 56.dp).clip(RoundedCornerShape(12.dp))
                    .background(Brush.verticalGradient(listOf(DL.PanelHi, DL.Panel)))
                    .border(1.dp, DL.Pink.copy(alpha = 0.45f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(ch.toString(), style = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.ExtraBold, fontSize = 28.sp), color = DL.Text)
            }
        }
    }
}

@Composable
private fun JoinPane(party: PartyUi, onJoin: (String) -> Unit, onLeave: () -> Unit, onChat: (String) -> Unit, onRequest: (String) -> Unit, onName: (String) -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    val haptic = rememberHaptic()
    if (party.joining) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            val withChat = party.chatAvailable
            Rings(Modifier.fillMaxWidth(if (withChat) 0.28f else 0.45f).aspectRatio(1f), Icons.Rounded.Headphones, DL.Cyan)
            Spacer(Modifier.height(16.dp))
            party.code?.let { CodeTiles(it) }
            Spacer(Modifier.height(12.dp))
            Text(party.status ?: "Connecting…", style = MaterialTheme.typography.bodyMedium, color = DL.Dim, textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (withChat) {
                Spacer(Modifier.height(20.dp))
                NameField(party.userName, onName)
                Spacer(Modifier.height(16.dp))
                ChatPanel(party.chat, party.userName, hosting = false, onSend = onChat)
                if (party.requestsAvailable) {
                    Spacer(Modifier.height(16.dp))
                    RequestBox(party.requestStatus, party.requestOk, onRequest)
                }
            }
            Spacer(Modifier.height(20.dp))
            OutlinedButton(
                onClick = { haptic(true); onLeave() }, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(50),
                border = androidx.compose.foundation.BorderStroke(1.dp, DL.LineHi),
            ) { Text("Leave", color = DL.Text) }
        }
        return
    }
    Column(Modifier.fillMaxWidth()) {
        Text("Enter the 6-character code your friend sees on their screen.", style = MaterialTheme.typography.bodyMedium, color = DL.Dim)
        Spacer(Modifier.height(14.dp))
        NameField(party.userName, onName)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = code,
            onValueChange = { v -> code = v.uppercase().filter { it.isLetterOrDigit() }.take(6) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("K7Q2XD", color = DL.Faint, style = codeStyle) },
            textStyle = codeStyle,
            label = { Text("Party code") },
            supportingText = { Text("${code.length}/6") },
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrect = false, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { if (code.length == 6) onJoin(code) }),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = DL.Panel, unfocusedContainerColor = DL.Panel,
                focusedBorderColor = DL.Cyan, unfocusedBorderColor = DL.Line, cursorColor = DL.Cyan, focusedLabelColor = DL.Cyan,
            ),
        )
        Spacer(Modifier.height(12.dp))
        PrimaryPill("Join", Icons.Rounded.Headphones, onClick = { onJoin(code) }, enabled = code.length == 6, modifier = Modifier.fillMaxWidth())
    }
}

private val codeStyle = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp, letterSpacing = 6.sp)

@Composable
private fun Rings(modifier: Modifier, icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color = DL.Pink) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSizeCompat()) {
            val c = Offset(size.width / 2, size.height / 2)
            val r = size.minDimension / 2
            drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.35f), Color.Transparent), c, r), r, c)
            for (i in 1..3) drawCircle(color.copy(alpha = 0.32f - i * 0.08f), r * (0.35f + i * 0.2f), c, style = Stroke(1.5f * density))
        }
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(50)).background(color), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = DL.Bg, modifier = Modifier.size(32.dp))
        }
    }
}

private fun Modifier.matchParentSizeCompat() = this.fillMaxWidth().aspectRatio(1f)

