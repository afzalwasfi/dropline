package com.dropline.core.engine

import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Rendering 60 s of audio during a blend must take < 0.6 s on the PC (phone budget). */
class PerformanceTest {
    private fun timeBlend(variant: String? = null, aName: String = "summer", bName: String = "animals", fx: Boolean = true): Pair<Double, String> {
        val rig = OfflineRig(settings = Settings(style = Style.HOOKS, fx = fx))
        rig.engine.debugVariant = variant
        val A = EngineFixtures.mix(aName); val B = EngineFixtures.mix(bName)
        rig.setCurrent(A, EngineFixtures.pcm(aName), max(0, A.a.hookBar))
        val plan = rig.engine.debugBuildPlan(B, EngineFixtures.pcm(bName))
        assertNotNull(plan)
        // skip (render) to 20 s before the transition, then time 60 s that contain it (with the
        // engine's 50 ms control ticks, so the old deck is released at tFree like in the app)
        rig.render(max(0.0, plan.tS0 - 20), tick = true)
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val c0 = mx.currentThreadCpuTime
        val t0 = System.nanoTime()
        rig.render(60.0, tick = true)
        val wall = (System.nanoTime() - t0) / 1e9
        val cpu = (mx.currentThreadCpuTime - c0) / 1e9
        println("   60 s rendered: cpu ${"%.3f".format(cpu)} s, wall ${"%.3f".format(wall)} s")
        return cpu to plan.label
    }

    @Test
    fun sixtySecondsOfBlendUnderBudget() {
        // warm up the JIT
        repeat(2) { timeBlend() }
        val runs = (0 until 10).map { timeBlend().first }
        val best = runs.min()
        // CPU time of the rendering thread (the PC is shared with parallel builds, wall time is noisy)
        println("60 s of audio through a blend, render-thread CPU: ${runs.map { "%.3f".format(it) }} s (best ${"%.3f".format(best)} s)")
        assertTrue(best < 0.6, "too slow: $best s")
    }

    @Test
    fun reverbCutCost() {
        // not part of the budget (blends never use the reverb): a tempo-jump cut with the reverb wash
        val (aB, pB) = EngineFixtures.synthTrack(100.0, 80, seed = 3)
        fun once(): Double {
            val rig = OfflineRig(settings = Settings(style = Style.HOOKS))
            rig.engine.debugVariant = "reverb"
            val A = EngineFixtures.mix("summer")
            rig.setCurrent(A, EngineFixtures.pcm("summer"), A.a.hookBar)
            val plan = rig.engine.debugBuildPlan(com.dropline.core.model.MixTrack(com.dropline.core.model.Track(77, "synth100"), aB), pB)
            assertNotNull(plan)
            assertTrue(plan.kind == "cut" && plan.variant == "reverb", plan.label)
            rig.render(max(0.0, plan.tS0 - 20))
            val mx = java.lang.management.ManagementFactory.getThreadMXBean()
            val c0 = mx.currentThreadCpuTime
            rig.render(60.0)
            return (mx.currentThreadCpuTime - c0) / 1e9
        }
        repeat(2) { once() }
        val r = (0 until 3).map { once() }
        println("60 s around a reverb-wash cut, render-thread CPU: ${r.map { "%.3f".format(it) }} s")
    }
}
