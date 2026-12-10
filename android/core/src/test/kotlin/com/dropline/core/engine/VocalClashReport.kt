package com.dropline.core.engine

import com.dropline.core.analysis.Resampler
import com.dropline.core.engine.EngineFixtures.db
import com.dropline.core.engine.EngineFixtures.median
import com.dropline.core.engine.EngineFixtures.r1
import com.dropline.core.engine.EngineFixtures.winPow
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * How much the two songs' vocal ranges overlap during a transition.
 *
 * The same plan is rendered twice, each time with one song replaced by silence (the plan depends only on
 * the analyses, so the automation is identical). Each render is then that song's complete output, EQ, fader,
 * echo and reverb included. In 100 ms windows across the whole transition (FX tails too) we measure the
 * 250 Hz - 4 kHz band of each song against that song's own level when it plays alone:
 *  - clash: both songs within [CLASH_DB] dB of their solo level at once (two lead parts at full presence)
 *  - overlap: both within 20 dB (both still clearly audible in the vocal range)
 */
object VocalClash {
    const val CLASH_DB = 10.0
    const val AUDIBLE_DB = 20.0
    val SONGS = listOf("summer", "animals", "levels", "lover", "genda")

    data class Result(
        val pair: String, val style: String, val label: String, val kind: String,
        val clashSec: Double, val overlapSec: Double, val worstDb: Double, val mixSec: Double,
    ) {
        override fun toString() = "%-18s %-7s %-44s clash %4.1fs  overlap %4.1fs  worst %5.1f dB  (mix %4.1fs)"
            .format(pair, style, label.take(44), clashSec, overlapSec, worstDb, mixSec)
    }

    private val pcmCache = ConcurrentHashMap<String, Pcm>()

    /** Stereo fixture, or the 22.05 kHz mono analysis input upsampled to dual-mono 44.1 kHz. */
    fun pcm(name: String): Pcm = pcmCache.getOrPut(name) {
        if (EngineFixtures.hasAudio(name)) return@getOrPut EngineFixtures.pcm(name)
        val bytes = File(EngineFixtures.dir, "$name.mono22k.f32").readBytes()
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val mono = FloatArray(fb.remaining()) { fb.get(it) }
        val up = Resampler.resample(mono, 22050, EngineFixtures.SR)
        Pcm.fromFloats(EngineFixtures.SR, up, up)
    }

    private fun silent(p: Pcm) = Pcm(p.sampleRate, ShortArray(p.data.size))

    private fun band(x: FloatArray, sr: Int): FloatArray {
        val a = DoubleArray(x.size) { x[it].toDouble() }; val b = a.copyOf()
        for (f in listOf(Biquad(sr, true, 250.0), Biquad(sr, true, 250.0), Biquad(sr, false, 4000.0), Biquad(sr, false, 4000.0))) f.process(a, b, a.size)
        return FloatArray(a.size) { a[it].toFloat() }
    }

    /** Renders the plan with only one song audible; returns its 100 ms vocal-band power and the plan. */
    private fun solo(a: String, b: String, style: Style, urgent: Urgency, keepA: Boolean, seed: Int): Pair<DoubleArray, DropLineEngine.Plan> {
        val rig = OfflineRig(seed = seed, settings = Settings(style = style))
        val A = EngineFixtures.mix(a); val B = EngineFixtures.mix(b)
        val pA = pcm(a); val pB = pcm(b)
        rig.setCurrent(A, if (keepA) pA else silent(pA), max(0, A.a.hookBar))
        rig.engine.debugUrgent = urgent
        val plan = rig.engine.debugBuildPlan(B, if (keepA) silent(pB) else pB, install = false) ?: error("no plan $a->$b: ${rig.engine.why}")
        val total = max(plan.tEnd, plan.tFree) + 12.0
        rig.enableCapture(total)
        rig.render(total)
        return winPow(band(rig.bus.copyOf(rig.len), rig.sr), Math.round(rig.sr * 0.1).toInt()) to plan
    }

    fun measure(a: String, b: String, style: Style, urgent: Urgency = Urgency.NONE, seed: Int = 1, timeline: Boolean = false): Result {
        val (pa, plan) = solo(a, b, style, urgent, keepA = true, seed = seed)
        val (pb, plan2) = solo(a, b, style, urgent, keepA = false, seed = seed)
        check(plan.label == plan2.label && plan.tSw == plan2.tSw) { "plans differ: ${plan.label} / ${plan2.label}" }
        fun idx(t: Double) = min(pa.size - 1, max(0, Math.round(t * 10).toInt()))
        val t0 = max(0.0, plan.tS0 - 0.5); val t1 = max(plan.tEnd, plan.tFree)
        val soloA = median((idx(max(0.0, t0 - 10))..idx(t0 - 0.3)).map { db(pa[it]) })
        val soloB = median((idx(t1 + 1)..idx(t1 + 10)).map { db(pb[it]) })
        var clash = 0.0; var overlap = 0.0; var worst = -99.0
        for (i in idx(t0)..idx(t1)) {
            val ra = db(pa[i]) - soloA; val rb = db(pb[i]) - soloB
            val both = min(ra, rb) // how present the weaker of the two is
            worst = max(worst, both)
            if (both > -CLASH_DB) clash += 0.1
            if (both > -AUDIBLE_DB) overlap += 0.1
        }
        if (timeline) {
            println("timeline $a->$b ${style.id} ${plan.label}: tS0=${r1(plan.tS0)} tSw=${r1(plan.tSw)} tEnd=${r1(plan.tEnd)} tFree=${r1(plan.tFree)}")
            var i = idx(t0)
            while (i <= idx(t1)) {
                val ra = db(pa[i]) - soloA; val rb = db(pb[i]) - soloB
                println("  t=%5.1f  out %6.1f  in %6.1f %s".format(i / 10.0, ra, rb, if (min(ra, rb) > -CLASH_DB) "CLASH" else ""))
                i += 5
            }
        }
        return Result("$a->$b", style.id + if (urgent == Urgency.SKIP) "/skip" else "", plan.label, "${plan.kind}/${plan.variant}",
            r1(clash), r1(overlap), r1(worst), r1(t1 - plan.tS0))
    }

    /** Whole-mix level (dB, 100 ms) through a transition, both songs playing. */
    fun levelTimeline(a: String, b: String, style: Style) {
        val rig = OfflineRig(seed = 1, settings = Settings(style = style))
        val A = EngineFixtures.mix(a); val B = EngineFixtures.mix(b)
        rig.setCurrent(A, pcm(a), max(0, A.a.hookBar))
        val plan = rig.engine.debugBuildPlan(B, pcm(b), install = false)!!
        val total = plan.tEnd + 12.0
        rig.enableCapture(total); rig.render(total)
        val p = winPow(rig.bus.copyOf(rig.len), Math.round(rig.sr * 0.1).toInt())
        println("level $a->$b ${plan.label} tS0=${r1(plan.tS0)} tSw=${r1(plan.tSw)} tEnd=${r1(plan.tEnd)}")
        var i = Math.round((plan.tSw - 4) * 10).toInt()
        while (i < Math.round((plan.tEnd + 6) * 10).toInt() && i < p.size) { println("  t=%5.1f %6.1f dB".format(i / 10.0, db(p[i]))); i += 2 }
    }

    fun suite(): List<Result> {
        val out = ArrayList<Result>()
        for (a in SONGS) for (b in SONGS) if (a != b) {
            out += measure(a, b, Style.HOOKS)
            out += measure(a, b, Style.ENERGY)
        }
        for ((a, b) in listOf("summer" to "lover", "lover" to "genda", "levels" to "summer", "genda" to "summer")) {
            out += measure(a, b, Style.CLUB)
            out += measure(a, b, Style.FULL)
            out += measure(a, b, Style.HOOKS, Urgency.SKIP)
        }
        return out
    }
}

/** Baseline before the vocal-safe swap: 2.5 - 10 s of clash per 8-bar Hook Party blend, 175 s over this suite. */
class VocalClashReport {
    /** Every blend swaps the vocals with the bass: two lead vocals are never both near full level for long. */
    @org.junit.jupiter.api.Test
    fun blendsNeverStackTwoVocals() {
        val t0 = System.nanoTime()
        val rs = VocalClash.suite()
        for (r in rs) println(r)
        val blends = rs.filter { it.kind.startsWith("blend") }
        println("SUMMARY n=${rs.size} clash total ${r1(rs.sumOf { it.clashSec })}s (blends ${r1(blends.sumOf { it.clashSec })}s, cuts ${r1(rs.filter { !it.kind.startsWith("blend") }.sumOf { it.clashSec })}s)" +
            " overlap total ${r1(rs.sumOf { it.overlapSec })}s  worst-case mean ${r1(rs.map { it.worstDb }.average())} dB  in ${(System.nanoTime() - t0) / 1_000_000_000}s")
        val bad = blends.filter { it.clashSec > 0.5 }
        kotlin.test.assertTrue(bad.isEmpty(), "vocals stacked in: $bad")
    }
}
