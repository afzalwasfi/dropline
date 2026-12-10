package com.dropline.autodj.ui.add

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.dropline.autodj.ui.components.SectionHeader
import com.dropline.autodj.ui.nowplaying.PrimaryPill
import com.dropline.autodj.ui.theme.DL

private val Examples = listOf("Avicii - Levels", "https://youtu.be/…", "youtube.com/playlist?list=…", "calvin harris summer")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AddScreen(
    onAddText: (String) -> Unit,
    onPickFiles: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    initialText: String = "",
) {
    var text by rememberSaveable { mutableStateOfString(initialText) }
    val clipboard = LocalClipboardManager.current
    val focus = LocalFocusManager.current
    val lines = text.lines().count { it.isNotBlank() }
    Column(
        modifier.fillMaxSize().background(DL.Bg).verticalScroll(rememberScrollState()).imePadding()
            .padding(bottom = contentPadding.calculateBottomPadding()),
    ) {
        Column(Modifier.statusBarsPadding().padding(start = 20.dp, end = 20.dp, top = 16.dp)) {
            Text("Add music", style = MaterialTheme.typography.headlineLarge)
            Spacer(Modifier.height(2.dp))
            Text("Links, playlists, song names or files on this phone", style = MaterialTheme.typography.bodyMedium, color = DL.Dim)
            Spacer(Modifier.height(20.dp))

            OutlinedTextField(
                value = text, onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp),
                placeholder = { Text("Paste YouTube links or playlist links — or just type song names, one per line", color = DL.Faint) },
                textStyle = MaterialTheme.typography.bodyLarge,
                shape = RoundedCornerShape(18.dp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false),
                trailingIcon = if (text.isNotEmpty()) ({
                    IconButton(onClick = { text = "" }) { Icon(Icons.Rounded.Close, contentDescription = "Clear text", tint = DL.Dim) }
                }) else null,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = DL.Panel, unfocusedContainerColor = DL.Panel,
                    focusedBorderColor = DL.Violet, unfocusedBorderColor = DL.Line, cursorColor = DL.Pink,
                ),
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { clipboard.getText()?.text?.let { clip -> text = if (text.isBlank()) clip else text.trimEnd() + "\n" + clip } },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Paste from clipboard")
                }
                Spacer(Modifier.weight(1f))
                PrimaryPill(
                    if (lines > 1) "Add $lines" else "Add to set", Icons.AutoMirrored.Rounded.PlaylistAdd,
                    onClick = { onAddText(text.trim()); text = ""; focus.clearFocus() }, enabled = text.isNotBlank(),
                )
            }
            Spacer(Modifier.height(14.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Works with", style = MaterialTheme.typography.labelMedium, color = DL.Faint, modifier = Modifier.padding(vertical = 6.dp))
                for (ex in Examples) {
                    Text(
                        ex, style = MaterialTheme.typography.bodySmall, color = DL.Dim,
                        modifier = Modifier.clip(RoundedCornerShape(50)).border(1.dp, DL.Line, RoundedCornerShape(50))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            Spacer(Modifier.height(28.dp))
            SectionHeader("From this phone")
            BigAction(
                Icons.Rounded.LibraryMusic, "Pick audio files", "MP3, M4A, FLAC, WAV, OGG, Opus — pick as many as you like",
                Brush.linearGradient(listOf(DL.Pink.copy(alpha = 0.22f), DL.Violet.copy(alpha = 0.14f))), DL.Pink, onPickFiles,
            )
            Spacer(Modifier.height(28.dp))
            SectionHeader("Tip")
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(DL.Panel).border(1.dp, DL.Line, RoundedCornerShape(18.dp)).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(40.dp).clip(CircleShape).background(DL.Cyan.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Share, contentDescription = null, tint = DL.Cyan, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("Share straight from YouTube", style = MaterialTheme.typography.titleSmall)
                    Text("In the YouTube app tap Share → DropLine and the song lands in your set.", style = MaterialTheme.typography.bodySmall, color = DL.Dim)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun BigAction(icon: ImageVector, title: String, subtitle: String, bg: Brush, tint: Color, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(DL.Panel).background(bg)
            .border(1.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(tint.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = DL.Dim)
        }
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = DL.Dim)
    }
}

private fun mutableStateOfString(s: String) = androidx.compose.runtime.mutableStateOf(s)
