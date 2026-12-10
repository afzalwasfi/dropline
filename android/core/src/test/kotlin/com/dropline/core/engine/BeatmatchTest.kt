package com.dropline.core.engine

import com.dropline.core.model.MixTrack
import com.dropline.core.model.Track
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Synthetic kick tracks with exact beat grids: the beatmatched blend must keep kicks aligned. */
class BeatmatchTest {
    private fun onsetTimes(x: FloatArray, n: Int, sr: Int, thr: Float = 0.3f): List<Double> {
        val res = ArrayList<Double>()
        var quiet = 0
        for (i in 1 until n) {
            val v = abs(x[i])
            if (v > thr && quiet > sr / 10) {
                // linear interpolation of the threshold crossing
                val p = abs(x[i - 1])
                res.add((i - 1 + (thr - p) / (v - p)).toDouble() / sr)
                quiet = 0
            } else if (v > thr) quiet = 0 else quiet++
        }
        return res
    }

    /** web/mixtest.html lagMs: low-band onset envelope (hop 128) cross-correlation per bar. */
    private fun envelope(x: FloatArray, n: Int, sr: Int, hop: Int): DoubleArray {
        val m = n / hop
        val env = DoubleArray(m); val rise = DoubleArray(m)
        val al = exp(-2 * PI * 150 / sr); val asm = exp(-1 / (0.004 * sr))
        var l1 = 0.0; var l2 = 0.0; var p = 0.0
        for (i in 0 until m) {
            for (j in 0 until hop) { l1 = al * l1 + (1 - al) * x[i * hop + j]; l2 = al * l2 + (1 - al) * l1; p = asm * p + (1 - asm) * l2 * l2 }
            env[i] = sqrt(p)
        }
        for (i in 3 until m) rise[i] = max(0.0, env[i] - env[i - 3])
        return rise
    }

    private fun lagMs(e1: DoubleArray, e2: DoubleArray, fps: Double, t0: Double, t1: Double, maxLagMs: Double = 60.0): Double {
        val i0 = (t0 * fps).toInt(); val i1 = (t1 * fps).toInt(); val lmax = Math.ceil(maxLagMs / 1000 * fps).toInt()
        var best = 0; var bs = Double.NEGATIVE_INFINITY
        for (l in -lmax..lmax) {
            var s = 0.0
            for (i in i0 until i1) { val j = i + l; if (j >= 0 && j < e2.size) s += e1[i] * e2[j] }
            if (s > bs) { bs = s; best = l }
        }
        return Math.round(best / fps * 1000 * 10) / 10.0
    }

    private fun run(bpmA: Double, bpmB: Double, harmonic: Boolean = true, sr: Int = 44100, expectL: Int? = null) {
        val (aA, pA) = EngineFixtures.synthTrack(bpmA, 64, seed = 1, sr = sr)
        val (aB, pB) = EngineFixtures.synthTrack(bpmB, 64, seed = 2, sr = sr)
        val A = MixTrack(Track(1, "A"), aA); val B = MixTrack(Track(2, "B"), aB)
        val rig = OfflineRig(settings = Settings(style = Style.HOOKS, harmonic = harmonic), sr = sr)
        rig.setCurrent(A, pA, aA.hookBar)
        val plan = rig.engine.debugBuildPlan(B, pB, install = false)
        assertNotNull(plan, rig.engine.why)
        assertEquals("blend", plan.kind)
        val total = plan.tEnd + 4
        rig.enableCapture(total)
        rig.render(total)
        val sr = rig.sr
        val oa = onsetTimes(rig.deckTrim[0], rig.len, sr).filter { it >= plan.tS0 - 0.01 && it <= plan.tEnd + 0.01 }
        val ob = onsetTimes(rig.deckTrim[1], rig.len, sr).filter { it >= plan.tS0 - 0.01 && it <= plan.tEnd + 0.01 }
        var worst = 0.0
        for (t in ob) {
            val near = oa.minBy { abs(it - t) }
            worst = max(worst, abs(near - t))
        }
        // JS-style per-bar lag (hop 32 for finer resolution than the 2.9 ms of hop 128)
        val hop = 32
        val ea = envelope(rig.deckTrim[0], rig.len, sr, hop); val eb = envelope(rig.deckTrim[1], rig.len, sr, hop)
        val fps = sr.toDouble() / hop
        val barSec = (plan.tSw - plan.tS0) / plan.L
        val lags = ArrayList<Double>()
        var t = plan.tS0
        while (t + barSec <= plan.tEnd + 0.01) { lags.add(lagMs(ea, eb, fps, t, t + barSec)); t += barSec }
        if (expectL != null) assertEquals(expectL, plan.L)
        println("$bpmA -> $bpmB @ $sr Hz: ${plan.label} L=${plan.L} rOut=${"%.4f".format(plan.rOut)} rIn=${"%.4f".format(plan.rIn)} kicksB=${ob.size} worstOnsetDiff=${"%.3f".format(worst * 1000)} ms lagsMs=$lags")
        assertTrue(ob.size >= (4 * (plan.L + plan.F) * plan.tm.k).toInt() - 1, "too few kicks detected: ${ob.size}")
        assertTrue(worst < 0.001, "kicks drift ${worst * 1000} ms")
        assertTrue(lags.all { abs(it) <= 1.0 }, "lags $lags")
    }

    @Test fun blend124to128() = run(124.0, 128.0)
    @Test fun blend128to122() = run(128.0, 122.0)
    @Test fun blend120to128LongGlide() = run(120.0, 128.0)
    @Test fun eightBarBlendNoHarmonicRule() = run(124.0, 128.0, harmonic = false, expectL = 8)
    @Test fun halfTimeIncoming() = run(128.0, 65.0, harmonic = false) // k = 2: two incoming beats per outgoing beat
    @Test fun blendAt48k() = run(124.0, 128.0, harmonic = false, sr = 48000, expectL = 8)
}
