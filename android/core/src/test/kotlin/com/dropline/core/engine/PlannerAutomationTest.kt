package com.dropline.core.engine

import com.dropline.core.engine.EngineFixtures.analysis
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlannerAutomationTest {
    // ------------------------------------------------------------------ Automation (AudioParam semantics)
    @Test
    fun linearAndExponentialRamps() {
        val p = Automation(0.0)
        p.setValueAtTime(1.0, 1.0)
        p.linearRampToValueAtTime(3.0, 3.0)
        p.exponentialRampToValueAtTime(30.0, 4.0)
        assertEquals(0.0, p.valueAt(0.5))
        assertEquals(1.0, p.valueAt(1.0))
        assertEquals(2.0, p.valueAt(2.0), 1e-12)
        assertEquals(3.0, p.valueAt(3.0), 1e-12)
        assertEquals(3.0 * Math.pow(10.0, 0.5), p.valueAt(3.5), 1e-9)
        assertEquals(30.0, p.valueAt(10.0))
    }

    @Test
    fun cancelAndHoldTruncatesRampInFlight() {
        val p = Automation(0.0)
        p.setValueAtTime(0.0, 0.0)
        p.linearRampToValueAtTime(10.0, 10.0)
        p.setValueAtTime(5.0, 12.0)
        p.cancelAndHoldAtTime(4.0)
        assertEquals(4.0, p.valueAt(4.0), 1e-12)
        assertEquals(4.0, p.valueAt(20.0), 1e-12)
        p.linearRampToValueAtTime(0.0, 5.0)
        assertEquals(2.0, p.valueAt(4.5), 1e-12)
    }

    @Test
    fun cancelAndHoldWithoutRampFollowsSpec() {
        // discriminating spec case: the new ramp starts at the last remaining event (t = 1), not at t = 5
        val p = Automation(0.0)
        p.setValueAtTime(2.0, 1.0)
        p.setValueAtTime(2.0, 10.0)
        p.cancelAndHoldAtTime(5.0)
        assertEquals(2.0, p.valueAt(5.0))
        p.linearRampToValueAtTime(7.0, 6.0)
        assertEquals(2.0 + 5.0 * 4 / 5, p.valueAt(5.0), 1e-12)
    }

    @Test
    fun orderingAndReplacement() {
        val p = Automation(0.0)
        p.setValueAtTime(1.0, 1.0)
        p.setValueAtTime(2.0, 1.0) // same type & time replaces
        assertEquals(1, p.eventCount)
        assertEquals(2.0, p.valueAt(1.0))
        p.linearRampToValueAtTime(4.0, 2.0)
        p.cancelScheduledValues(1.5)
        assertEquals(2.0, p.valueAt(3.0))
        // ramp without a previous event starts at the current time/value
        val q = Automation(5.0)
        q.render(1.0)
        q.linearRampToValueAtTime(7.0, 3.0)
        assertEquals(6.0, q.valueAt(2.0), 1e-12)
    }

    @Test
    fun biquadButterworthResponse() {
        val sr = 44100
        val lp = Biquad(sr, false, 1000.0)
        // steady-state gain at the cutoff of a Butterworth section = -3 dB
        val n = 44100
        val l = DoubleArray(n) { Math.sin(2 * Math.PI * 1000 * it / sr) }
        val r = l.copyOf()
        lp.process(l, r, n)
        var pk = 0.0
        for (i in n / 2 until n) pk = maxOf(pk, abs(l[i]))
        assertEquals(Math.sqrt(0.5), pk, 0.01)
    }

    @Test
    fun isolatorMatchesTheJsNodeGraph() {
        // fused isolator == the literal Web Audio graph (8 Butterworth sections), any gain setting
        val sr = 44100
        val rnd = java.util.Random(3)
        val n = 32 * 400
        val x = DoubleArray(n) { rnd.nextGaussian() * 0.3 }
        val iso = Isolator(sr)
        val got = x.copyOf()
        val gains = doubleArrayOf(1.0, 0.0, 0.62)
        for (b in 0 until n / 32) {
            val blk = got.copyOfRange(b * 32, b * 32 + 32)
            iso.process(blk, 32, gains[0], gains[0], gains[1] + 1.0, gains[1] + 1.0, gains[2], gains[2], true)
            System.arraycopy(blk, 0, got, b * 32, 32)
        }
        fun chain(vararg f: Biquad): DoubleArray { val l = x.copyOf(); val r = x.copyOf(); for (q in f) q.process(l, r, n); return l }
        val low = chain(Biquad(sr, false, 220.0), Biquad(sr, false, 220.0))
        val mid = chain(Biquad(sr, true, 220.0), Biquad(sr, true, 220.0), Biquad(sr, false, Isolator.XO_HIGH), Biquad(sr, false, Isolator.XO_HIGH))
        val high = chain(Biquad(sr, true, Isolator.XO_HIGH), Biquad(sr, true, Isolator.XO_HIGH))
        var err = 0.0
        for (i in 0 until n) err = maxOf(err, abs(got[i] - (low[i] * gains[0] + mid[i] * (gains[1] + 1.0) + high[i] * gains[2])))
        assertTrue(err < 1e-7, "isolator error $err")
    }

    // ------------------------------------------------------------------ Planner vs JS
    @Test
    fun plannerBasics() {
        val tm = Planner.tempoMatch(126.0, 128.0)
        assertTrue(tm.ok); assertEquals(1.0, tm.q)
        assertEquals(2.0, Planner.tempoMatch(128.0, 64.5).q)
        assertEquals(1.0, Planner.camelotCompat(Planner.Camelot(8, 'A'), Planner.Camelot(8, 'A')))
        val summer = analysis("summer"); val animals = analysis("animals"); val levels = analysis("levels")
        assertEquals(48, Planner.entryBarFor(animals, Style.HOOKS))
        assertEquals(32, Planner.entryBarFor(summer, Style.HOOKS))
        // Summer from its hook (bar 32): swap 24 bars (45.0 s) later
        val sS = Planner.chooseExitBar(summer, Style.HOOKS, 32, 32 + 4 + 8, 4)
        assertEquals(56, sS)
        val sL = Planner.chooseExitBar(levels, Style.HOOKS, 11, 11 + 4 + 4, 4)
        assertEquals(35, sL)
        println("keyScore levels->summer = ${Planner.keyScore(levels.key, summer.key, 12 * kotlin.math.log2(Math.exp(-tm.d)))}")
        assertTrue(Planner.keyScore(levels.key, summer.key, 12 * kotlin.math.log2(Math.exp(-tm.d))) < 0.42)
    }
}
