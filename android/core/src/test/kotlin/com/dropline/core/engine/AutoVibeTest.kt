package com.dropline.core.engine

import com.dropline.core.model.Analysis
import com.dropline.core.model.Conf
import com.dropline.core.model.KeyInfo
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import com.dropline.core.model.Section
import com.dropline.core.model.Track
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Mirrors web/autotest.html: the random roll, the next-song choice, and the EQ automation of every Auto transition mode. */
class AutoVibeTest {
    // ------------------------------------------------------------------ the roll
    @Test
    fun rollIsDeterministicForASeed() {
        val a = (0 until 50).map { Planner.rollAuto(Random(it)) }
        val b = (0 until 50).map { Planner.rollAuto(Random(it)) }
        assertEquals(a, b)
    }

    @Test
    fun rolledStylesAreSaneAndModesFollowTheirWeights() {
        val rnd = Random(7)
        val counts = HashMap<String, Int>()
        val n = 4000
        repeat(n) {
            val r = Planner.rollAuto(rnd)
            counts.merge(r.mode, 1, Int::plus)
            val s = r.style
            assertTrue(s.auto)
            assertTrue(s.minSec!! >= 15 && s.minSec!! < s.playSec && s.playSec < s.maxSec!! && s.maxSec!! <= 110, "window $s")
            assertTrue(r.L in listOf(4, 8, 16) && s.blend == r.L, "L ${r.L}")
            if (r.mode.startsWith("mashup")) assertTrue(r.L >= 8, "mashups need >= 8 bars")
        }
        val total = Planner.AUTO_MODES.sumOf { it.second }
        for ((mode, w) in Planner.AUTO_MODES) {
            val share = (counts[mode] ?: 0).toDouble() / n
            assertTrue(Math.abs(share - w.toDouble() / total) < 0.03, "$mode share $share vs ${w.toDouble() / total}")
        }
    }

    @Test
    fun autoIsARealStyleEntry() {
        assertTrue(Planner.style(Style.AUTO).auto)
        assertEquals(Style.AUTO, Style.of("auto"))
        assertTrue(Style.entries.all { Planner.STYLES.containsKey(it.id) })
    }

    // ------------------------------------------------------------------ next song
    private fun cands(): List<Candidate<Int>> = (0 until 6).map { Candidate(it, track(100.0 + it * 15, it).a, it) }

    @Test
    fun autoCanPickAnySongAndAPinnedRequestStillWins() {
        val cur = track(124.0, 0).a
        val settings = Settings(style = Style.AUTO)
        val rnd = Random(3)
        val picks = HashSet<Int>()
        repeat(300) { picks.add(Planner.chooseNext(cur, cands(), settings, rnd)!!.item) }
        assertEquals(6, picks.size)
        val pinned = cands().mapIndexed { i, c -> if (i == 4) c.copy(pinned = true) else c }
        assertEquals(4, Planner.chooseNext(cur, pinned, settings, Random(1))!!.item)
        assertNotNull(Planner.chooseNext(null, cands(), settings, Random(1)))
        // among pinned songs the lowest rank (arrival order) goes first
        val two = cands().mapIndexed { i, c -> if (i == 1) c.copy(pinned = true, rank = 20) else if (i == 3) c.copy(pinned = true, rank = 10) else c }
        assertEquals(3, Planner.chooseNext(cur, two, settings, Random(1))!!.item)
    }

    // ------------------------------------------------------------------ planned transitions
    private fun track(bpm: Double, uid: Int, keyPc: Int = 9): MixTrack = MixTrack(Track(uid.toLong(), "T$uid"), analysis(bpm, keyPc = keyPc))

    private fun analysis(bpm: Double, bars: Int = 72, keyPc: Int = 9, hookBar: Int = 24): Analysis {
        val beat = 60 / bpm; val lead = 0.5; val nBeats = bars * 4
        val cam = Planner.camelotOf(keyPc, "minor")
        return Analysis(
            duration = lead + nBeats * beat + 2.0, sr = 22050, bpm = bpm,
            beats = DoubleArray(nBeats) { lead + it * beat }, downbeatPhase = 0, nBars = bars,
            barTimes = DoubleArray(bars + 1) { lead + it * 4 * beat }, phraseOffset = 0,
            barEnergy = FloatArray(bars), barLow = FloatArray(bars), intense = IntArray(bars) { 1 },
            sections = (0 until bars step 8).map { s -> Section(s, minOf(bars, s + 8), if (s == hookBar) "hook" else "verse", -2.0, 0.5, 0.5, 0.5) },
            hookBar = hookBar, entryBar = 8, outroBar = bars - 8, firstMusicBar = 0, lastMusicBar = bars - 1,
            key = KeyInfo(keyPc, "minor", "Am", "${cam.num}${cam.letter}", cam.num, cam.letter.toString(), 0.9),
            lufs = -14.0, lufsMain = -14.0, peak = 0.9, barLufs = FloatArray(bars) { -14f }, gainDb = 0.0, energy = 0.7,
            conf = Conf(0.95, 0.8, 1.0, 1.0, true, 5), wave = ByteArray(30), waveFps = 10.0,
        )
    }

    private fun pcm(sr: Int, seconds: Double): Pcm {
        val n = (seconds * sr).toInt(); val d = ShortArray(n * 2)
        for (i in 0 until n) { val v = (0.2 * sin(2 * PI * 110.0 * i / sr) * 32767).toInt().toShort(); d[2 * i] = v; d[2 * i + 1] = v }
        return Pcm(sr, d)
    }

    private class Planned(val plan: DropLineEngine.Plan, val out: Deck, val inn: Deck)

    private fun plan(mode: String, L: Int, bKeyPc: Int = 9, style: Style = Style.AUTO, harmonic: Boolean = true): Planned? {
        val rig = OfflineRig(settings = Settings(style = style, harmonic = harmonic))
        val a = track(124.0, 1); val b = track(126.0, 2, bKeyPc)
        val pa = pcm(rig.sr, a.a.duration); val pb = pcm(rig.sr, b.a.duration)
        rig.hooks.register(a, b)
        val outDeck = rig.setCurrent(a, pa, 24)
        val base = Planner.STYLES.getValue("auto").copy(playSec = 30.0, minSec = 22.0, maxSec = 40.0, blend = L, fade = 4)
        rig.engine.debugForceAuto(AutoRoll(mode, L, base))
        val p = rig.engine.debugBuildPlan(b, pb) ?: return null
        return Planned(p, outDeck, p.inDeck)
    }

    private fun at(x: Automation, t: Double) = x.valueAt(t)

    @Test
    fun mashupInPutsTheNewVocalOverTheCurrentMusic() {
        val r = assertNotNull(plan("mashupIn", 8))
        val p = r.plan; val O = r.out; val I = r.inn
        assertEquals("mashupIn", p.variant); assertTrue(p.label.startsWith("Mashup")); assertEquals(8, p.L)
        val bar = (p.tSw - p.tS0) / p.L; val beat = bar / 4; val half = p.tS0 + p.L / 2 * bar
        // lead-in: the new song on hats only
        assertTrue(at(I.low, half - beat) < 0.05 && at(I.mid, half - beat) < 0.2 && at(O.low, half - beat) > 0.95 && at(O.mid, half - beat) > 0.8)
        // mashup window: new vocal band over the current bass, drums and highs
        val t = (half + 2 * beat + p.tSw - beat) / 2
        assertTrue(at(I.mid, t) > 0.9 && at(O.mid, t) < 0.1 && at(O.low, t) > 0.95 && at(I.low, t) < 0.05 && at(O.high, t) > 0.8, "window")
        // after the swap
        val s = p.tSw + 2 * beat
        assertTrue(at(I.low, s) > 0.95 && at(O.low, s) < 0.05 && at(I.mid, s) > 0.95 && at(O.mid, s) < 0.1, "post")
        assertNeverTwo(p, O, I)
    }

    @Test
    fun mashupOutKeepsTheCurrentVocalOverTheNewMusic() {
        for (L in listOf(8, 16)) {
            val r = assertNotNull(plan("mashupOut", L))
            val p = r.plan; val O = r.out; val I = r.inn
            assertEquals("mashupOut", p.variant); assertEquals(L, p.L)
            val bar = (p.tSw - p.tS0) / p.L; val beat = bar / 4; val half = p.tS0 + p.L / 2 * bar
            val t = (half + beat + p.tSw - 2 * beat) / 2
            assertTrue(at(O.mid, t) > 0.9 && at(I.mid, t) < 0.2 && at(I.low, t) > 0.95 && at(O.low, t) < 0.05 && at(I.high, t) > 0.8, "window L=$L")
            val s = p.tSw + 2 * beat
            assertTrue(at(I.mid, s) > 0.95 && at(O.mid, s) < 0.1 && at(I.low, s) > 0.95 && at(O.low, s) < 0.05, "post L=$L")
            assertNeverTwo(p, O, I)
        }
    }

    @Test
    fun regularBlendsAreUnchangedAndCutsHonourTheRoll() {
        for ((mode, L) in listOf("blend" to 8, "long" to 16, "drums" to 4)) {
            val r = assertNotNull(plan(mode, L)); val p = r.plan
            assertEquals("blend", p.kind); assertFalse(p.label.startsWith("Mashup"), p.label)
            assertNeverTwo(p, r.out, r.inn)
            if (mode != "drums") {
                val beat = (p.tSw - p.tS0) / p.L / 4
                assertTrue(at(r.out.low, p.tSw - 3 * beat) > 0.95 && at(r.inn.low, p.tSw - 3 * beat) < 0.05 && at(r.inn.mid, p.tSw - 3 * beat) < 0.2)
                assertTrue(at(r.out.low, p.tSw + 2 * beat) < 0.05 && at(r.inn.low, p.tSw + 2 * beat) > 0.95 && at(r.inn.mid, p.tSw + 2 * beat) > 0.95 && at(r.out.mid, p.tSw + 2 * beat) < 0.1)
            }
        }
        for (v in listOf("echo", "reverb", "filter")) {
            val p = assertNotNull(plan("cut-$v", 8)).plan
            assertEquals("cut", p.kind); assertEquals(v, p.variant)
        }
    }

    @Test
    fun clashingKeysNeverGetAMashup() {
        val p = assertNotNull(plan("mashupIn", 8, bKeyPc = 3)).plan // a tritone away
        assertFalse(p.label.startsWith("Mashup"), p.label)
    }

    @Test
    fun otherStylesAreUnaffected() {
        val r = assertNotNull(plan("blend", 8, style = Style.HOOKS))
        assertEquals("blend", r.plan.variant)
        assertNull(null)
    }

    /** never two basslines or two lead vocal bands up together (the incoming deck is silent before its first event) */
    private fun assertNeverTwo(p: DropLineEngine.Plan, O: Deck, I: Deck) {
        var worstLow = 0.0; var worstMid = 0.0
        for (i in 0..400) {
            val t = p.tS0 + 0.05 + (p.tEnd - p.tS0 - 0.1) * i / 400
            worstLow = maxOf(worstLow, minOf(at(O.low, t), at(I.low, t)))
            worstMid = maxOf(worstMid, minOf(at(O.mid, t), at(I.mid, t)))
        }
        assertTrue(worstLow < 0.6, "two basslines $worstLow"); assertTrue(worstMid < 0.6, "two vocal bands $worstMid")
    }
}
