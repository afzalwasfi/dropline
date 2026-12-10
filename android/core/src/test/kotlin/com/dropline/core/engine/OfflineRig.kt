package com.dropline.core.engine

import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import kotlinx.coroutines.Dispatchers
import kotlin.random.Random

/** Offline engine harness: manual ticks, instant loads, mono probes like web/smoothtest.html. */
class OfflineRig(
    seed: Int = 1,
    settings: Settings = Settings(),
    val hooks: FakeHooks = FakeHooks({ error("no pcm") }),
    val sr: Int = EngineFixtures.SR,
) {
    val engine = DropLineEngine(sr, hooks, Dispatchers.Unconfined, Dispatchers.Unconfined, Random(seed), autoTick = false)

    // probe channels (mono = 0.5 * (L + R), like a channelCount=1 explicit GainNode)
    var capture = false
    var bus = FloatArray(0); var lim = FloatArray(0)
    val deckTrim = arrayOf(FloatArray(0), FloatArray(0))
    val deckFader = arrayOf(FloatArray(0), FloatArray(0))
    var len = 0
    val out = FloatArray(512 * 2)

    init {
        engine.settings = settings
        hooks.clock = { engine.debugNow }
    }

    fun enableCapture(seconds: Double) {
        val n = (seconds * sr).toInt() + 4096
        bus = FloatArray(n); lim = FloatArray(n)
        for (i in 0..1) { deckTrim[i] = FloatArray(n); deckFader[i] = FloatArray(n) }
        for (d in engine.decks) {
            d.probeTrimL = DoubleArray(Deck.SUB); d.probeTrimR = DoubleArray(Deck.SUB)
            d.probeFaderL = DoubleArray(Deck.SUB); d.probeFaderR = DoubleArray(Deck.SUB)
        }
        capture = true
        engine.probe = { _, n, bl, br, ll, lr ->
            if (len + n <= bus.size) {
                for (i in 0 until n) {
                    bus[len + i] = (0.5 * (bl[i] + br[i])).toFloat()
                    lim[len + i] = (0.5 * (ll[i] + lr[i])).toFloat()
                    for (k in 0..1) {
                        val d = engine.decks[k]
                        deckTrim[k][len + i] = (0.5 * (d.probeTrimL!![i] + d.probeTrimR!![i])).toFloat()
                        deckFader[k][len + i] = (0.5 * (d.probeFaderL!![i] + d.probeFaderR!![i])).toFloat()
                    }
                }
                len += n
            }
        }
    }

    /** Render [seconds] of audio in 512-frame blocks, ticking every ~50 ms if [tick]. */
    fun render(seconds: Double, tick: Boolean = false, onBlock: ((FloatArray, Int) -> Unit)? = null) {
        val total = (seconds * sr).toLong()
        var done = 0L
        var sinceTick = 0
        while (done < total) {
            val n = minOf(512L, total - done).toInt()
            engine.render(out, n)
            onBlock?.invoke(out, n)
            done += n
            sinceTick += n
            if (tick && sinceTick >= 2205) { sinceTick = 0; engine.tick() }
        }
    }

    fun setCurrent(m: MixTrack, pcm: Pcm, startBar: Int, at: Double = 0.05) = engine.debugSetCurrent(m, pcm, startBar, at)
}
