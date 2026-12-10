package com.dropline.core.engine

import com.dropline.core.engine.EngineFixtures.db
import com.dropline.core.engine.EngineFixtures.lowpass
import com.dropline.core.engine.EngineFixtures.median
import com.dropline.core.engine.EngineFixtures.pct
import com.dropline.core.engine.EngineFixtures.r1
import com.dropline.core.engine.EngineFixtures.smooth
import com.dropline.core.engine.EngineFixtures.winPow
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import com.dropline.core.model.Track
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real fixtures, rendered offline exactly like web/smoothtest.html: deck A plays from its hook at
 * t = 0.05 s, the plan into B is built at t = 0, and the transition is measured on mono taps.
 */
class TransitionTest {
    data class Metrics(
        val label: String, val kind: String, val S: Int?, val E: Int, val L: Int,
        val playSec: Double, val mixSec: Double,
        val before: Double, val after: Double, val bump: Double, val dip: Double,
        val bassBump: Double, val bassDip: Double, val grBefore: Double, val grDuring: Double, val grMax: Double,
        val jump: Double, val vocalClash: Double, val clickRatio: Double,
    )

    private fun measure(aName: String, bName: String, style: Style, variant: String? = null): Metrics =
        measure(EngineFixtures.mix(aName), EngineFixtures.pcm(aName), EngineFixtures.mix(bName), EngineFixtures.pcm(bName), style, variant)

    private fun measure(A: MixTrack, pA: Pcm, B: MixTrack, pB: Pcm, style: Style, variant: String? = null): Metrics {
        val rig = OfflineRig(settings = Settings(style = style))
        rig.engine.debugVariant = variant
        val startBar = max(0, A.a.hookBar)
        rig.setCurrent(A, pA, startBar)
        val plan = rig.engine.debugBuildPlan(B, pB, install = false)
        assertNotNull(plan, "no plan: ${rig.engine.why}")
        val total = 140.0
        rig.enableCapture(total)
        rig.render(total)
        val sr = rig.sr
        val W = Math.round(sr * 0.1).toInt()
        val bus = winPow(rig.bus.copyOf(rig.len), W); val lim = winPow(rig.lim.copyOf(rig.len), W)
        val bass = winPow(lowpass(rig.bus.copyOf(rig.len), 120.0), W)
        fun band(x: FloatArray): FloatArray {
            val h = Biquad(sr, true, 300.0, 1.0); val l = Biquad(sr, false, 3000.0, 1.0)
            val a = DoubleArray(x.size) { x[it].toDouble() }; val b = a.copyOf()
            h.process(a, b, a.size); l.process(a, b, a.size)
            return FloatArray(a.size) { a[it].toFloat() }
        }
        val dA = plan.outDeck.index; val dB = plan.inDeck.index
        val mA = winPow(band(rig.deckFader[dA].copyOf(rig.len)), W); val mB = winPow(band(rig.deckFader[dB].copyOf(rig.len)), W)
        val L = smooth(bus, 4); val LB = smooth(bass, 4)
        fun idx(t: Double) = maxOf(0, minOf(L.size - 1, Math.round(t * 10).toInt()))
        val tA = plan.tS0
        val tZ = if (plan.kind == "blend") plan.tEnd + 0.5 else plan.tSw + 1.5
        fun range(t0: Double, t1: Double, f: (Int) -> Double) = (idx(t0)..idx(t1)).map(f)
        val before = range(tA - 10, tA - 0.5) { db(L[it]) }; val after = range(tZ + 1, tZ + 10) { db(L[it]) }; val during = range(tA, tZ) { db(L[it]) }
        val base = max(median(before), median(after)); val baseLo = minOf(median(before), median(after))
        val bB = range(tA - 10, tA - 0.5) { db(LB[it]) }; val bA = range(tZ + 1, tZ + 10) { db(LB[it]) }; val bD = range(tA, tZ) { db(LB[it]) }
        val gr = { i: Int -> db(bus[i]) - db(lim[i]) }
        val step = { i: Int -> abs(db(bus[i]) - db(bus[i - 1])) }
        val stepsOut = range(tA - 10, tA - 0.5, step) + range(tZ + 1, tZ + 10, step)
        val soloA = median(range(tA - 10, tA - 0.5) { db(mA[it]) }); val soloB = median(range(tZ + 1, tZ + 10) { db(mB[it]) })
        var clash = 0.0
        for (i in idx(tA)..idx(tZ)) { val a = db(mA[i]); val b = db(mB[i]); if (a > soloA - 10 && b > soloB - 10 && abs(a - b) < 8) clash += 0.1 }
        // clicks: largest |2nd difference| of the final output inside the transition vs. the music around it
        val y = rig.lim
        fun maxD2(t0: Double, t1: Double): Double {
            var m = 0.0
            for (i in maxOf(2, (t0 * sr).toInt()) until minOf(rig.len, (t1 * sr).toInt())) m = max(m, abs(y[i] - 2 * y[i - 1] + y[i - 2]).toDouble())
            return m
        }
        val clickRatio = maxD2(tA, tZ) / max(maxD2(tA - 20, tA - 0.5), maxD2(tZ + 0.5, tZ + 20))
        return Metrics(
            plan.label, plan.kind + "/" + plan.variant, plan.S, plan.E, plan.L,
            r1(plan.tSw - 0.05), r1(plan.tEnd - plan.tS0),
            r1(median(before)), r1(median(after)), r1(during.max() - base), r1(baseLo - during.min()),
            r1(bD.max() - max(median(bB), median(bA))), r1(minOf(median(bB), median(bA)) - bD.min()),
            r1(median(range(tA - 10, tA - 0.5, gr))), r1(median(range(tA, tZ, gr))), r1(range(tA, tZ, gr).max()),
            r1(range(tA, tZ, step).max() - pct(stepsOut, 0.95)), r1(clash), Math.round(clickRatio * 100) / 100.0,
        )
    }

    @Test
    fun summerToAnimalsMatchesJs() {
        val m = measure("summer", "animals", Style.HOOKS)
        println("Summer->Animals: $m")
        println("  JS reference : label=Beatmatched 8-bar blend + bass swap playSec=45.0 mixSec=22.5 level=-17.6/-16.2 bump=0.8 dip=2.3 bassBump=0.5 bassDip=2.4 gr=-1.2/-1.2/0.6 jump=10.9 vocalClash=3.3")
        assertEquals("Beatmatched 8-bar blend + bass swap", m.label)
        assertEquals("blend/blend", m.kind)
        assertEquals(56, m.S); assertEquals(48, m.E)
        assertEquals(45.0, m.playSec, 0.15)
        assertEquals(22.5, m.mixSec, 0.15)
        assertEquals(-17.6, m.before, 1.0); assertEquals(-16.2, m.after, 1.0)
        assertTrue(m.bump <= 2.0, "bump ${m.bump}")
        assertTrue(m.dip <= 4.0, "dip ${m.dip}")
        assertTrue(m.bassBump <= 2.0, "bassBump ${m.bassBump}")
        assertTrue(m.bassDip <= 5.0, "bassDip ${m.bassDip}")
        assertTrue(m.clickRatio < 1.5, "clicks ${m.clickRatio}")
    }

    @Test
    fun levelsToSummerMatchesJs() {
        val m = measure("levels", "summer", Style.HOOKS)
        println("Levels->Summer: $m")
        println("  JS reference : label=Drum-only blend (key clash avoided) playSec~45.6")
        assertEquals("Drum-only blend (key clash avoided)", m.label)
        assertEquals("blend/drums", m.kind)
        assertEquals(35, m.S); assertEquals(32, m.E); assertEquals(4, m.L)
        assertEquals(45.6, m.playSec, 0.2)
        assertTrue(m.clickRatio < 1.5, "clicks ${m.clickRatio}")
    }

    @Test
    fun otherPairsAndCutsReport() {
        for ((a, b, st, v) in listOf(
            listOf("animals", "levels", "hooks", null), listOf("summer", "animals", "energy", null),
            listOf("levels", "animals", "hooks", null),
            listOf("summer", "levels", "hooks", null),
        )) {
            val m = measure(a!!, b!!, Style.of(st!!), v)
            println("$a->$b [$st]: $m")
            assertTrue(m.clickRatio < 2.0, "clicks ${m.clickRatio}")
        }
    }

    @Test
    fun cutsAreClean() {
        // tempo jump (128 -> 100 BPM, no blend possible): every cut variant
        val (aB, pB) = EngineFixtures.synthTrack(100.0, 80, seed = 3)
        val B = MixTrack(Track(500, "synth100"), aB)
        for (v in listOf("echo", "reverb", "filter")) {
            val m = measure(EngineFixtures.mix("summer"), EngineFixtures.pcm("summer"), B, pB, Style.HOOKS, v)
            println("summer->synth100 cut/$v: $m")
            assertEquals("cut/$v", m.kind)
            assertTrue(m.clickRatio < 1.5, "clicks ${m.clickRatio}")
        }
    }
}
