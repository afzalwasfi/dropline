package com.dropline.core.engine

import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Full control flow (start / tick / async loads / skip) on fixtures, rendered offline with manual ticks. */
class ControlFlowTest {

    /** A tiny "app": a set list, Planner.chooseNext as pickNext, tracks leave the list when they start. */
    class SetRig(style: Style, val tracks: List<MixTrack>, pcm: Map<Long, Pcm>, seed: Int = 7) {
        val remaining = ArrayList(tracks)
        var allowPick = true
        val rnd = Random(seed)
        val hooks = object : FakeHooks({ m -> pcm.getValue(m.track.uid) }) {
            override fun onEvent(event: EngineEvent) {
                super.onEvent(event)
                if (event is EngineEvent.TrackStart) remaining.removeAll { it.track.uid == event.track.track.uid }
            }
        }
        lateinit var rig: OfflineRig
        init {
            hooks.register(*tracks.toTypedArray())
            hooks.picker = { cur ->
                if (!allowPick && cur != null) null
                else {
                    val cands = remaining.filter { cur == null || it.track.uid != cur.track.uid }.mapIndexed { i, m -> Candidate(m, m.a, i) }
                    Planner.chooseNext(cur?.a, cands, rig.engine.settings, rnd)?.item
                }
            }
            rig = OfflineRig(settings = Settings(style = style), hooks = hooks)
        }
        val engine get() = rig.engine
        val now get() = engine.debugNow
        fun starts() = hooks.events.filter { it.second is EngineEvent.TrackStart }.map { it.second as EngineEvent.TrackStart }

        /** Render with 50 ms ticks until [cond] or [maxSec]; returns true if the condition was met. */
        fun renderUntil(maxSec: Double, cond: () -> Boolean): Boolean {
            val end = now + maxSec
            while (now < end) {
                rig.render(0.05, tick = false)
                engine.tick()
                if (cond()) return true
            }
            return false
        }
    }

    private fun fixtureSet(n: Int): Pair<List<MixTrack>, Map<Long, Pcm>> {
        val names = listOf("summer", "animals", "levels", "genda", "lover")
        val pcms = HashMap<Long, Pcm>()
        val synth = HashMap<String, Pcm>()
        val list = (0 until n).map { i ->
            val name = names[i % names.size]
            val m = EngineFixtures.mix(name)
            pcms[m.track.uid] = if (EngineFixtures.hasAudio(name)) EngineFixtures.pcm(name) else synth.getOrPut(name) { EngineFixtures.synthForAnalysis(m.a, i) }
            m
        }
        return list to pcms
    }

    private fun startSet(style: Style = Style.HOOKS, n: Int = 4, blockNext: Boolean = false): SetRig {
        val (list, pcm) = fixtureSet(n)
        val s = SetRig(style, list.filter { EngineFixtures.hasAudio(it.track.title) }, pcm)
        s.allowPick = !blockNext
        s.engine.start()
        assertTrue(s.renderUntil(2.0) { s.starts().isNotEmpty() }, "first track did not start")
        return s
    }

    private fun nextSwapAfter(s: SetRig, t: Double, maxSec: Double): Double? {
        val count = s.starts().size
        if (!s.renderUntil(maxSec) { s.starts().size > count }) return null
        return s.starts().last().plan?.tSwap ?: s.now
    }

    @Test
    fun skipWithNoPlan() {
        val s = startSet(blockNext = true)
        s.renderUntil(8.0) { false }
        assertEquals(null, s.engine.debugPlan)
        val t = s.now
        assertEquals(SkipResult.SKIPPING, s.engine.skip())
        s.allowPick = true
        val sw = nextSwapAfter(s, t, 10.0)
        assertNotNull(sw)
        val plan = s.starts().last().plan!!
        println("skip/no plan: swap after ${"%.2f".format(sw - t)} s via '${plan.label}'")
        assertTrue(sw - t < 5.0, "took ${sw - t} s")
        assertTrue(plan.label.startsWith("Skip"))
    }

    @Test
    fun skipWithPlanNotStarted() {
        val s = startSet()
        s.renderUntil(5.0) { false }
        val p = s.engine.debugPlan
        assertNotNull(p)
        assertTrue(s.now < p.firstEventTime - 1)
        val t = s.now
        assertEquals(SkipResult.SKIPPING, s.engine.skip())
        assertTrue(s.hooks.events.any { it.second is EngineEvent.PlanCancelled })
        val sw = nextSwapAfter(s, t, 10.0)
        assertNotNull(sw)
        println("skip/plan not started: swap after ${"%.2f".format(sw - t)} s via '${s.starts().last().plan!!.label}'")
        assertTrue(sw - t < 5.0, "took ${sw - t} s")
        // while that skip cut is running, a second skip reports MIXING
    }

    @Test
    fun skipDuringBlendFinishesEarly() {
        val s = startSet()
        assertTrue(s.renderUntil(60.0) { val p = s.engine.debugPlan; p != null && p.kind == "blend" && s.now > p.tS0 + 3 })
        val p = s.engine.debugPlan!!
        val oldSw = p.tSw
        val t = s.now
        assertEquals(SkipResult.FINISHING, s.engine.skip())
        val beat = 60 / (p.outgoing.a.bpm * p.outDeck.rateAt(t))
        println("skip/blend underway: swap moved ${"%.2f".format(oldSw - t)} s -> ${"%.2f".format(p.tSw - t)} s (beat ${"%.3f".format(beat)} s), label '${p.label}'")
        assertTrue(p.tSw - t <= 0.35 + beat + 0.05, "swap not on the next beat")
        assertTrue(p.label.endsWith("sped up"))
        val sw = nextSwapAfter(s, t, 6.0)
        assertNotNull(sw)
        assertTrue(sw - t < 4.0)
    }

    @Test
    fun skipJustAfterSwapIsQueued() {
        val s = startSet()
        assertTrue(s.renderUntil(70.0) { val p = s.engine.debugPlan; p != null && p.swapped })
        s.renderUntil(0.5) { false }
        val p = s.engine.debugPlan!!
        val t = s.now
        assertEquals(SkipResult.QUEUED, s.engine.skip())
        // the old song's tail is cut short (JS: faded out by now + 0.3, deck free at now + 0.35)
        assertTrue(p.tFree <= t + 0.36, "tail not cut: tFree ${p.tFree - t}")
        val sw = nextSwapAfter(s, t, 12.0)
        assertNotNull(sw)
        println("skip/just swapped: QUEUED, next swap ${"%.2f".format(sw - t)} s after the skip via '${s.starts().last().plan!!.label}' (JS browser: 6.2 s)")
        assertTrue(sw - t < 7.0)
        assertTrue(s.starts().last().plan!!.label.startsWith("Skip"))
    }

    @Test
    fun skipWhileCutIsRunningReportsMixing() {
        val s = startSet()
        s.renderUntil(5.0) { false }
        assertEquals(SkipResult.SKIPPING, s.engine.skip())
        assertTrue(s.renderUntil(10.0) { val p = s.engine.debugPlan; p != null && p.kind == "cut" && s.now >= p.firstEventTime && s.now < p.tSw })
        assertEquals(SkipResult.MIXING, s.engine.skip())
    }

    // ------------------------------------------------------------------ 10-track set
    private fun simulate(style: Style): Pair<List<Double>, Double> {
        val (list, pcm) = fixtureSet(10)
        val s = SetRig(style, list, pcm, seed = 11)
        s.engine.start()
        val out = s.rig.out
        var minRms = Double.MAX_VALUE
        var acc = 0.0; var cnt = 0
        var started = false
        // render until the set is exhausted and the last track has played its window
        var lastStartCount = 0
        var lastChange = 0.0
        while (s.now < 900) {
            s.rig.render(0.05) { buf, n ->
                if (!started) return@render
                for (i in 0 until 2 * n) acc += buf[i].toDouble() * buf[i]
                cnt += 2 * n
                if (cnt >= 2 * 44100) { minRms = minOf(minRms, sqrt(acc / cnt)); acc = 0.0; cnt = 0 }
            }
            s.engine.tick()
            val st = s.starts().size
            if (st > 0 && !started) { started = true; acc = 0.0; cnt = 0; s.rig.render(1.0) } // skip the 0.12 s start + fade-in
            if (st != lastStartCount) { lastStartCount = st; lastChange = s.now }
            if (s.remaining.isEmpty() && s.now > lastChange + 25) break
        }
        val starts = s.starts()
        val swaps = listOf(starts.first().let { s.hooks.events.first { e -> e.second === it }.first }) + starts.drop(1).map { it.plan!!.tSwap }
        val labels = starts.drop(1).map { it.plan!!.label }
        val gaps = swaps.zipWithNext { a, b -> b - a }
        println("$style: ${starts.size} tracks, swap-to-swap ${gaps.map { "%.1f".format(it) }} s")
        println("   transitions: $labels")
        println("   quietest 1 s window: ${"%.1f".format(20 * kotlin.math.log10(minRms))} dBFS")
        assertEquals(10, starts.size, "not every track played")
        return gaps to minRms
    }

    @Test
    fun tenTrackSetHookParty() {
        val (gaps, minRms) = simulate(Style.HOOKS)
        assertTrue(gaps.all { it in 39.0..51.0 }, "gaps $gaps")
        assertTrue(20 * kotlin.math.log10(minRms) > -40, "went silent")
    }

    @Test
    fun tenTrackSetFullEnergy() {
        val (gaps, minRms) = simulate(Style.ENERGY)
        val inWindow = gaps.count { it in 29.0..41.0 }
        assertTrue(inWindow >= gaps.size - 1, "gaps $gaps")
        assertTrue(20 * kotlin.math.log10(minRms) > -40, "went silent")
    }
}
