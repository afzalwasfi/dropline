package com.dropline.core.engine

import com.dropline.core.model.Analysis
import com.dropline.core.model.Conf
import com.dropline.core.model.KeyInfo
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import com.dropline.core.model.Section
import com.dropline.core.model.Track
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Mirrors web/customtest.html: every Custom setting has to reach the planned mix, and no set-up may break the mixing rules. */
class CustomVibeTest {
    private val hooks = CustomVibe()
    private val auto = CustomVibe.PRESETS.getValue(Style.AUTO)

    // ------------------------------------------------------------------ settings
    @Test
    fun outOfRangeAndUnknownValuesAreRepaired() {
        assertEquals(CustomVibe(), CustomVibe(entry = "moon", firstEntry = "", flow = "x").clean())
        for (v in listOf(Int.MIN_VALUE / 2, -7, 0, 3, 33, 999, Int.MAX_VALUE / 2)) {
            val c = CustomVibe(minSec = v, maxSec = v, blend = v, fade = v, vocal = v, tempo = v, build = v, fxAmt = v, wild = v, wBlend = v, wEcho = v).clean()
            for ((x, r) in listOf(c.minSec to CustomVibe.MIN_SEC, c.maxSec to CustomVibe.MAX_SEC, c.blend to CustomVibe.BLEND, c.fade to CustomVibe.FADE, c.vocal to CustomVibe.VOCAL,
                c.tempo to CustomVibe.TEMPO, c.build to CustomVibe.BUILD, c.fxAmt to CustomVibe.FX_AMT, c.wild to CustomVibe.WILD, c.wBlend to CustomVibe.WEIGHT, c.wEcho to CustomVibe.WEIGHT)) {
                assertTrue(x in r.min..r.max && (x - r.min) % r.step == 0, "$v became $x, allowed $r")
            }
            assertTrue(c.maxSec >= c.minSec + CustomVibe.GAP)
            assertEquals(c, c.clean())
        }
        for ((s, p) in CustomVibe.PRESETS) assertEquals(p, p.clean(), "preset $s")
        assertEquals(Style.entries.toSet() - Style.CUSTOM, CustomVibe.PRESETS.keys)
    }

    @Test
    fun theLengthSlidersPushEachOther() {
        assertEquals(100 to 110, hooks.withMinSec(100).let { it.minSec to it.maxSec })
        assertEquals(20 to 30, hooks.withMaxSec(30).let { it.minSec to it.maxSec })
        assertEquals(290 to 300, hooks.withMinSec(290).let { it.minSec to it.maxSec })
    }

    @Test
    fun customStartsFromTheVibeThatWasOnAndIsThenKept() {
        val s = Settings(Style.CLUB).withStyle(Style.CUSTOM)
        assertEquals(CustomVibe.PRESETS[Style.CLUB], s.custom)
        assertEquals(s.custom, s.withStyle(Style.HOOKS).withStyle(Style.CUSTOM).custom)
        for (b in Style.entries - Style.CUSTOM) assertSame(Planner.STYLES[b.id], Planner.resolve(Settings(b, custom = auto)))
        assertNotNull(Planner.resolve(Settings(Style.CUSTOM)).custom)
    }

    // ------------------------------------------------------------------ the roll
    @Test
    fun rollsFollowTheUsersOddsAndLimits() {
        val base = auto.style(); val rnd = Random(5); val n = 6000
        val counts = HashMap<String, Int>(); val lens = sortedSetOf<Int>(); val entries = HashSet<String>()
        repeat(n) {
            val r = CustomVibe.roll(base, true, rnd); val s = r.style
            counts.merge(r.mode, 1, Int::plus); lens += r.L; entries += s.entry
            assertTrue(s.minSec!! >= auto.minSec && s.maxSec!! <= auto.maxSec && s.maxSec!! - s.minSec!! >= CustomVibe.GAP - 1e-9 && s.playSec in s.minSec!!..s.maxSec!!, "window $s")
            if (r.mode.startsWith("mashup")) assertTrue(r.L >= 8)
        }
        val m = auto.modes(true); val tot = m.sumOf { it.second }
        for ((mode, w) in m) assertTrue(abs((counts[mode] ?: 0).toDouble() / n - w / tot) < 0.025, "$mode ${counts[mode]}")
        assertEquals(listOf(4, 8, 16), lens.toList()); assertEquals(setOf("hook", "entry"), entries)
        assertTrue(auto.modes(false).none { it.second > 0 && (it.first == "cut-echo" || it.first == "cut-reverb") })
        assertEquals(listOf("blend" to 1.0), hooks.copy(wBlend = 0).modes(true))
        assertEquals(100, hooks.shares(true)["blend"])
    }

    // ------------------------------------------------------------------ planned transitions
    private fun song(bpm: Double = 124.0, uid: Int = 2, pc: Int = 9, energy: Double = 0.7, lufs: Float = -14f): MixTrack {
        val bars = 128; val beat = 60 / bpm; val nBeats = bars * 4; val cam = Planner.camelotOf(pc, "minor")
        return MixTrack(Track(uid.toLong(), "T$uid"), Analysis(
            duration = 0.5 + nBeats * beat + 2.0, sr = SR, bpm = bpm,
            beats = DoubleArray(nBeats) { 0.5 + it * beat }, downbeatPhase = 0, nBars = bars,
            barTimes = DoubleArray(bars + 1) { 0.5 + it * 4 * beat }, phraseOffset = 0,
            barEnergy = FloatArray(bars), barLow = FloatArray(bars), intense = IntArray(bars) { 1 },
            sections = (0 until bars step 8).map { s -> Section(s, min(bars, s + 8), if (s == 48) "hook" else "verse", -2.0, 0.5, 0.5, 0.5) },
            hookBar = 48, entryBar = 32, outroBar = 120, firstMusicBar = 0, lastMusicBar = bars - 1,
            key = KeyInfo(pc, "minor", "Am", "${cam.num}${cam.letter}", cam.num, cam.letter.toString(), 0.9),
            lufs = -14.0, lufsMain = -14.0, peak = 0.9, barLufs = FloatArray(bars) { lufs }, gainDb = 0.0, energy = energy,
            conf = Conf(0.95, 0.8, 1.0, 1.0, true, 5), wave = ByteArray(30), waveFps = 10.0,
        ))
    }

    private class Planned(val rig: OfflineRig, val plan: DropLineEngine.Plan, val out: Deck, val inn: Deck) {
        val bar get() = (plan.tSw - plan.tS0) / plan.L
    }

    private val a = song(uid = 1)
    private val b = song(126.0)

    private fun build(s: Settings, next: MixTrack = b, from: Int = 48, seed: Int = 1): Planned? {
        val rig = OfflineRig(seed, s, sr = SR)
        rig.hooks.register(a, next)
        val out = rig.setCurrent(a, PCM, from)
        val p = rig.engine.debugBuildPlan(next, PCM) ?: return null
        return Planned(rig, p, out, p.inDeck)
    }

    private fun plan(c: CustomVibe, next: MixTrack = b, from: Int = 48, fx: Boolean = true, seed: Int = 1) =
        assertNotNull(build(Settings(Style.CUSTOM, fx = fx, custom = c), next, from, seed), "no plan for $c")

    private fun only(mode: String, c: CustomVibe = hooks) = c.copy(
        wBlend = if (mode == "blend") 100 else 0, wDrums = if (mode == "drums") 100 else 0, wMashIn = if (mode == "mashupIn") 100 else 0, wMashOut = if (mode == "mashupOut") 100 else 0,
        wEcho = if (mode == "cut-echo") 100 else 0, wReverb = if (mode == "cut-reverb") 100 else 0, wFilter = if (mode == "cut-filter") 100 else 0,
    )

    private fun peak(x: Automation, p: DropLineEngine.Plan) = (0..4000).maxOf { x.valueAt(p.tS0 - 1 + (p.tFree - p.tS0 + 1) * it / 4000) }

    @Test
    fun builtInVibesAsCustomPlanTheIdenticalMix() {
        // Club isn't here: as Custom it gets a real 2-3 min window, so it can bring a song in a little earlier
        for (s in listOf(Style.HOOKS, Style.ENERGY, Style.FULL)) for (next in listOf(b, song(121.0, pc = 4), song(124.0, pc = 3))) {
            val x = assertNotNull(build(Settings(s), next)); val y = plan(CustomVibe.PRESETS.getValue(s), next)
            assertEquals(listOf(x.plan.label, x.plan.S, x.plan.E, x.plan.L, x.plan.F), listOf(y.plan.label, y.plan.S, y.plan.E, y.plan.L, y.plan.F), "$s")
            for (i in 0..600) {
                val t = x.plan.firstEventTime + (x.plan.tFree - x.plan.firstEventTime + 20) * i / 600
                for (k in x.out.params.indices) {
                    assertEquals(x.out.params[k].valueAt(t), y.out.params[k].valueAt(t), 1e-9, "$s out param $k at $t")
                    assertEquals(x.inn.params[k].valueAt(t), y.inn.params[k].valueAt(t), 1e-9, "$s in param $k at $t")
                }
            }
        }
    }

    @Test
    fun songLengthAndEntryAreKept() {
        for ((lo, hi) in listOf(20 to 30, 60 to 75, 120 to 150)) {
            val r = plan(hooks.copy(minSec = lo, maxSec = hi, blend = 4), from = 16)
            val sec = (r.plan.S!! - 16) * 240 / 124.0
            assertTrue(sec >= lo - 1 && sec <= hi + 1, "$lo-$hi: $sec")
        }
        assertTrue(plan(hooks.copy(whole = true)).plan.S!! >= 112, "whole songs leave in the outro")
        assertEquals(48, plan(hooks).plan.E); assertEquals(32, plan(hooks.copy(entry = "entry")).plan.E)
    }

    @Test
    fun blendSettingsReachTheMix() {
        for (L in listOf(4, 8, 12, 20, 32)) plan(hooks.copy(minSec = 90, maxSec = 110, blend = L), from = 16).plan.let { assertEquals("blend" to L, it.kind to it.L, it.label) }
        for (f in listOf(1, 8)) { val r = plan(hooks.copy(fade = f)); assertEquals(f.toDouble(), (r.plan.tEnd - r.plan.tSw) / r.bar, 0.05) }
        for (v in listOf(0, 40)) { val r = plan(hooks.copy(vocal = v)); assertEquals(v / 100.0, r.inn.mid.valueAt(r.plan.tSw - 0.03), 0.02) }
        val far = song(130.2)
        assertEquals("blend", plan(hooks, far).plan.kind); assertEquals("cut", plan(hooks.copy(tempo = 3), far).plan.kind)
        assertEquals("blend", plan(hooks.copy(tempo = 0), song(124.0)).plan.kind)
        assertEquals(10.0, plan(hooks.copy(sweep = false)).let { peak(it.out.hpf, it.plan) }, 1e-6); assertTrue(plan(hooks).let { peak(it.out.hpf, it.plan) } > 100)
        val loud = song(126.0, lufs = -8f)
        fun trim(c: CustomVibe) = plan(c, loud).let { it.inn.trim.valueAt(it.plan.tSw) }
        assertTrue(trim(hooks) < 0.95); assertEquals(1.0, trim(hooks.copy(ride = false)), 1e-9)
        fun echo(c: CustomVibe, fx: Boolean = true) = plan(c, fx = fx).let { peak(it.out.echoSend, it.plan) }
        assertTrue(echo(hooks) > 0.4); assertEquals(0.0, echo(hooks.copy(tail = false))); assertEquals(0.0, echo(hooks, fx = false))
    }

    @Test
    fun transitionKindsAndDropsReachTheMix() {
        for (m in listOf("blend", "drums", "mashupIn", "mashupOut", "cut-echo", "cut-reverb", "cut-filter")) {
            val p = plan(only(m)).plan
            assertEquals(m.removePrefix("cut-") to (if (m.startsWith("cut-")) "cut" else "blend"), p.variant to p.kind, p.label)
        }
        for (n in listOf(1, 4)) { val p = plan(only("cut-echo").copy(build = n)).plan; assertEquals(n.toDouble(), (p.tSw - p.tS0) / (240 / 124.0), 0.05) }
        fun amt(n: Int) = plan(only("cut-echo").copy(fxAmt = n)).let { peak(it.out.echoSend, it.plan) }
        assertEquals(0.225, amt(30), 0.01); assertEquals(0.975, amt(130), 0.02)
        // songs too far apart to blend: the drops the user picked are used
        val far = song(140.0)
        assertEquals(setOf("reverb"), (0 until 20).map { plan(hooks.copy(wReverb = 1), far, seed = it).plan.variant }.toSet())
        // harmonic mixing still protects from a mashup in clashing keys
        assertFalse(plan(only("mashupIn"), song(124.0, pc = 3)).plan.label.startsWith("Mashup"))
    }

    @Test
    fun aRollIsKeptUntilASettingChanges() {
        val r = plan(auto); val e = r.rig.engine
        fun roll(): AutoRoll { assertNotNull(e.debugBuildPlan(b, PCM)); return e.debugRoll!! }
        val first = roll()
        assertSame(first, roll())
        e.settings = e.settings.copy(custom = auto.copy(blend = 8)); val second = roll()
        assertNotSame(first, second); assertTrue(second.L <= 8)
        e.settings = e.settings.copy(fx = false); assertNotSame(second, roll())
        e.settings = e.settings.copy(style = Style.AUTO); assertNull(roll().style.custom)
    }

    // ------------------------------------------------------------------ the mixing rules hold for any set-up
    private fun random(r: Random) = CustomVibe(
        whole = r.nextInt(6) == 0, minSec = r.nextInt(20, 200), maxSec = r.nextInt(30, 300), randomLen = r.nextBoolean(), entry = CustomVibe.ENTRIES.random(r), firstEntry = CustomVibe.FIRST_ENTRIES.random(r),
        blend = r.nextInt(4, 33), vary = r.nextBoolean(), fade = r.nextInt(1, 9), vocal = r.nextInt(0, 41), tempo = r.nextInt(0, 11), sweep = r.nextBoolean(), ride = r.nextBoolean(), tail = r.nextBoolean(),
        wBlend = r.nextInt(101), wDrums = r.nextInt(101), wMashIn = r.nextInt(101), wMashOut = r.nextInt(101), wEcho = r.nextInt(40), wReverb = r.nextInt(40), wFilter = r.nextInt(40),
        build = r.nextInt(1, 5), fxAmt = r.nextInt(30, 131), flow = CustomVibe.FLOWS.random(r), wild = r.nextInt(101),
    ).clean()

    @Test
    fun anySetUpGivesAValidPlanWithoutTwoBasslinesOrTwoVocals() {
        val r = Random(9); var blends = 0
        val nexts = listOf(b, song(121.0, pc = 4), song(130.0, pc = 2), song(124.0, pc = 3))
        for (i in 0 until 400) {
            val c = random(r).let { if (i % 10 == 0) it.copy(vocal = CustomVibe.VOCAL.max) else it }
            val x = plan(c, nexts[i % 4], fx = r.nextInt(5) > 0, seed = i, from = listOf(16, 32, 48)[i % 3]); val p = x.plan
            assertTrue(p.tS0 < p.tSw && p.tSw <= p.tEnd && p.tEnd <= p.tFree && p.tFree.isFinite(), "$c")
            if (p.kind != "blend") continue
            blends++
            val beat = x.bar / 4; val half = (p.tS0 + p.tSw) / 2
            val times = (0..60).map { p.tS0 + 0.05 + (p.tEnd - p.tS0 - 0.1) * it / 60 } + listOf(half, p.tSw).flatMap { m -> (-4..24).map { m + beat * it / 20 } }
            for (t in times) neverTwo(x, t, c)
        }
        assertTrue(blends > 100, "only $blends blends")
    }

    private fun neverTwo(x: Planned, t: Double, c: CustomVibe) {
        assertTrue(min(x.out.low.valueAt(t), x.inn.low.valueAt(t)) < 0.6, "two basslines at $t: ${x.plan.label} $c")
        assertTrue(min(x.out.mid.valueAt(t), x.inn.mid.valueAt(t)) < 0.6, "two vocals at $t: ${x.plan.label} $c")
    }

    @Test
    fun skippingInTheMiddleOfACustomBlendFinishesItCleanly() {
        val r = Random(21); var done = 0
        for (i in 0 until 36) {
            val c = only(listOf("blend", "drums", "mashupIn", "mashupOut")[i % 4]).copy(
                minSec = 20, maxSec = 30, blend = listOf(4, 8)[i % 2], vocal = listOf(0, 16, 40)[i / 4 % 3], tail = r.nextBoolean(), sweep = r.nextBoolean(), fxAmt = if (r.nextBoolean()) 30 else 130)
            val x = plan(c, fx = r.nextInt(4) > 0, seed = i); val p = x.plan
            x.rig.render(p.tS0 + (p.tSw - p.tS0) * (0.05 + 0.8 * r.nextDouble()), tick = false)
            val now = x.rig.engine.debugNow; val full = p.tSw
            if (x.rig.engine.skip() != SkipResult.FINISHING) continue
            done++
            assertTrue(now < p.tSw && p.tSw <= full + 1e-6 && p.tSw < p.tEnd && p.tEnd <= p.tFree, "$c")
            for (k in 0..80) neverTwo(x, now + (p.tEnd - now - 0.05) * k / 80, c)
            assertTrue(x.out.fader.valueAt(p.tEnd + 0.01) < 0.01 && x.inn.low.valueAt(p.tEnd) > 0.99 && x.inn.mid.valueAt(p.tEnd) > 0.99, "$c")
        }
        assertTrue(done > 20, "only $done skips finished a blend")
    }

    // ------------------------------------------------------------------ next song
    @Test
    fun energyAndSurpriseChooseTheNextSong() {
        val cands = listOf(song(124.0), song(97.0, pc = 6), song(150.0, pc = 3)).mapIndexed { i, t -> Candidate(i, t.a, i) }
        fun seen(c: CustomVibe) = (0 until 80).map { Planner.chooseNext(a.a, cands, Settings(Style.CUSTOM, custom = c), Random(it))!!.item }.toSet()
        assertEquals(setOf(0), seen(hooks)); assertEquals(setOf(0, 1, 2), seen(hooks.copy(wild = 100)))
        fun score(flow: String, e: Double) = Planner.mixScore(song(energy = 0.6).a, song(energy = e).a, Settings(Style.CUSTOM, custom = hooks.copy(flow = flow))).total
        assertTrue(score("down", 0.5) > score("down", 0.75)); assertTrue(score("peak", 0.75) > score("peak", 0.4))
    }

    companion object {
        private const val SR = 22050
        /** long enough for every song here; the planner reads the analysis, not the sound */
        private val PCM: Pcm by lazy {
            val n = 330 * SR; val d = ShortArray(n * 2)
            for (i in 0 until n) { val v = (0.2 * sin(2 * PI * 110.0 * i / SR) * 32767).toInt().toShort(); d[2 * i] = v; d[2 * i + 1] = v }
            Pcm(SR, d)
        }
    }
}
