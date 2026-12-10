package com.dropline.core.engine

import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReverbAndEdgeCaseTest {
    @Test
    fun convolverEqualsDirectConvolution() {
        val sr = 44100
        val rev = Reverb(sr)
        val ir = Reverb.makeIR(sr, 3.4, Random(0x5eed))
        val scale = Reverb.normalizationScale(ir, sr)
        println("IR ${ir[0].size} samples, normalisation scale ${"%.5f".format(scale)}")
        val len = ir[0].size
        val total = 10_000 + len + 2048
        val impulses = listOf(Triple(100, 1.0, 0.5), Triple(10_000, -0.3, 0.8), Triple(10_037, 0.2, -0.2))
        val outL = DoubleArray(total); val outR = DoubleArray(total)
        val inL = DoubleArray(32); val inR = DoubleArray(32)
        val oL = DoubleArray(32); val oR = DoubleArray(32)
        var t = 0
        while (t + 32 <= total) {
            inL.fill(0.0); inR.fill(0.0); oL.fill(0.0); oR.fill(0.0)
            for ((at, l, r) in impulses) if (at in t until t + 32) { inL[at - t] = l; inR[at - t] = r }
            rev.process(inL, inR, oL, oR, 32, 1.0)
            System.arraycopy(oL, 0, outL, t, 32); System.arraycopy(oR, 0, outR, t, 32)
            t += 32
        }
        var err = 0.0; var peak = 0.0
        for (n in 0 until t) {
            var eL = 0.0; var eR = 0.0
            for ((at, l, r) in impulses) {
                val k = n - at - 256 // 256-sample convolver latency
                if (k in 0 until len) { eL += l * ir[0][k] * scale; eR += r * ir[1][k] * scale }
            }
            err = max(err, max(abs(outL[n] - eL), abs(outR[n] - eR)))
            peak = max(peak, max(abs(eL), abs(eR)))
        }
        println("convolver max error ${"%.3g".format(err)} (peak ${"%.3g".format(peak)})")
        assertTrue(peak > 0.001)
        // cost of the convolver alone while active (stereo, continuous input)
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val noise = java.util.Random(1)
        repeat(2) { rep ->
            val c0 = mx.currentThreadCpuTime
            var worst = 0L
            for (b in 0 until 10 * sr / 32) {
                for (i in 0 until 32) { inL[i] = noise.nextGaussian() * 0.1; inR[i] = noise.nextGaussian() * 0.1 }
                val w0 = System.nanoTime()
                rev.process(inL, inR, oL, oR, 32, 1.0)
                worst = max(worst, System.nanoTime() - w0)
            }
            println("reverb active: ${"%.3f".format((mx.currentThreadCpuTime - c0) / 1e9)} s CPU per 10 s of audio, slowest 32-frame call ${"%.2f".format(worst / 1e6)} ms (run $rep)")
        }
        assertTrue(err < 1e-9 * max(1.0, peak), "convolution error $err")
    }

    private fun rig(names: List<String>): Pair<ControlFlowTestAccess, List<MixTrack>> {
        val pcms = HashMap<Long, Pcm>()
        val list = names.map { n -> EngineFixtures.mix(n).also { pcms[it.track.uid] = EngineFixtures.pcm(n) } }
        return ControlFlowTestAccess(list, pcms) to list
    }

    /** Minimal set rig (pick in order, tracks leave the list when they start). */
    class ControlFlowTestAccess(tracks: List<MixTrack>, pcm: Map<Long, Pcm>) {
        val remaining = ArrayList(tracks)
        var allowNext = true
        var failLoads = 0
        val hooks = object : FakeHooks({ m -> pcm.getValue(m.track.uid) }) {
            override suspend fun loadBuffer(track: com.dropline.core.model.Track): Pcm {
                if (failLoads > 0) { failLoads--; throw IllegalStateException("decode failed") }
                return super.loadBuffer(track)
            }
            override fun onEvent(event: EngineEvent) {
                super.onEvent(event)
                if (event is EngineEvent.TrackStart) remaining.removeAll { it.track.uid == event.track.track.uid }
            }
        }
        val rig: OfflineRig
        init {
            hooks.register(*tracks.toTypedArray())
            hooks.picker = { cur -> if (cur != null && !allowNext) null else remaining.firstOrNull { cur == null || it.track.uid != cur.track.uid } }
            rig = OfflineRig(settings = Settings(style = Style.HOOKS), hooks = hooks)
        }
        val now get() = rig.engine.debugNow
        fun renderUntil(maxSec: Double, cond: () -> Boolean): Boolean {
            val end = now + maxSec
            while (now < end) { rig.render(0.05); rig.engine.tick(); if (cond()) return true }
            return false
        }
        fun events() = hooks.events.map { it.second }
    }

    @Test
    fun loadErrorBacksOffAndRetries() {
        val (s, _) = rig(listOf("summer", "animals"))
        s.failLoads = 1
        s.rig.engine.start()
        assertTrue(s.renderUntil(10.0) { s.events().any { it is EngineEvent.TrackStart } }, "no retry after the failed load")
        val errAt = s.hooks.events.first { it.second is EngineEvent.LoadError }.first
        val startAt = s.hooks.events.first { it.second is EngineEvent.TrackStart }.first
        println("first load failed at ${"%.2f".format(errAt)} s, retried and started at ${"%.2f".format(startAt)} s")
        assertTrue(startAt - errAt >= 1.9, "no back-off")
    }

    @Test
    fun lateNextTrackGetsQuickFilterFadeAndEmptyQueueEnds() {
        val (s, list) = rig(listOf("summer", "animals"))
        s.allowNext = false
        s.rig.engine.start()
        assertTrue(s.renderUntil(2.0) { s.events().any { it is EngineEvent.TrackStart } })
        val deck = s.rig.engine.decks.first { it.item != null }
        val musicEnd = deck.timeAtPos(Planner.barTime(list[0].a, list[0].a.lastMusicBar + 1))
        s.renderUntil(musicEnd - s.now + 0.5) { false }
        s.allowNext = true
        assertTrue(s.renderUntil(10.0) { s.rig.engine.debugPlan != null })
        val label = s.rig.engine.debugPlan!!.label
        println("next track ready after the music ended -> '$label'")
        assertEquals("Quick filter fade", label)
        // now the queue is empty: the last song plays out and the engine reports TrackEnd
        assertTrue(s.renderUntil(260.0) { s.events().any { it is EngineEvent.TrackEnd } }, "no TrackEnd")
        assertTrue(s.rig.engine.snapshot().current == null)
    }
}
