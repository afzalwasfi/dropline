package com.dropline.autodj.ui.listen

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.dropline.autodj.party.PartyChat
import com.dropline.autodj.state.ChatLine
import com.dropline.autodj.ui.theme.DL

private val fieldColors
    @Composable get() = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = DL.Panel, unfocusedContainerColor = DL.Panel,
        focusedBorderColor = DL.Cyan, unfocusedBorderColor = DL.Line, cursorColor = DL.Cyan, focusedLabelColor = DL.Cyan,
    )

/** "Your name": edit and press Done / Save. [current] is the name as the app (or the host) has it. */
@Composable
internal fun NameField(current: String, onName: (String) -> Unit, modifier: Modifier = Modifier) {
    var text by rememberSaveable(current) { mutableStateOf(current) }
    val clean = text.trim()
    val commit = { if (clean.isNotEmpty() && clean != current) onName(clean) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it.replace('\n', ' ').take(PartyChat.MAX_NAME) },
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text("Your name") },
        trailingIcon = { if (clean.isNotEmpty() && clean != current) TextButton(onClick = commit) { Text("Save", color = DL.Cyan) } },
        shape = RoundedCornerShape(16.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { commit() }),
        colors = fieldColors,
    )
}

/** The chat: a fixed-height list (newest at the bottom) and a one-line input. */
@Composable
internal fun ChatPanel(lines: List<ChatLine>, myName: String, hosting: Boolean, onSend: (String) -> Unit, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    // Follow the NEWEST line (its id changes on every new line; the size stops changing once KEEP lines are shown),
    // but don't yank the list away from someone who scrolled up to read — except on the first load.
    var firstLoad by remember { mutableStateOf(true) }
    LaunchedEffect(lines.lastOrNull()?.id) {
        if (lines.isEmpty()) return@LaunchedEffect
        val info = listState.layoutInfo
        val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
        val nearBottom = firstLoad || lastVisible >= info.totalItemsCount - 2
        firstLoad = false
        if (nearBottom) listState.scrollToItem(lines.lastIndex)
    }
    var draft by rememberSaveable { mutableStateOf("") }
    val send = { val t = draft.trim(); if (t.isNotEmpty()) { onSend(t); draft = "" } }
    Column(modifier.fillMaxWidth()) {
        Text("CHAT", style = MaterialTheme.typography.labelMedium, color = DL.Dim)
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier.fillMaxWidth().height(176.dp).clip(RoundedCornerShape(16.dp)).background(DL.Panel)
                .border(1.dp, DL.Line, RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            if (lines.isEmpty()) {
                Text("No messages yet — say hi 👋", style = MaterialTheme.typography.bodySmall, color = DL.Faint, modifier = Modifier.align(Alignment.Center))
            } else {
                LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    items(lines, key = { it.id }) { ChatRow(it, mine = if (hosting) it.host else (!it.system && it.name == myName)) }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it.replace('\n', ' ').take(PartyChat.MAX_TEXT) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("Message", color = DL.Faint) },
            trailingIcon = {
                IconButton(onClick = send, enabled = draft.isNotBlank()) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send message", tint = if (draft.isNotBlank()) DL.Pink else DL.Faint)
                }
            },
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            colors = fieldColors,
        )
    }
}

@Composable
private fun ChatRow(l: ChatLine, mine: Boolean) {
    if (l.system) {
        Text(l.text, style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic), color = DL.Dim, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis)
        return
    }
    val text = remember(l.id, mine) {
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = if (l.host) DL.Pink else if (mine) DL.Cyan else DL.Violet)) {
                append(l.name); if (l.host) append(" · host")
            }
            append("  "); append(l.text)
        }
    }
    Text(text, style = MaterialTheme.typography.bodyMedium, color = DL.Text)
}

/** A listener's "Request a song" box: type a NAME; [status] is the host's answer (or why it was not sent). */
@Composable
internal fun RequestBox(status: String?, statusOk: Boolean, onRequest: (String) -> Unit, modifier: Modifier = Modifier) {
    var q by rememberSaveable { mutableStateOf("") }
    val go = { val t = q.trim(); if (t.length >= PartyChat.MIN_QUERY) { onRequest(t); q = "" } }
    Column(modifier.fillMaxWidth()) {
        Text("REQUEST A SONG", style = MaterialTheme.typography.labelMedium, color = DL.Dim)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = q,
            onValueChange = { q = it.replace('\n', ' ').take(PartyChat.MAX_QUERY) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("Song name — e.g. Levels Avicii", color = DL.Faint) },
            leadingIcon = { Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = DL.Dim, modifier = Modifier.size(20.dp)) },
            trailingIcon = { TextButton(onClick = go, enabled = q.trim().length >= PartyChat.MIN_QUERY) { Text("Request", color = if (q.trim().length >= PartyChat.MIN_QUERY) DL.Pink else DL.Faint) } },
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { go() }),
            colors = fieldColors,
        )
        if (status != null) {
            Spacer(Modifier.height(6.dp))
            Text(status, style = MaterialTheme.typography.bodySmall, color = if (statusOk) DL.Ok else DL.Err, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        } else {
            Spacer(Modifier.height(6.dp))
            Text("The host's phone downloads it and plays it next.", style = MaterialTheme.typography.bodySmall, color = DL.Faint)
        }
    }
}

/** Host: "Allow song requests". */
@Composable
internal fun AllowRequestsRow(allow: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(DL.Panel).border(BorderStroke(1.dp, DL.Line), RoundedCornerShape(16.dp))
            .toggleable(value = allow, role = Role.Switch, onValueChange = onChange)   // the whole row is the target (TalkBack announces one switch)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Allow song requests", style = MaterialTheme.typography.bodyMedium, color = DL.Text)
            Text("Listeners type a song name; it downloads here and plays next", style = MaterialTheme.typography.bodySmall, color = DL.Dim)
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = allow, onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedTrackColor = DL.Pink, checkedThumbColor = Color.White, uncheckedTrackColor = DL.Line, uncheckedThumbColor = DL.Dim, uncheckedBorderColor = DL.LineHi),
        )
    }
}
