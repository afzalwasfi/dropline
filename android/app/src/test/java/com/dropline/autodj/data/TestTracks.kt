package com.dropline.autodj.data

import com.dropline.core.engine.Planner
import com.dropline.core.model.Analysis
import com.dropline.core.model.Conf
import com.dropline.core.model.KeyInfo
import com.dropline.core.model.Pcm
import com.dropline.core.model.Section
import kotlin.math.PI
import kotlin.math.sin

/** Synthetic analyses (exact beat grid) + matching PCM for JVM tests. */
object TestTracks {
    private val NAMES = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    fun analysis(bpm: Double = 124.0, bars: Int = 96, keyPc: Int = 9, mode: String = "minor", energy: Double = 0.7, hookBar: Int = 32, lead: Double = 0.5): Analysis {
        val beat = 60 / bpm
        val nBeats = bars * 4
        val dur = lead + nBeats * beat + 2.0
        val cam = Planner.camelotOf(keyPc, mode)
        return Analysis(
            duration = dur, sr = 22050, bpm = bpm,
            beats = DoubleArray(nBeats) { lead + it * beat }, downbeatPhase = 0, nBars = bars,
            barTimes = DoubleArray(bars + 1) { lead + it * 4 * beat }, phraseOffset = 0,
            barEnergy = FloatArray(bars), barLow = FloatArray(bars), intense = IntArray(bars) { 1 },
            sections = (0 until bars step 8).map { s -> Section(s, minOf(bars, s + 8), if (s == hookBar) "hook" else "verse", -2.0, 0.5, 0.5, 0.5) },
            hookBar = hookBar, entryBar = 8, outroBar = bars - 8, firstMusicBar = 0, lastMusicBar = bars - 1,
            key = KeyInfo(keyPc, mode, NAMES[keyPc] + if (mode == "minor") "m" else "", "${cam.num}${cam.letter}", cam.num, cam.letter.toString(), 0.9),
            lufs = -14.0, lufsMain = -14.0, peak = 0.9, barLufs = FloatArray(bars) { -14f }, gainDb = 0.0, energy = energy,
            conf = Conf(0.95, 0.8, 1.0, 1.0, true, 5), wave = ByteArray(30), waveFps = 10.0,
        )
    }

    fun pcm(sampleRate: Int, seconds: Double, freq: Double = 110.0): Pcm {
        val n = (seconds * sampleRate).toInt()
        val d = ShortArray(n * 2)
        for (i in 0 until n) {
            val v = (0.2 * sin(2 * PI * freq * i / sampleRate) * 32767).toInt().toShort()
            d[2 * i] = v; d[2 * i + 1] = v
        }
        return Pcm(sampleRate, d)
    }
}
