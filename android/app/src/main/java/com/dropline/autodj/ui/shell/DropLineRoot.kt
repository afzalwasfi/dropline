package com.dropline.autodj.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dropline.autodj.state.AppState
import com.dropline.autodj.state.DropLineController
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.ui.add.AddScreen
import com.dropline.autodj.ui.components.rememberEngineFrames
import com.dropline.autodj.ui.components.rememberSlowSnapshot
import com.dropline.autodj.ui.listen.ListenTogetherContent
import com.dropline.autodj.ui.nowplaying.NowPlayingScreen
import com.dropline.autodj.ui.queue.SetScreen
import com.dropline.autodj.ui.theme.DL
import com.dropline.autodj.ui.vibe.VibeScreen
import com.dropline.core.engine.SkipResult
import kotlinx.coroutines.launch

enum class Tab(val label: String, val icon: ImageVector, val selectedIcon: ImageVector) {
    NOW("Now Playing", Icons.Rounded.GraphicEq, Icons.Rounded.GraphicEq),
    SET("Set", Icons.AutoMirrored.Rounded.QueueMusic, Icons.AutoMirrored.Rounded.QueueMusic),
    ADD("Add", Icons.Rounded.AddCircleOutline, Icons.Rounded.AddCircle),
    VIBE("Vibe", Icons.Rounded.Tune, Icons.Rounded.Tune),
}

fun skipMessage(r: SkipResult): String = when (r) {
    SkipResult.SKIPPING -> "Dropping into the next track…"
    SkipResult.FINISHING -> "Finishing the mix early…"
    SkipResult.QUEUED -> "Skipping as soon as this mix ends"
    SkipResult.MIXING -> "A mix is happening right now"
    SkipResult.IDLE -> "Nothing to skip to yet"
}

/** Things the root needs from the Activity (kept as lambdas so the root can be screenshot-tested). */
class RootActions(
    val playPause: () -> Unit,
    val pickFiles: () -> Unit,
)

/**
 * The whole app UI: bottom navigation (Now Playing / Set / Add / Vibe), a mini player above it,
 * snackbars and the Listen Together sheet. State comes from [DropLineController.state]; per-frame
 * visuals pull [DropLineController.engineSnapshot] in their own frame loop.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DropLineRoot(
    controller: DropLineController,
    actions: RootActions,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    initialTab: Tab = Tab.NOW,
    demoBanner: Boolean = false,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    var showParty by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val holder = rememberSaveableStateHolder()
    val slow = rememberSlowSnapshot(controller)
    val frames = rememberEngineFrames(controller, active = tab == Tab.NOW)
    fun toast(msg: String) = scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(msg) }
    val onSkip = { toast(skipMessage(controller.skip())); Unit }
    val onMixNow = {
        toast(if (controller.mixNow()) "Mixing into the next track at the next phrase…" else if (state.transition?.phase == com.dropline.autodj.state.TransitionUi.Phase.WAITING || state.transition == null) "Nothing ready to mix into yet" else "A mix is already running")
        Unit
    }

    BackHandler(enabled = tab != Tab.NOW) { tab = Tab.NOW }

    Scaffold(
        containerColor = DL.Bg,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(snackbar) { d ->
                Snackbar(d, containerColor = DL.PanelHi, contentColor = DL.Text, actionColor = DL.Pink, shape = MaterialTheme.shapes.medium)
            }
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Brush.verticalGradient(0f to Color.Transparent, 0.35f to DL.Bg.copy(alpha = 0.85f), 1f to DL.Bg))) {
                val np = state.nowPlaying
                AnimatedVisibility(
                    visible = tab != Tab.NOW && np != null && state.engine != null,
                    enter = slideInVertically(tween(300)) { it } + fadeIn(tween(300)),
                    exit = slideOutVertically(tween(220)) { it } + fadeOut(tween(220)),
                ) {
                    if (np != null) {
                        Column {
                            MiniPlayer(np, state.engine?.running == true, state.transition, slow, onOpen = { tab = Tab.NOW }, onPlayPause = actions.playPause, onSkip = onSkip)
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                }
                BottomNav(tab, state) { tab = it }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
            AnimatedContent(
                tab,
                transitionSpec = { (fadeIn(tween(220, delayMillis = 60)) + scaleIn(tween(260), initialScale = 0.985f)) togetherWith fadeOut(tween(120)) },
                label = "tabs",
            ) { t ->
                holder.SaveableStateProvider(t.name) {
                    TabContent(t, state, controller, frames, slow, actions, padding, onSkip, onMixNow, openParty = { showParty = true }, goTo = { tab = it }, toast = { toast(it) })
                }
            }
            if (demoBanner) DemoBanner()
        }
    }

    if (showParty) {
        val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showParty = false }, sheetState = sheet, containerColor = DL.Panel, contentColor = DL.Text, scrimColor = Color.Black.copy(alpha = 0.6f)) {
            ListenTogetherContent(
                state.party,
                onStart = controller::startParty,            // the controller starts the engine if needed
                onStop = controller::stopParty,
                onJoin = controller::joinParty,
                onLeave = controller::leaveParty,
                onChat = controller::sendChat,
                onRequest = controller::sendRequest,
                onName = controller::setUserName,
                onAllowRequests = controller::setAllowRequests,
            )
        }
    }
}

@Composable
private fun TabContent(
    t: Tab, state: AppState, controller: DropLineController,
    frames: com.dropline.autodj.ui.components.EngineFrames, slow: androidx.compose.runtime.State<com.dropline.core.engine.EngineSnapshot?>,
    actions: RootActions, padding: PaddingValues, onSkip: () -> Unit, onMixNow: () -> Unit,
    openParty: () -> Unit, goTo: (Tab) -> Unit, toast: (String) -> Unit,
) {
    when (t) {
        Tab.NOW -> NowPlayingScreen(state, controller, frames, slow, actions.playPause, onSkip, onMixNow, openParty, { goTo(Tab.ADD) }, padding)
        Tab.SET -> SetScreen(state, controller::remove, controller::togglePin, controller::clearPlayed, { goTo(Tab.ADD) }, padding)
        Tab.ADD -> AddScreen(
            onAddText = { txt ->
                controller.addText(txt)
                val n = txt.lines().count { it.isNotBlank() }
                toast(if (n == 1) "Adding to your set…" else "Adding $n to your set…")
                goTo(Tab.SET)
            },
            onPickFiles = actions.pickFiles, contentPadding = padding,
        )
        Tab.VIBE -> VibeScreen(state, controller::setStyle, { s, h, f, r, sh -> controller.setOption(s, h, f, r, sh) }, padding, onCustom = controller::setCustom)
    }
}

@Composable
private fun BottomNav(tab: Tab, state: AppState, onSelect: (Tab) -> Unit) {
    val preparing = state.queue.count { it.status in setOf(ItemStatus.RESOLVING, ItemStatus.QUEUED, ItemStatus.DOWNLOADING, ItemStatus.DECODING, ItemStatus.ANALYZING) }
    androidx.compose.material3.HorizontalDivider(color = DL.Line.copy(alpha = 0.6f), thickness = 0.5.dp)
    NavigationBar(containerColor = DL.Bg2, tonalElevation = 0.dp) {
        for (t in Tab.entries) {
            val sel = t == tab
            NavigationBarItem(
                selected = sel, onClick = { onSelect(t) },
                icon = {
                    if (t == Tab.SET && preparing > 0) {
                        BadgedBox(badge = { Badge(containerColor = DL.Warn, contentColor = DL.Bg) { Text("$preparing") } }) {
                            Icon(if (sel) t.selectedIcon else t.icon, contentDescription = null)
                        }
                    } else Icon(if (sel) t.selectedIcon else t.icon, contentDescription = null)
                },
                label = { Text(t.label, style = MaterialTheme.typography.labelMedium) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = DL.Text, selectedTextColor = DL.Text, indicatorColor = DL.Pink.copy(alpha = 0.22f),
                    unselectedIconColor = DL.Dim, unselectedTextColor = DL.Dim,
                ),
            )
        }
    }
}

@Composable
private fun DemoBanner() {
    Box(Modifier.fillMaxWidth().background(DL.Warn.copy(alpha = 0.9f))) {
        Text(
            "DEMO MODE — simulated engine (DropLineApp.controller not available)",
            style = MaterialTheme.typography.labelSmall, color = DL.Bg,
            modifier = Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 3.dp),
        )
    }
}
