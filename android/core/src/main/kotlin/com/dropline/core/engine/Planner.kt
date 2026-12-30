package com.dropline.core.engine

import com.dropline.core.model.Analysis
import com.dropline.core.model.KeyInfo
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.log2
import kotlin.random.Random

/**
 * Port of web/planner.js: musical maths (bars/beats), tempo & key compatibility, next-track
 * selection and exit/entry point choice. Pure functions, same names and semantics as the JS.
 * Randomness is injectable ([Random]) so tests are reproducible.
 */

/** JS `STYLES[id]`. playSec = target time from one swap to the next; minSec/maxSec = hard window. */
data class StyleParams(
    val label: String,
    val desc: String,
    val playSec: Double,
    val minSec: Double?,
    val maxSec: Double?,
    val minLead: Int,
    val blend: Int,
    val fade: Int,
    val entry: String,       // "hook" | "entry"
    val firstEntry: String,  // "hook" | "start"
    val energy: Boolean = false,
    /** Auto: the engine rolls a one-off style for every transition ([Planner.rollAuto]). */
    val auto: Boolean = false,
    /** Custom: the user's own settings ([CustomVibe.style]); null for every built-in vibe. */
    val custom: CustomParams? = null,
)

/** JS `urgent`: false | true ("mix now", next phrase) | 'skip' (next bar, any bar). */
enum class Urgency { NONE, NOW, SKIP;
    val truthy: Boolean get() = this != NONE
}

data class TempoMatch(val q: Double, val d: Double, val k: Double, val ok: Boolean)

data class MixScore(val total: Double, val tempoS: Double, val keyS: Double, val energyS: Double, val tm: TempoMatch, val semis: Double)

/** A candidate for [Planner.chooseNext] (JS `{item, a, index, pinned, rank}`). Among pinned songs the lowest rank (else index) goes first. */
data class Candidate<T>(val item: T, val a: Analysis, val index: Int, val pinned: Boolean = false, val rank: Long? = null)

/**
 * One random Auto transition (JS rollAuto). mode: blend | long | drums | mashupIn | mashupOut | cut-echo | cut-reverb | cut-filter.
 * mashupIn = the NEW song's vocal band over the CURRENT song's bass/drums/highs; mashupOut = the CURRENT vocal band over the NEW music.
 * (Mashups use the 3-band isolator, not stem separation: the "vocal band" is the mids.)
 */
data class AutoRoll(val mode: String, val L: Int, val style: StyleParams, /** Custom: the settings it was rolled with ([CustomParams.key]). */ val key: Any? = null)

object Planner {
    val STYLES: Map<String, StyleParams> = mapOf(
        "hooks" to StyleParams("Hook Party", "Drops straight into every hook · 40–50 s per song · smooth 8-bar blends", 45.0, 40.0, 50.0, 4, 8, 4, "hook", "hook"),
        "energy" to StyleParams("Full Energy", "Peak-time, non-stop: only the hottest parts · 30–40 s per song · high-energy tracks first", 35.0, 30.0, 40.0, 4, 4, 2, "hook", "hook", energy = true),
        "club" to StyleParams("Club Mix", "Long, silky 16-bar blends · ~2.5 min per song", 150.0, null, null, 16, 16, 4, "entry", "start"),
        "full" to StyleParams("Full Songs", "Plays whole songs, blends each outro into the next intro", Double.POSITIVE_INFINITY, null, null, 16, 16, 8, "entry", "start"),
        "auto" to StyleParams("Auto", "The DJ decides: every mix is a surprise, with random blends, drops, echo-outs and vocal-over-music mashups · any song can come next", 45.0, 28.0, 62.0, 4, 8, 4, "hook", "hook", auto = true),
        // only a safety net: Custom is built from Settings.custom, see [resolve]
        "custom" to CustomVibe().style(),
    )

    fun style(s: Style): StyleParams = STYLES.getValue(s.id)
    /** The style the settings ask for right now (JS resolveStyle). Use this, not [style]: Custom is built from the user's settings. */
    fun resolve(s: Settings): StyleParams = if (s.style == Style.CUSTOM) s.customStyle else style(s.style)

    // ---------------------------------------------------------------- Auto: one random transition
    val AUTO_MODES: List<Pair<String, Int>> = listOf(
        "blend" to 26, "long" to 6, "drums" to 5, "mashupIn" to 20, "mashupOut" to 16, "cut-echo" to 10, "cut-reverb" to 8, "cut-filter" to 5,
    )

    fun <T> weightedPick(table: List<Pair<T, Double>>, random: Random): T {
        var total = 0.0
        for ((_, w) in table) total += w
        var r = random.nextDouble() * total
        for ((v, w) in table) { r -= w; if (r < 0) return v }
        return table.last().first
    }

    fun rollAuto(random: Random = Random.Default): AutoRoll {
        val mode = weightedPick(AUTO_MODES.map { it.first to it.second.toDouble() }, random)
        val mash = mode == "mashupIn" || mode == "mashupOut"
        val L = if (mash) (if (random.nextDouble() < 0.4) 16 else 8)
        else if (mode == "long") 16 else if (mode == "drums") 4
        else weightedPick(listOf(4 to 2.0, 8 to 5.0, 16 to 2.0), random)
        val playSec = (24 + floor(random.nextDouble() * 56)).toDouble() // 24-79 s between swaps
        val spread = max(6.0, Math.round(playSec * 0.25).toDouble())
        val entry = if (random.nextDouble() < 0.65) "hook" else "entry"
        val style = StyleParams("Auto", "", playSec, playSec - spread, playSec + spread, 4, L, if (L >= 8) 4 else 2, entry, "hook", auto = true)
        return AutoRoll(mode, L, style)
    }

    /** up to 10 % apart: both decks glide half-way (<=5 % each), slowly */
    const val MAX_TEMPO_DIFF = 0.10

    // ---------------------------------------------------------------- bars & beats
    fun barLen(a: Analysis): Double = 240 / a.bpm

    fun barTime(a: Analysis, b: Int): Double = barTime(a, b.toDouble())
    fun barTime(a: Analysis, b: Double): Double {
        val n = a.barTimes.size - 1
        if (b < 0) return a.barTimes[0] + b * barLen(a)
        if (b <= n) {
            val i = floor(b).toInt()
            val f = b - i
            if (f == 0.0 || i >= n) return a.barTimes[min(i, n)] + (if (i >= n) (b - n) * barLen(a) else 0.0)
            return a.barTimes[i] * (1 - f) + a.barTimes[i + 1] * f
        }
        return a.barTimes[n] + (b - n) * barLen(a)
    }

    fun beatTime(a: Analysis, j: Int): Double = beatTime(a, j.toDouble())
    fun beatTime(a: Analysis, j: Double): Double {
        val bs = a.beats
        val n = bs.size
        val p = 60 / a.bpm
        if (j < 0) return bs[0] + j * p
        if (j >= n - 1) return bs[n - 1] + (j - (n - 1)) * p
        val i = floor(j).toInt()
        val f = j - i
        return bs[i] * (1 - f) + bs[i + 1] * f
    }

    fun barToBeat(a: Analysis, b: Int): Int = a.downbeatPhase + 4 * b

    fun barAtPos(a: Analysis, pos: Double): Int {
        val bt = a.barTimes
        if (pos < bt[0]) return floor((pos - bt[0]) / barLen(a)).toInt()
        var lo = 0
        var hi = bt.size - 1
        if (pos >= bt[hi]) return hi + floor((pos - bt[hi]) / barLen(a)).toInt()
        while (hi - lo > 1) {
            val m = (lo + hi) shr 1
            if (bt[m] <= pos) lo = m else hi = m
        }
        return lo
    }

    fun sectionAt(a: Analysis, bar: Int) = a.sections.firstOrNull { bar >= it.start && bar < it.end }
    fun isSectionStart(a: Analysis, bar: Int) = a.sections.any { it.start == bar }

    // ---------------------------------------------------------------- compatibility
    fun tempoMatch(aBpm: Double, bBpm: Double, maxDiff: Double = MAX_TEMPO_DIFF): TempoMatch {
        var bq = 0.0
        var bd = 0.0
        var first = true
        for (q in doubleArrayOf(1.0, 2.0, 0.5)) {
            val d = ln((bBpm * q) / aBpm)
            if (first || abs(d) < abs(bd) - 1e-9) { bq = q; bd = d; first = false }
        }
        return TempoMatch(bq, bd, 1 / bq, abs(bd) <= ln(1 + maxDiff))
    }

    data class Camelot(val num: Int, val letter: Char)

    fun camelotOf(pc: Int, mode: String): Camelot {
        val majPc = if (mode == "major") pc else (pc + 3) % 12
        return Camelot((((majPc * 7) % 12) + 7) % 12 + 1, if (mode == "major") 'B' else 'A')
    }

    fun camelotCompat(a: Camelot, b: Camelot): Double {
        val dn = (((b.num - a.num) % 12) + 12) % 12
        val step = if (dn > 6) dn - 12 else dn
        if (a.letter == b.letter) {
            if (step == 0) return 1.0
            if (abs(step) == 1) return 0.9
            if (step == 2) return 0.6
            if (dn == 7) return 0.45
            if (abs(step) == 2) return 0.4
            return 0.12
        }
        if (step == 0) return 0.85
        if ((a.letter == 'A' && step == 1) || (a.letter == 'B' && step == -1)) return 0.55
        if (abs(step) == 1) return 0.45
        return 0.1
    }

    /** semis = pitch shift applied to B relative to A (vinyl-style tempo change) */
    fun keyScore(kA: KeyInfo?, kB: KeyInfo?, semis: Double = 0.0): Double {
        if (kA == null || kB == null) return 0.5
        val r = jsRound(semis)
        val frac = abs(semis - r)
        val pcB = (((kB.pc + r.toInt()) % 12) + 12) % 12
        var s = camelotCompat(camelotOf(kA.pc, kA.mode), camelotOf(pcB, kB.mode))
        s *= 1 - 1.1 * frac // detuned between keys sounds sour
        val conf = min(kA.conf, kB.conf)
        if (conf < 0.2) s = max(s, 0.55)
        return max(0.0, s)
    }

    /** JS Math.round (half rounds up, towards +Infinity). */
    internal fun jsRound(x: Double): Double = floor(x + 0.5)

    fun mixScore(a: Analysis, b: Analysis, settings: Settings): MixScore {
        val st = resolve(settings)
        val tm = tempoMatch(a.bpm, b.bpm, st.custom?.maxTempo ?: MAX_TEMPO_DIFF)
        val tempoS = if (tm.ok) exp(-((tm.d / 0.035) * (tm.d / 0.035))) else 0.0
        val semis = if (tm.ok) 12 * log2(exp(-tm.d)) else 0.0
        val keyS = if (settings.harmonic) keyScore(a.key, b.key, semis) * (if (tm.ok) 1.0 else 0.6) else 0.6
        val energyS: Double
        val total: Double
        if (st.energy) {
            // peak time: keep the floor at the top - anything at least as hot as now is perfect, low-energy songs drop to the back
            val target = max(0.62, a.energy - 0.04)
            energyS = if (b.energy >= target) 1.0 else 1 - min(1.0, (target - b.energy) * 3)
            total = 0.36 * tempoS + (if (settings.harmonic) 0.3 else 0.1) * keyS + 0.34 * energyS - (if (b.energy < 0.45) 0.25 else 0.0)
        } else {
            val target = if (st.custom?.windDown == true) max(0.0, a.energy - 0.06) else min(1.0, a.energy + 0.03) // gentle upward energy arc (Custom can wind down instead)
            energyS = 1 - min(1.0, abs(b.energy - target) * 2.2)
            total = 0.42 * tempoS + (if (settings.harmonic) 0.38 else 0.1) * keyS + 0.2 * energyS
        }
        return MixScore(total, tempoS, keyS, energyS, tm, semis)
    }

    /** Pick the next item (JS chooseNext). */
    fun <T> chooseNext(curA: Analysis?, cands: List<Candidate<T>>, settings: Settings, random: Random = Random.Default): Candidate<T>? {
        if (cands.isEmpty()) return null
        val pinned = cands.filter { it.pinned }
        if (pinned.isNotEmpty()) return pinned.minBy { it.rank ?: it.index.toLong() }
        val st = resolve(settings)
        val wild = st.custom?.wild ?: 0.0
        if (st.auto || (curA != null && wild > 0 && random.nextDouble() < wild)) {
            // Auto (and Custom's surprise picks): any song can come next. Songs that mix well with the current one are only a bit more likely, so there are
            // plenty of surprises, but also enough real blends and mashups
            if (curA == null) return cands.random(random)
            return weightedPick(cands.map { it to 0.35 + mixScore(curA, it.a, settings).total }, random)
        }
        if (!settings.smart || curA == null) return if (settings.shuffle) cands.random(random) else cands.minBy { it.index }
        // two-step look-ahead: also value how well the candidate leads on to the rest of the set,
        // so tempo/key outliers don't get stranded and force a hard cut later
        val pool = if (cands.size > 60) cands.shuffled(random).take(60) else cands
        val bias = if (settings.shuffle) 0.0 else 0.004 // without shuffle, prefer the order the songs were added in
        val scored = cands.map { c ->
            var s = mixScore(curA, c.a, settings).total - c.index * bias + random.nextDouble() * 0.03
            if (cands.size > 2) {
                var ahead = 0.0
                for (d in pool) if (d !== c) ahead = max(ahead, mixScore(c.a, d.a, settings).total)
                s += 0.35 * ahead
            }
            c to s
        }.sortedByDescending { it.second }
        if (!settings.shuffle) return scored[0].first
        // shuffle: any of the few best-fitting songs, so the order changes every set but every mix still fits
        val top = scored[0].second
        return scored.filter { it.second >= top - SHUFFLE_MARGIN }.take(SHUFFLE_TOP).random(random).first
    }

    /** Shuffle picks at random among the songs that fit (nearly) as well as the best one. */
    const val SHUFFLE_MARGIN = 0.1
    const val SHUFFLE_TOP = 5

    /** Where the incoming track should become "the" track (the swap / drop point). kind = "blend" | "cut". */
    fun entryBarFor(b: Analysis, style: Style, kind: String = "blend"): Int = entryBarFor(b, style(style), kind)

    fun entryBarFor(b: Analysis, st: StyleParams, kind: String = "blend"): Int {
        val first = b.firstMusicBar
        var e: Int = if (st.entry == "hook") b.hookBar
        else if (kind == "cut" && (st === STYLES["full"] || st.custom?.vibe?.whole == true)) first
        else if (b.entryBar <= first + 40) b.entryBar else b.hookBar
        if (kind == "blend" && e - first < 4) {
            val nxt = b.sections.map { it.start }.filter { it >= first + 4 && it <= first + 16 }.minOrNull()
            e = nxt ?: (first + 8)
        }
        // leave enough song after the entry for a full play window (seconds, so slow songs work too)
        val room = if (st.maxSec != null) ceil((st.maxSec + 6) / barLen(b)).toInt() else 12
        return max(first, min(e, b.lastMusicBar - room))
    }

    /**
     * Choose the outgoing exit bar S (swap point). minBar = earliest legal bar.
     * urgent: NOW = "mix now" (next phrase), SKIP = next bar, any bar.
     */
    fun chooseExitBar(a: Analysis, style: Style, startBar: Int, minBar: Int, needAfter: Int, urgent: Urgency = Urgency.NONE): Int? =
        chooseExitBar(a, style(style), startBar, minBar, needAfter, urgent)

    fun chooseExitBar(a: Analysis, st: StyleParams, startBar: Int, minBar: Int, needAfter: Int, urgent: Urgency = Urgency.NONE): Int? {
        val maxBar = min(a.lastMusicBar + 1, a.nBars) - max(1, min(needAfter, 2))
        if (minBar > maxBar) return null
        var target: Int = if (urgent.truthy) minBar
        else if (st.playSec == Double.POSITIVE_INFINITY) a.lastMusicBar + 1 - needAfter
        else barAtPos(a, barTime(a, startBar) + st.playSec)
        target = max(minBar, min(maxBar, target))
        // hard play-time window (Hook Party 40-50 s, Full Energy 30-40 s), measured swap to swap
        var wLo = Int.MIN_VALUE
        var wHi = Int.MAX_VALUE
        var windowed = false
        if (!urgent.truthy && st.minSec != null && st.maxSec != null) {
            val t0 = barTime(a, startBar)
            val tLo = t0 + st.minSec - 0.5
            val tHi = t0 + st.maxSec + 0.5
            var lo = barAtPos(a, tLo)
            if (barTime(a, lo) < tLo) lo++
            val hi = barAtPos(a, tHi)
            if (max(lo, minBar) <= min(hi, maxBar)) { wLo = lo; wHi = hi; windowed = true }
        }
        fun pick(strictGrid: Boolean): Int? {
            var best: Int? = null
            var bestS = Double.NEGATIVE_INFINITY
            for (c in max(minBar, wLo)..min(maxBar, wHi)) {
                val g = c - a.phraseOffset
                val onGrid4 = ((g % 4) + 4) % 4 == 0
                val sec = isSectionStart(a, c)
                if (strictGrid && urgent != Urgency.SKIP && !onGrid4 && !sec) continue
                var s = scoreExit(a, st, c, g, sec, target, urgent, needAfter)
                if (!onGrid4 && !sec) s -= 3
                if (s > bestS) { bestS = s; best = c }
            }
            return best
        }
        return pick(true) ?: (if (windowed) pick(false) else null)
    }

    private fun intense(a: Analysis, i: Int): Boolean = i >= 0 && i < a.intense.size && a.intense[i] != 0

    private fun scoreExit(a: Analysis, st: StyleParams, c: Int, g: Int, sec: Boolean, target: Int, urgent: Urgency, needAfter: Int): Double {
        var s = -abs(c - target) * (if (urgent == Urgency.SKIP) 12.0 else if (urgent.truthy) 1.5 else if (st.playSec == Double.POSITIVE_INFINITY) 0.35 else 0.22) // skip: the very next bar
        if (sec) s += 2.5
        if (((g % 8) + 8) % 8 == 0) s += 1.2
        if (((g % 16) + 16) % 16 == 0) s += 0.6
        val before = sectionAt(a, c - 1)
        val after = sectionAt(a, c)
        if (before != null && after != null && before !== after) {
            if (after.energy < before.energy - 1.5) s += 1.2 // natural exit: energy drops
            if (before.label == "hook" || before.label == "chorus") s += 0.8 // leave right after a hook
        }
        if (c >= a.lastMusicBar - 1 && needAfter > 1) s -= 2
        if (st.energy) {
            // peak time: get out while it's still hot - before a breakdown, never in the middle of one
            val hotBefore = intense(a, c - 1) && intense(a, c - 2)
            if (hotBefore && !intense(a, c)) s += 2.2
            if (!intense(a, c - 1) && !intense(a, c - 2)) s -= 1.5
        }
        return s
    }
}
