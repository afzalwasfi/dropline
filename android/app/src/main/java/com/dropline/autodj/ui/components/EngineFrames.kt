package com.dropline.autodj.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalInspectionMode
import com.dropline.autodj.state.DropLineController
import com.dropline.core.engine.EngineSnapshot

/**
 * Per-frame engine data shared by every Canvas on a screen. One `withFrameNanos` loop pulls
 * [DropLineController.engineSnapshot] / [DropLineController.spectrum] once per display frame and
 * bumps [tick]. Canvases read `tick.value` inside their draw lambda, so only the draw phase
 * re-runs (no recomposition storm).
 */
@Stable
class EngineFrames internal constructor(private val controller: DropLineController) {
    var snapshot: EngineSnapshot? = controller.engineSnapshot()
        private set
    var spectrum: FloatArray? = controller.spectrum()
        private set
    var frameNanos: Long = 0L
        private set
    internal val tickState = mutableLongStateOf(0L)
    val tick: State<Long> get() = tickState

    internal fun pull(nanos: Long) {
        snapshot = controller.engineSnapshot()
        spectrum = controller.spectrum()
        frameNanos = nanos
        tickState.longValue = nanos
    }
}

@Composable
fun rememberEngineFrames(controller: DropLineController, active: Boolean = true): EngineFrames {
    val frames = remember(controller) { EngineFrames(controller) }
    if (active && !LocalInspectionMode.current) {
        LaunchedEffect(frames) {
            while (true) withFrameNanos { frames.pull(it) }
        }
    }
    return frames
}

/**
 * The engine snapshot refreshed ~4x per second, for text (live BPM, times, deck titles).
 * Pass the [State] itself down and read `.value` in the leaf composable so only that leaf recomposes.
 */
@Composable
fun rememberSlowSnapshot(controller: DropLineController, periodMs: Long = 250): State<EngineSnapshot?> {
    val st = remember(controller) { androidx.compose.runtime.mutableStateOf(controller.engineSnapshot()) }
    if (!LocalInspectionMode.current) {
        LaunchedEffect(controller, periodMs) {
            while (true) {
                st.value = controller.engineSnapshot()
                kotlinx.coroutines.delay(periodMs)
            }
        }
    }
    return st
}
