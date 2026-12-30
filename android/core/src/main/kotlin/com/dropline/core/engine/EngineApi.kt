package com.dropline.core.engine

import com.dropline.core.model.Analysis
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import com.dropline.core.model.Track

/*
 * PUBLIC CONTRACT of the native mix engine (port of web/engine.js + web/planner.js).
 * The app module codes against this file only. Do not change signatures without updating
 * android/ARCHITECTURE.md and every caller.
 */

enum class Style(val id: String, val label: String, val desc: String) {
    HOOKS("hooks", "Hook Party", "Drops straight into every hook · 40–50 s per song"),
    ENERGY("energy", "Full Energy", "Peak-time, non-stop: only the hottest parts · 30–40 s per song"),
    CLUB("club", "Club Mix", "Long, silky 16-bar blends · ~2.5 min per song"),
    FULL("full", "Full Songs", "Whole songs, each outro blended into the next intro"),
    AUTO("auto", "Auto", "The DJ decides: random blends, drops and vocal-over-music mashups"),
    CUSTOM("custom", "Custom", "You decide: set every part of the mix yourself");
    companion object { fun of(id: String) = entries.firstOrNull { it.id == id } ?: HOOKS }
}

data class Settings(
    val style: Style = Style.HOOKS,
    val harmonic: Boolean = true,
    val smart: Boolean = true,
    val fx: Boolean = true,
    /** Random set order: random first song, any of the few best-fitting next songs, no bias to list order. */
    val shuffle: Boolean = false,
    /** The Custom vibe's own settings (used when [style] is CUSTOM; null = never opened yet). */
    val custom: CustomVibe? = null,
) {
    /** Switch vibe. The first time Custom is opened it starts from the vibe that was on. */
    fun withStyle(s: Style): Settings = copy(style = s, custom = if (s == Style.CUSTOM && custom == null) CustomVibe.PRESETS[style] else custom)

    internal val customStyle: StyleParams by lazy(LazyThreadSafetyMode.PUBLICATION) { (custom ?: CustomVibe()).style() }
}

/** What the engine needs from the app (same roles as the JS hooks object). */
interface EngineHooks {
    /** Next track to mix into after [current] (null = start of set). Return null if nothing is ready. */
    fun pickNext(current: MixTrack?): MixTrack?
    /** Decode the track to stereo PCM at the engine sample rate. Called off the audio thread; may throw. */
    suspend fun loadBuffer(track: Track): Pcm
    /** Optional: a clearly better candidate became ready before the planned mix started. */
    fun shouldReplan(plan: PlanInfo): Boolean = false
    /** Engine events, delivered on the engine's control thread (not the audio thread). */
    fun onEvent(event: EngineEvent)
}

sealed interface EngineEvent {
    data class TrackStart(val track: MixTrack, val prev: MixTrack?, val plan: PlanInfo?) : EngineEvent
    data class Planned(val plan: PlanInfo) : EngineEvent
    data class PlanCancelled(val plan: PlanInfo) : EngineEvent
    data class TrackEnd(val track: MixTrack) : EngineEvent
    data class Loading(val track: MixTrack) : EngineEvent
    data class LoadError(val track: MixTrack, val error: Throwable) : EngineEvent
    data class LoadSlow(val track: MixTrack) : EngineEvent
    data object BetterCandidate : EngineEvent
    data object StateChanged : EngineEvent
}

/** Immutable snapshot of a planned/running transition (times are engine-clock seconds). */
data class PlanInfo(
    val kind: String,            // "blend" | "cut"
    val variant: String,         // blend | long | drums | echo | reverb | filter
    val label: String,           // e.g. "Beatmatched 8-bar blend + bass swap"
    val outgoing: MixTrack,
    val incoming: MixTrack,
    val outDeck: Int,            // 0 = A, 1 = B
    val inDeck: Int,
    val bars: Int,               // L (blend length in bars, 0 for cuts)
    val exitBar: Int?,           // S
    val entryBar: Int,           // E
    val keyScore: Double,
    val rateOut: Double,
    val rateIn: Double,
    val tStart: Double,          // tS0: first audible change
    val tSwap: Double,           // tSw: bass swap / drop
    val tEnd: Double,
    val tFree: Double,
    val swapped: Boolean,
)

data class DeckSnapshot(
    val index: Int,
    val track: MixTrack?,
    val position: Double,        // seconds in the track's own timeline
    val rate: Double,            // playback rate (tempo factor)
    val low: Float, val mid: Float, val high: Float,   // EQ gains 0..1
    val filter: Float,           // 0 = open .. 1 = fully filtered (HPF or LPF)
    val fx: Float,               // echo/reverb send 0..1
    val fader: Float,            // 0..1
    val role: String,            // LIVE | CUED | MIXING IN | MIXING OUT | LOADED | IDLE
)

data class EngineSnapshot(
    val now: Double,
    val running: Boolean,
    val current: MixTrack?,
    val plan: PlanInfo?,
    val decks: List<DeckSnapshot>,
    val masterBpm: Double?,
    val busy: Boolean,
)

enum class SkipResult { IDLE, SKIPPING, FINISHING, QUEUED, MIXING }

/**
 * The engine. Construct with the output sample rate; the app's audio thread calls [render]
 * continuously (also while paused: it then outputs silence and the clock stops).
 * All other methods are thread-safe and may be called from any thread.
 */
interface MixEngine {
    val sampleRate: Int
    var settings: Settings
    fun start()
    fun pause()
    fun resume()
    val isRunning: Boolean
    fun setVolume(v: Float)
    /** "Mix now": transition at the next phrase. False if a transition is already running. */
    fun mixNow(): Boolean
    fun skip(): SkipResult
    /** Cancel a not-yet-started plan (settings/queue changed); a new one is built automatically. */
    fun replan()
    fun snapshot(): EngineSnapshot
    /** Fill [out] with [frames] interleaved stereo float frames (L,R,L,R...). Audio thread only. */
    fun render(out: FloatArray, frames: Int)
    /** Master output after the limiter, for visualisers and Listen Together. Called on the audio thread: be quick. */
    fun addOutputTap(tap: (FloatArray, Int) -> Unit)
    fun removeOutputTap(tap: (FloatArray, Int) -> Unit)
    /** Latest magnitude spectrum of the master output (64 log-spaced bands 0..1) for visualisers. */
    fun spectrum(): FloatArray
    fun release()
}

/** Analyser entry point (implemented in com.dropline.core.analysis). */
interface TrackAnalyzer {
    /** [mono] and [kWeighted] are 22050 Hz mono signals prepared exactly like web/analysis.js does. */
    fun analyze(mono: FloatArray, kWeighted: FloatArray, sampleRate: Int): Analysis
}
