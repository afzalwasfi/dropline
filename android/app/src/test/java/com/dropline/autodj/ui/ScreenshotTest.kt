package com.dropline.autodj.ui

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.dropline.autodj.ui.components.rememberEngineFrames
import com.dropline.autodj.ui.components.rememberSlowSnapshot
import com.dropline.autodj.ui.listen.ListenTogetherContent
import com.dropline.autodj.ui.nowplaying.NowPlayingScreen
import com.dropline.autodj.ui.nowplaying.TransitionCard
import com.dropline.autodj.ui.preview.FakeDropLineController
import com.dropline.autodj.ui.preview.FakeDropLineController.Scenario
import com.dropline.autodj.ui.shell.DropLineRoot
import com.dropline.autodj.ui.shell.RootActions
import com.dropline.autodj.ui.shell.Tab
import com.dropline.autodj.ui.theme.DL
import com.dropline.autodj.ui.theme.DropLineTheme
import com.dropline.autodj.ui.vibe.CustomPanel
import com.dropline.core.engine.CustomVibe
import com.dropline.core.engine.Style
import org.junit.Rule
import org.junit.Test

private val backOwner = object : OnBackPressedDispatcherOwner {
    private val reg = LifecycleRegistry.createUnsafe(object : LifecycleOwner { override val lifecycle: Lifecycle get() = throw UnsupportedOperationException() })
    override val lifecycle: Lifecycle get() = reg
    override val onBackPressedDispatcher = OnBackPressedDispatcher()
}

@Composable
private fun Themed(content: @Composable () -> Unit) = DropLineTheme {
    CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides backOwner) { content() }
}

@Composable
private fun Root(c: FakeDropLineController, tab: Tab) = Themed {
    DropLineRoot(c, RootActions({}, {}), initialTab = tab)
}

/** Pixel 5 (393 dp wide). */
class PhoneScreens {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5, maxPercentDifference = 0.1)

    @Test fun nowPlaying_blending() = paparazzi.snapshot { Root(FakeDropLineController().poseBlending(), Tab.NOW) }

    @Test fun nowPlaying_lower_waiting() = paparazzi.snapshot {
        val c = FakeDropLineController().poseWaiting()
        Themed {
            val state by c.state.collectAsState()
            NowPlayingScreen(state, c, rememberEngineFrames(c), rememberSlowSnapshot(c), {}, {}, {}, {}, {}, PaddingValues(bottom = 80.dp), scroll = rememberScrollState(2050))
        }
    }

    /** Same screen with LocalInspectionMode off, so the frame loop, slow ticker, Coil and infinite animations really run. */
    @Test fun nowPlaying_livePaths() = paparazzi.snapshot {
        CompositionLocalProvider(androidx.compose.ui.platform.LocalInspectionMode provides false) {
            Root(FakeDropLineController().poseBlending(), Tab.NOW)
        }
    }

    @Test fun nowPlaying_ready() = paparazzi.snapshot { Root(FakeDropLineController(Scenario.READY), Tab.NOW) }
    @Test fun nowPlaying_empty() = paparazzi.snapshot { Root(FakeDropLineController(Scenario.EMPTY), Tab.NOW) }
    @Test fun set_live() = paparazzi.snapshot { Root(FakeDropLineController().poseSwapped(), Tab.SET) }
    @Test fun set_empty() = paparazzi.snapshot { Root(FakeDropLineController(Scenario.EMPTY), Tab.SET) }
    @Test fun add() = paparazzi.snapshot { Root(FakeDropLineController().poseWaiting(), Tab.ADD) }
    @Test fun vibe() = paparazzi.snapshot { Root(FakeDropLineController().poseWaiting(), Tab.VIBE) }

    @Test fun transition_phases() = paparazzi.snapshot {
        Themed {
            Column(Modifier.fillMaxSize().background(DL.Bg).padding(16.dp)) {
                for (c in listOf(FakeDropLineController().poseWaiting(), FakeDropLineController().poseBlending(), FakeDropLineController().poseSwapped())) {
                    val s = c.state.value
                    TransitionCard(s.transition, s.upNext, s.statusText, {})
                    Spacer(Modifier.height(14.dp))
                }
            }
        }
    }

    @Test fun listen_host_idle() = paparazzi.snapshot { Sheet { ListenTogetherContent(com.dropline.autodj.state.PartyUi(), {}, {}, {}, {}) } }
    @Test fun listen_host_live() = paparazzi.snapshot { Sheet { ListenTogetherContent(FakeDropLineController().poseParty(true).state.value.party, {}, {}, {}, {}) } }
    @Test fun listen_join() = paparazzi.snapshot { Sheet { ListenTogetherContent(com.dropline.autodj.state.PartyUi(), {}, {}, {}, {}, initialTab = 1) } }
    @Test fun listen_joined() = paparazzi.snapshot { Sheet { ListenTogetherContent(FakeDropLineController().poseParty(false).state.value.party, {}, {}, {}, {}) } }
    @Test fun listen_host_chat() = paparazzi.snapshot { Sheet { ListenTogetherContent(FakeDropLineController().poseParty(true, chat = true).state.value.party, {}, {}, {}, {}) } }
    @Test fun listen_joined_chat() = paparazzi.snapshot { Sheet { ListenTogetherContent(FakeDropLineController().poseParty(false, chat = true).state.value.party, {}, {}, {}, {}) } }
}

@Composable
private fun Sheet(content: @Composable () -> Unit) = Themed {
    Box(Modifier.fillMaxSize().background(DL.Bg)) {
        Column(Modifier.padding(top = 120.dp).fillMaxSize().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(DL.Panel).padding(top = 28.dp)) { content() }
    }
}

/** Small phone: Nexus 5 (360 dp wide). */
class SmallPhoneScreens {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.NEXUS_5, maxPercentDifference = 0.1)

    @Test fun nowPlaying_blending() = paparazzi.snapshot { Root(FakeDropLineController().poseBlending(), Tab.NOW) }
    @Test fun set_live() = paparazzi.snapshot { Root(FakeDropLineController().poseWaiting(), Tab.SET) }
    @Test fun vibe() = paparazzi.snapshot { Root(FakeDropLineController().poseWaiting(), Tab.VIBE) }
    @Test fun vibe_custom_panel() = paparazzi.snapshot {
        Themed { Column(Modifier.fillMaxSize().background(DL.Bg).padding(20.dp)) { CustomPanel(CustomVibe.PRESETS.getValue(Style.CLUB), fx = true, onChange = {}) } }
    }
}

/** Tall canvas (Pixel 5 width, ~1.8 screens high) to review whole scrolling pages at once. */
class FullPageScreens {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5.copy(screenHeight = 4200), maxPercentDifference = 0.1)

    @Test fun vibe_full() = paparazzi.snapshot { Root(FakeDropLineController().poseWaiting(), Tab.VIBE) }
    @Test fun vibe_custom_full() = paparazzi.snapshot { Root(FakeDropLineController().poseWaiting().apply { setStyle(Style.CUSTOM) }, Tab.VIBE) }
    @Test fun nowPlaying_full_swapped() = paparazzi.snapshot { Root(FakeDropLineController().poseSwapped().poseParty(true), Tab.NOW) }
}

/** The whole Custom panel at real resolution (too long to read when scaled down like the others). */
class CustomPanelScreens {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5.copy(screenHeight = 7700), maxPercentDifference = 0.1, useDeviceResolution = true)

    /** Every group open, with the settings that show the notes and the disabled rows. */
    @Test fun vibe_custom_all_groups() = paparazzi.snapshot {
        Themed {
            Column(Modifier.fillMaxSize().background(DL.Bg).padding(16.dp)) {
                CustomPanel(CustomVibe.PRESETS.getValue(Style.AUTO).copy(minSec = 20, maxSec = 30, blend = 32), fx = false, onChange = {}, allOpen = true)
            }
        }
    }
}
