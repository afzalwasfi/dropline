package com.dropline.autodj.ui.components

import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlin.math.roundToInt

/** m:ss */
fun fmtTime(sec: Double?): String {
    if (sec == null || sec.isNaN() || sec < 0) return "0:00"
    val s = sec.roundToInt()
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

/** Mirrors web cleanTitle(): drops " | channel" tails and "(Official Video)" style noise. */
fun cleanTitle(t: String): String {
    val r = t.replace(Regex("\\s*[|｜].*$"), "")
        .replace(Regex("\\((official|full|lyric|lyrical|audio|video)[^)]*\\)", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\[(official|full|lyric|audio|video)[^]]*]", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s{2,}"), " ").trim()
    return r.ifEmpty { t }
}

/** True when the user turned animations off (Developer options / Accessibility "Remove animations"). */
@Composable
fun rememberReducedMotion(): Boolean {
    val ctx = LocalContext.current
    val forced = LocalReducedMotion.current
    return remember(ctx, forced) {
        forced ?: runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
}

/** Override for tests/previews (null = read the system setting). */
val LocalReducedMotion = staticCompositionLocalOf<Boolean?> { null }

/** Haptic click for main controls. */
@Composable
fun rememberHaptic(): (strong: Boolean) -> Unit {
    val view = LocalView.current
    return remember(view) {
        { strong ->
            view.performHapticFeedback(if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }
}
