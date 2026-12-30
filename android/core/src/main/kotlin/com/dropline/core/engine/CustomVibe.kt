package com.dropline.core.engine

import kotlinx.serialization.Serializable
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * The Custom vibe's settings (JS `settings.custom`; same names, limits and presets as web/planner.js CUSTOM_*).
 * Everything the engine reads goes through [clean] first, so saved or hand-made values can't break a mix.
 */
@Serializable
data class CustomVibe(
    /** Song length: seconds from one swap to the next, or whole songs. */
    val whole: Boolean = false,
    val minSec: Int = 40,
    val maxSec: Int = 50,
    val randomLen: Boolean = false,
    val entry: String = "hook",          // hook | entry (main beat) | mix (either)
    val firstEntry: String = "hook",     // hook | start
    /** Blending: bars, bars, % of the new vocal heard before the swap, biggest tempo gap in %. */
    val blend: Int = 8,
    val vary: Boolean = false,
    val fade: Int = 4,
    val vocal: Int = 16,
    val tempo: Int = 10,
    val sweep: Boolean = true,
    val ride: Boolean = true,
    val tail: Boolean = true,
    /** How often each kind of transition is used (relative weights). */
    val wBlend: Int = 100,
    val wDrums: Int = 0,
    val wMashIn: Int = 0,
    val wMashOut: Int = 0,
    val wEcho: Int = 0,
    val wReverb: Int = 0,
    val wFilter: Int = 0,
    /** Drops: build-up bars, echo and reverb amount in %. */
    val build: Int = 2,
    val fxAmt: Int = 100,
    /** Next song: down | natural | peak, and % of songs picked as a surprise. */
    val flow: String = "natural",
    val wild: Int = 0,
) {
    /** A slider's limits: [min]..[max] in steps of [step]. */
    data class Range(val min: Int, val max: Int, val step: Int) {
        fun fit(v: Int): Int = max(min, min(max, min + Math.round((v - min).toDouble() / step).toInt() * step))
    }

    fun clean(): CustomVibe {
        val lo = MIN_SEC.fit(minSec)
        fun w(v: Int) = WEIGHT.fit(v)
        return copy(
            minSec = lo, maxSec = max(MAX_SEC.fit(maxSec), lo + GAP),
            entry = if (entry in ENTRIES) entry else "hook", firstEntry = if (firstEntry in FIRST_ENTRIES) firstEntry else "hook",
            blend = BLEND.fit(blend), fade = FADE.fit(fade), vocal = VOCAL.fit(vocal), tempo = TEMPO.fit(tempo),
            wBlend = w(wBlend), wDrums = w(wDrums), wMashIn = w(wMashIn), wMashOut = w(wMashOut), wEcho = w(wEcho), wReverb = w(wReverb), wFilter = w(wFilter),
            build = BUILD.fit(build), fxAmt = FX_AMT.fit(fxAmt), flow = if (flow in FLOWS) flow else "natural", wild = WILD.fit(wild),
        )
    }

    /** The two length sliders push each other along instead of blocking. */
    fun withMinSec(v: Int): CustomVibe = copy(minSec = v, maxSec = max(maxSec, v + GAP)).clean()
    fun withMaxSec(v: Int): CustomVibe = copy(maxSec = v, minSec = max(MIN_SEC.min, min(minSec, v - GAP))).clean()

    /**
     * How likely each kind of transition is (JS customModes). Echo and reverb need FX transitions; with nothing left it is a plain blend.
     */
    fun modes(fx: Boolean): List<Pair<String, Double>> {
        val t = listOf(
            "blend" to wBlend, "drums" to wDrums, "mashupIn" to wMashIn, "mashupOut" to wMashOut,
            "cut-echo" to (if (fx) wEcho else 0), "cut-reverb" to (if (fx) wReverb else 0), "cut-filter" to wFilter,
        ).map { it.first to it.second.toDouble() }
        return if (t.any { it.second > 0 }) t else listOf("blend" to 1.0)
    }

    /** Whole percentages per transition mode, for the UI. */
    fun shares(fx: Boolean): Map<String, Int> {
        val m = modes(fx)
        val total = m.sumOf { it.second }
        return m.associate { it.first to Math.round(100 * it.second / total).toInt() }
    }

    /** About how long a song has to play before a blend this long can finish (at 124 BPM). */
    val needsSec: Int get() = Math.round((fade + blend + 2) * 240 / 124.0 + 4).toInt()

    /** Same next song? Only these settings change which song comes next. */
    fun samePicks(o: CustomVibe): Boolean = flow == o.flow && wild == o.wild && tempo == o.tempo

    /** JS customStyle: these settings as a style the planner and engine understand. */
    fun style(): StyleParams {
        val c = clean()
        return StyleParams(
            "Custom", "", if (c.whole) Double.POSITIVE_INFINITY else (c.minSec + c.maxSec) / 2.0,
            if (c.whole) null else c.minSec.toDouble(), if (c.whole) null else c.maxSec.toDouble(),
            4, c.blend, c.fade, if (c.entry == "mix") "hook" else c.entry, c.firstEntry, energy = c.flow == "peak",
            custom = CustomParams(c, windDown = c.flow == "down", wild = c.wild / 100.0, maxTempo = c.tempo / 100.0, midIn = c.vocal / 100.0, fxAmt = c.fxAmt / 100.0),
        )
    }

    companion object {
        val MIN_SEC = Range(20, 290, 5)
        val MAX_SEC = Range(30, 300, 5)
        val BLEND = Range(4, 32, 4)
        val FADE = Range(1, 8, 1)
        val VOCAL = Range(0, 40, 1)      // above 40 two singers would clash in the swap
        val TEMPO = Range(0, 10, 1)
        val BUILD = Range(1, 4, 1)
        val FX_AMT = Range(30, 130, 5)
        val WILD = Range(0, 100, 5)
        val WEIGHT = Range(0, 100, 1)
        /** The longest play time stays at least this far above the shortest, so there is always a phrase to leave on. */
        const val GAP = 10
        val ENTRIES = listOf("hook", "entry", "mix")
        val FIRST_ENTRIES = listOf("hook", "start")
        val FLOWS = listOf("down", "natural", "peak")

        /** Each built-in vibe as Custom settings: the starting points to tweak from (JS CUSTOM_PRESETS). */
        val PRESETS: Map<Style, CustomVibe> = linkedMapOf(
            Style.HOOKS to CustomVibe(),
            Style.ENERGY to CustomVibe(minSec = 30, maxSec = 40, blend = 4, fade = 2, flow = "peak"),
            Style.CLUB to CustomVibe(minSec = 120, maxSec = 180, blend = 16, entry = "entry", firstEntry = "start"),
            Style.FULL to CustomVibe(whole = true, minSec = 120, maxSec = 180, blend = 16, fade = 8, tail = false, entry = "entry", firstEntry = "start"),
            Style.AUTO to CustomVibe(
                minSec = 25, maxSec = 80, randomLen = true, entry = "mix", blend = 16, vary = true,
                wBlend = 32, wDrums = 5, wMashIn = 20, wMashOut = 16, wEcho = 10, wReverb = 8, wFilter = 5, wild = 100,
            ),
        )

        /** One Custom transition: like [Planner.rollAuto], but only from what the user allows (JS rollCustom). */
        fun roll(base: StyleParams, fx: Boolean, random: Random): AutoRoll {
            val p = base.custom!!
            val c = p.vibe
            val modes = c.modes(fx)
            val mode = Planner.weightedPick(modes, random)
            var len = c.blend
            if (c.vary) { val lens = listOf(4, 8, 16, 24, 32).filter { it <= c.blend }; len = lens[floor(random.nextDouble() * lens.size).toInt()] }
            if (mode == "mashupIn" || mode == "mashupOut") len = max(8, len) // a mashup needs room to be heard
            val cuts = modes.filter { it.second > 0 && it.first.startsWith("cut-") }.map { it.first.substring(4) to it.second }
            var st = base.copy(blend = len, custom = p.copy(cuts = cuts))
            if (c.entry == "mix") st = st.copy(entry = if (random.nextDouble() < 0.5) "hook" else "entry")
            if (c.randomLen && !c.whole) {
                // a new length for every song, with a little room around it to leave on a phrase, never outside the user's limits
                val t = c.minSec + random.nextDouble() * (c.maxSec - c.minSec)
                val room = max(GAP / 2.0, t * 0.15)
                val lo = max(c.minSec.toDouble(), min(t - room, (c.maxSec - GAP).toDouble()))
                val hi = min(c.maxSec.toDouble(), max(t + room, (c.minSec + GAP).toDouble()))
                st = st.copy(playSec = t, minSec = lo, maxSec = hi)
            }
            return AutoRoll(mode, len, st, key = p.key(fx))
        }
    }
}

/** The parts of a style only Custom changes ([StyleParams.custom] is null for the built-in vibes). */
data class CustomParams(
    val vibe: CustomVibe,
    val windDown: Boolean,
    val wild: Double,
    val maxTempo: Double,
    val midIn: Double,
    val fxAmt: Double,
    /** The drops the user allows, used when a blend isn't possible. */
    val cuts: List<Pair<String, Double>> = emptyList(),
) {
    /** A roll made with other settings than these is thrown away. */
    fun key(fx: Boolean): Any = vibe to fx
}
