package com.dropline.core.model

import kotlinx.serialization.Serializable

/**
 * Result of analysing one track. Field-for-field mirror of what web/analyzer-worker.js returns
 * (ANALYSIS_VERSION 8), so the Kotlin analyser can be checked against the JS one and the
 * engine/planner port can follow the JS code line by line.
 *
 * Times are seconds in the track's own timeline (playback rate 1).
 */
@Serializable
data class Analysis(
    val version: Int = ANALYSIS_VERSION,
    val duration: Double,
    val sr: Int,
    val bpm: Double,
    val beats: DoubleArray,              // beat times (s)
    val downbeatPhase: Int,              // index into beats of the first downbeat
    val nBars: Int,
    val barTimes: DoubleArray,           // nBars + 1 entries
    val phraseOffset: Int,
    val barEnergy: FloatArray,           // dB relative to the loud bars (<= 0, >= -40)
    val barLow: FloatArray,
    val intense: IntArray,               // 0/1 per bar
    val sections: List<Section>,
    val hookBar: Int,
    val entryBar: Int,
    val outroBar: Int,
    val firstMusicBar: Int,
    val lastMusicBar: Int,
    val key: KeyInfo,
    val lufs: Double,
    val lufsMain: Double,
    val peak: Double,
    val barLufs: FloatArray,             // K-weighted loudness per bar (LUFS-ish)
    val gainDb: Double,                  // trim to apply so main sections sit at -13 LUFS
    val energy: Double,                  // 0..1 overall energy score (set ordering)
    val conf: Conf,
    val wave: ByteArray,                 // 3 bytes per frame (low, mid, high) 0..255 (read with `and 0xFF`)
    val waveFps: Double,
    val ms: Long = 0,
) {
    companion object { const val ANALYSIS_VERSION = 8 }
}

@Serializable
data class Section(
    val start: Int,
    val end: Int,
    val label: String,                   // hook | intro | outro | chorus | drive | break | verse
    val energy: Double,
    val intense: Double,
    val rep: Double,
    val hook: Double,
)

@Serializable
data class KeyInfo(
    val pc: Int,                         // 0 = C .. 11 = B
    val mode: String,                    // "major" | "minor"
    val name: String,                    // e.g. "Ab", "F#m"
    val camelot: String,                 // e.g. "4B"
    val num: Int,
    val letter: String,                  // "A" (minor) | "B" (major)
    val conf: Double,
)

@Serializable
data class Conf(
    val beat: Double,
    val clarity: Double,
    val downbeat: Double,
    val validFrac: Double,
    val quantized: Boolean,
    val spreadMs: Int,
)
