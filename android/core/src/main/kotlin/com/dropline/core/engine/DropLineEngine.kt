package com.dropline.core.engine

import com.dropline.core.engine.Planner.barAtPos
import com.dropline.core.engine.Planner.barTime
import com.dropline.core.engine.Planner.barToBeat
import com.dropline.core.engine.Planner.beatTime
import com.dropline.core.engine.Planner.chooseExitBar
import com.dropline.core.engine.Planner.entryBarFor
import com.dropline.core.engine.Planner.keyScore
import com.dropline.core.engine.Planner.tempoMatch
import com.dropline.core.model.Analysis
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Native port of web/engine.js (Engine class).
 *
 * Threading:
 *  - [render] runs on the audio thread. It takes [lock] once per call, renders in 32-frame
 *    sub-blocks (automation sample-accurate at sub-block edges, gains interpolated per sample) and
 *    never allocates or blocks on I/O. Output taps are called after the lock is released.
 *  - control logic ([tick], every ~50 ms, plus load continuations) runs on the engine's own
 *    single control thread (or [controlDispatcher]); it takes the same lock while it changes the
 *    timeline, and releases it before calling app hooks (pickNext / shouldReplan / onEvent), so the
 *    app can call back into the engine from its hooks without deadlocks.
 *  - loads run on [loadDispatcher], raced against the JS time limit (soft timeout -> LoadSlow).
 *  - events are delivered in order on the control thread.
 *
 * The engine clock is frames rendered / sampleRate; while paused, render outputs silence and the
 * clock stops, exactly like a suspended AudioContext.
 */
class DropLineEngine(
    override val sampleRate: Int,
    private val hooks: EngineHooks,
    controlDispatcher: CoroutineDispatcher? = null,
    private val loadDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val random: Random = Random.Default,
    /** false = the owner calls [tick] itself (offline tests). */
    private val autoTick: Boolean = true,
    private val tickIntervalMs: Long = 50,
) : MixEngine {

    internal class Cur(val deck: Deck, val item: MixTrack, val startBar: Int) {
        val a: Analysis get() = item.a
        /** Auto: this transition's random roll, made once per outgoing song so re-plans keep it. */
        var auto: AutoRoll? = null
    }

    internal class Plan(
        val kind: String, val variant: String, var label: String,
        val L: Int, val F: Int, val S: Int?, val E: Int,
        val tm: TempoMatch, val keyScore: Double, val semis: Double, val rOut: Double, val rIn: Double,
        val tS0: Double, var tSw: Double, var tEnd: Double, var tFree: Double,
        val firstEventTime: Double, val preGlideT: Double?,
        val outDeck: Deck, val inDeck: Deck, val outgoing: Cur, val incoming: Cur,
        /** Custom: the settings a blend was made with (a Skip that finishes it early keeps to them). */
        val custom: CustomParams? = null,
    ) {
        var swapped = false
        var fast = false
        fun info() = PlanInfo(
            kind = kind, variant = variant, label = label, outgoing = outgoing.item, incoming = incoming.item,
            outDeck = outDeck.index, inDeck = inDeck.index, bars = L, exitBar = S, entryBar = E,
            keyScore = keyScore, rateOut = rOut, rateIn = rIn, tStart = tS0, tSwap = tSw, tEnd = tEnd, tFree = tFree, swapped = swapped,
        )
    }

    private val lock = Object()

    // ---------------------------------------------------------------- audio graph
    internal val decks = arrayOf(Deck(sampleRate, 0), Deck(sampleRate, 1))
    private val busGain = 0.85
    private val revOutGain = 0.5
    private val limiter = Limiter(sampleRate)
    private val reverb = Reverb(sampleRate)
    private var volume = 1.0
    private var volumeTarget = 1.0
    private val volCoef = 1 - exp(-1.0 / (0.05 * sampleRate)) // setTargetAtTime(v, now, 0.05)

    private val sub = Deck.SUB
    private val busL = DoubleArray(sub); private val busR = DoubleArray(sub)
    private val revL = DoubleArray(sub); private val revR = DoubleArray(sub)
    private val preL = DoubleArray(sub); private val preR = DoubleArray(sub)
    private val chunk = 4096
    private val tapBuf = FloatArray(chunk * 2)
    @Volatile private var taps: Array<(FloatArray, Int) -> Unit> = emptyArray()

    // spectrum (master after volume, like the JS AnalyserNode)
    private val specN = 2048
    private val specRing = FloatArray(specN)
    private var specPos = 0
    private val specLock = Object()
    private val specFft = Fft(specN)
    private val specRe = DoubleArray(specN); private val specIm = DoubleArray(specN)
    private val specSmooth = DoubleArray(specN / 2)
    private val specWin = DoubleArray(specN) { val x = it.toDouble() / specN; 0.42 - 0.5 * cos(2 * PI * x) + 0.08 * cos(4 * PI * x) }
    private val bandEdges: IntArray = IntArray(65) { b ->
        val f = 30.0 * (16000.0 / 30.0).pow(b / 64.0)
        min(specN / 2 - 1, max(1, (f * specN / sampleRate).toInt()))
    }

    // ---------------------------------------------------------------- control state (guarded by lock)
    private var clockFrames = 0L
    private var cur: Cur? = null
    private var plan: Plan? = null
    private var running = false
    private var busy = false
    private var urgent = Urgency.NONE
    private var failCount = 0
    private var retryAt = 0.0
    private var lastBetterCheck = 0.0
    private var settingsField = Settings()
    private val pendingEvents = ArrayList<EngineEvent>()

    /** Test hooks. */
    internal var debugVariant: String? = null
    internal var why: String? = null
    internal var probe: ((t0: Double, n: Int, busL: DoubleArray, busR: DoubleArray, limL: DoubleArray, limR: DoubleArray) -> Unit)? = null

    // ---------------------------------------------------------------- threads
    private val ownDispatcher: ExecutorCoroutineDispatcher? =
        if (controlDispatcher == null) Executors.newSingleThreadExecutor { r -> Thread(r, "DropLine-engine").apply { isDaemon = true } }.asCoroutineDispatcher() else null
    private val control: CoroutineDispatcher = controlDispatcher ?: ownDispatcher!!
    private val scope = CoroutineScope(SupervisorJob() + control)
    private var ticker: Job? = null

    private class LoadTimeout : Exception("load timeout")

    // ================================================================= public API
    override var settings: Settings
        get() = synchronized(lock) { settingsField }
        set(v) { synchronized(lock) { settingsField = v } }

    override val isRunning: Boolean get() = synchronized(lock) { running }

    override fun start() {
        synchronized(lock) { running = true }
        if (autoTick) {
            synchronized(lock) {
                if (ticker == null) ticker = scope.launch { while (isActive) { safeTick(); delay(tickIntervalMs) } }
            }
        } else tick()
    }

    override fun pause() {
        synchronized(lock) { running = false; emit(EngineEvent.StateChanged) }
        postFlush()
    }

    override fun resume() {
        synchronized(lock) { running = true; emit(EngineEvent.StateChanged) }
        postFlush()
    }

    override fun setVolume(v: Float) { synchronized(lock) { volumeTarget = v.toDouble() } }

    override fun mixNow(): Boolean {
        val r = synchronized(lock) {
            val p = plan
            if (cur == null) false
            else if (p != null && p.swapped) { if (urgent == Urgency.NONE) urgent = Urgency.NOW; true } // right after the tail
            else if (p != null && !cancelPlan()) false
            else { urgent = Urgency.NOW; true }
        }
        postFlush()
        return r
    }

    /**
     * Skip the playing song: SKIPPING (drops into the next track within ~1-2 bars), FINISHING (a blend
     * was underway: it is completed early), QUEUED (new song just started, the previous one is still
     * fading: skips as soon as that's done), MIXING (a cut is happening right now).
     */
    override fun skip(): SkipResult {
        val r = synchronized(lock) {
            val p = plan
            if (cur == null) SkipResult.IDLE
            else if (p != null && p.swapped) {
                // the new song only just started and the old one is still fading: cut that tail short so the
                // deck frees up now, then skip as soon as the next song is loaded
                val now = now(); val o = p.outDeck
                if (p.tFree > now + 0.5) {
                    for (prm in arrayOf(o.fader, o.echoSend, o.revSend, o.echoOut)) { prm.cancelAndHoldAtTime(now + 0.02); prm.linearRampToValueAtTime(0.0, now + 0.3) }
                    p.tFree = now + 0.35; p.tEnd = min(p.tEnd, now + 0.3)
                }
                urgent = Urgency.SKIP
                SkipResult.QUEUED
            }
            else if (p != null && !cancelPlan()) { if (fastFinish(p)) SkipResult.FINISHING else SkipResult.MIXING }
            else { urgent = Urgency.SKIP; SkipResult.SKIPPING }
        }
        postFlush()
        return r
    }

    override fun replan() {
        synchronized(lock) { if (plan != null) cancelPlan() }
        postFlush()
    }

    override fun snapshot(): EngineSnapshot = synchronized(lock) {
        val now = now()
        val p = plan
        val c = cur
        val ds = decks.map { d ->
            val has = d.item != null
            val isLive = c != null && c.deck === d
            val isCue = p != null && p.inDeck === d && !p.swapped
            val isOut = p != null && p.outDeck === d && p.swapped
            val role = if (isLive) "LIVE" else if (isCue) (if (now >= p!!.tS0) "MIXING IN" else "CUED") else if (isOut) "MIXING OUT" else if (has) "LOADED" else "IDLE"
            val hp = d.hpf.valueAt(now); val lp = d.lpf.valueAt(now)
            val filt = max(ln(max(hp, 1e-3) / 10) / ln(100.0), ln(d.nyq / max(lp, 1e-3)) / ln(80.0))
            DeckSnapshot(
                index = d.index, track = d.item,
                position = if (has) max(0.0, d.posAt(now)) else 0.0,
                rate = if (has) d.rateAt(now) else 1.0,
                low = d.low.valueAt(now).toFloat(), mid = d.mid.valueAt(now).toFloat(), high = d.high.valueAt(now).toFloat(),
                filter = filt.coerceIn(0.0, 1.0).toFloat(),
                fx = min(1.0, max(d.echoSend.valueAt(now), d.revSend.valueAt(now)) * 1.2).toFloat(),
                fader = d.fader.valueAt(now).toFloat(),
                role = role,
            )
        }
        EngineSnapshot(now, running, c?.item, p?.info(), ds, c?.let { it.a.bpm * it.deck.rateAt(now) }, busy)
    }

    override fun addOutputTap(tap: (FloatArray, Int) -> Unit) { synchronized(lock) { taps = taps + tap } }
    override fun removeOutputTap(tap: (FloatArray, Int) -> Unit) { synchronized(lock) { taps = taps.filter { it !== tap }.toTypedArray() } }

    override fun spectrum(): FloatArray {
        synchronized(specLock) {
            synchronized(lock) {
                for (i in 0 until specN) specRe[i] = specRing[(specPos + i) % specN].toDouble()
            }
            for (i in 0 until specN) { specRe[i] *= specWin[i]; specIm[i] = 0.0 }
            specFft.transform(specRe, specIm)
            val tau = 0.78
            for (k in 0 until specN / 2) {
                val mag = sqrt(specRe[k] * specRe[k] + specIm[k] * specIm[k]) / specN
                specSmooth[k] = tau * specSmooth[k] + (1 - tau) * mag
            }
            // like getByteFrequencyData: dB in [-100, -30] -> 0..1, 64 log bands (30 Hz .. 16 kHz)
            val out = FloatArray(64)
            for (b in 0 until 64) {
                var m = 0.0
                for (k in bandEdges[b]..max(bandEdges[b], bandEdges[b + 1] - 1)) m = max(m, specSmooth[k])
                val db = 20 * log10(m + 1e-12)
                out[b] = ((db + 100) / 70).coerceIn(0.0, 1.0).toFloat()
            }
            return out
        }
    }

    override fun release() {
        synchronized(lock) { running = false; ticker?.cancel(); ticker = null }
        scope.cancel()
        ownDispatcher?.close()
    }

    // ================================================================= rendering (audio thread)
    override fun render(out: FloatArray, frames: Int) {
        var done = 0
        while (done < frames) {
            val n = min(chunk, frames - done)
            renderChunk(out, done, n)
            val t = taps
            for (tap in t) try { tap(tapBuf, n) } catch (_: Throwable) { }
            done += n
        }
    }

    private fun renderChunk(out: FloatArray, offset: Int, frames: Int) {
        synchronized(lock) {
            if (!running) {
                out.fill(0f, offset * 2, (offset + frames) * 2)
                tapBuf.fill(0f, 0, frames * 2)
                return
            }
            var done = 0
            while (done < frames) {
                val n = min(sub, frames - done)
                val t0 = clockFrames.toDouble() / sampleRate
                busL.fill(0.0, 0, n); busR.fill(0.0, 0, n); revL.fill(0.0, 0, n); revR.fill(0.0, 0, n)
                decks[0].render(t0, n, busL, busR, revL, revR)
                decks[1].render(t0, n, busL, busR, revL, revR)
                var revIn = false
                for (i in 0 until n) if (revL[i] != 0.0 || revR[i] != 0.0) { revIn = true; break }
                if (revIn || reverb.active) reverb.process(revL, revR, busL, busR, n, revOutGain)
                for (i in 0 until n) { busL[i] *= busGain; busR[i] *= busGain }
                val pr = probe
                if (pr != null) { System.arraycopy(busL, 0, preL, 0, n); System.arraycopy(busR, 0, preR, 0, n) }
                limiter.process(busL, busR, n)
                pr?.invoke(t0, n, preL, preR, busL, busR)
                var o = (offset + done) * 2
                var tp = done * 2
                for (i in 0 until n) {
                    volume += (volumeTarget - volume) * volCoef
                    val l = busL[i]; val r = busR[i]
                    tapBuf[tp++] = l.toFloat(); tapBuf[tp++] = r.toFloat()
                    val vl = (l * volume).toFloat(); val vr = (r * volume).toFloat()
                    out[o++] = vl; out[o++] = vr
                    specRing[specPos] = 0.5f * (vl + vr); specPos = (specPos + 1) and (specN - 1)
                }
                clockFrames += n
                done += n
            }
        }
    }

    // ================================================================= control (control thread)
    private fun now(): Double = clockFrames.toDouble() / sampleRate

    private fun emit(e: EngineEvent) { pendingEvents.add(e) }

    private fun flushEvents() {
        while (true) {
            val list = synchronized(lock) {
                if (pendingEvents.isEmpty()) return
                val c = ArrayList(pendingEvents); pendingEvents.clear(); c
            }
            for (e in list) try { hooks.onEvent(e) } catch (_: Throwable) { }
        }
    }

    private fun postFlush() {
        if (synchronized(lock) { pendingEvents.isEmpty() }) return
        scope.launch { flushEvents() }
    }

    private fun safeTick() { try { tick() } catch (e: CancellationException) { throw e } catch (_: Throwable) { } }

    private enum class Action { NONE, START_FRESH, PLAN_NEXT, BETTER_CHECK }

    /** One control step (JS tick). Called every ~50 ms by the engine's control thread, or by tests. */
    fun tick() {
        var betterPlan: Plan? = null
        val action = synchronized(lock) {
            val a = tickLocked()
            if (a == Action.BETTER_CHECK) betterPlan = plan
            a
        }
        flushEvents()
        var next = action
        if (action == Action.BETTER_CHECK) {
            val bp = betterPlan!!
            val better = try { hooks.shouldReplan(bp.info()) } catch (_: Throwable) { false }
            next = synchronized(lock) {
                if (better && plan === bp && now() < bp.firstEventTime - 8) { if (cancelPlan()) emit(EngineEvent.BetterCandidate) }
                if (!running || busy) Action.NONE else tickTail()
            }
            flushEvents()
        }
        when (next) {
            Action.START_FRESH -> startFresh()
            Action.PLAN_NEXT -> planNext()
            else -> {}
        }
    }

    private fun tickLocked(): Action {
        if (!running) return Action.NONE
        val now = now()
        val p = plan
        if (p != null) {
            if (!p.swapped && now >= p.tSw) {
                p.swapped = true
                val old = cur
                cur = p.incoming
                emit(EngineEvent.TrackStart(p.incoming.item, old?.item, p.info()))
            }
            if (now >= p.tFree) { p.outDeck.reset(); plan = null; emit(EngineEvent.StateChanged) }
        }
        if (busy) return Action.NONE
        val c = cur
        if (now < retryAt && !(c != null && plan == null && now >= c.deck.endTime() - 0.05)) return Action.NONE
        if (c == null) return if (plan == null) Action.START_FRESH else Action.NONE
        // a clearly better-matching track became ready before the mix starts -> re-plan
        val pl = plan
        if (pl != null && !pl.swapped && now - lastBetterCheck > 3) {
            lastBetterCheck = now
            if (now < pl.firstEventTime - 8) return Action.BETTER_CHECK
        }
        return tickTail()
    }

    private fun tickTail(): Action {
        val c = cur ?: return Action.NONE
        val now = now()
        if (plan == null && now >= c.deck.endTime() - 0.05) {
            c.deck.reset(); cur = null; urgent = Urgency.NONE
            emit(EngineEvent.TrackEnd(c.item))
            return Action.NONE
        }
        return if (plan == null) Action.PLAN_NEXT else Action.NONE
    }

    private fun safePick(cur: MixTrack?): MixTrack? = try { hooks.pickNext(cur) } catch (_: Throwable) { null }

    private fun startFresh() {
        val next = safePick(null) ?: return
        synchronized(lock) { if (busy || cur != null || plan != null) return; busy = true }
        scope.launch {
            try {
                val pcm = load(next, null)
                synchronized(lock) {
                    if (cur != null || !running) return@synchronized
                    val deck = decks.firstOrNull { it.item == null } ?: decks[0]
                    deck.reset()
                    deck.load(next, pcm)
                    val a = next.a
                    val st = Planner.resolve(settingsField)
                    var startBar = if (st.firstEntry == "hook") a.hookBar else a.firstMusicBar
                    if (startBar > a.lastMusicBar - 12) startBar = a.firstMusicBar
                    val fromTop = startBar <= a.firstMusicBar
                    val pos = if (fromTop) 0.0 else max(0.0, barTime(a, startBar) - 0.03)
                    val `when` = now() + 0.12
                    deck.trim.setValueAtTime(dbToLin(a.gainDb), `when` - 0.01)
                    deck.play(`when`, pos, 1.0)
                    curve(deck.fader, `when`, `when` + (if (fromTop) 0.02 else 0.35), 0.0, 1.0, "in")
                    cur = Cur(deck, next, startBar)
                    failCount = 0; urgent = Urgency.NONE
                    emit(EngineEvent.TrackStart(next, null, null))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                synchronized(lock) { noteFailure(); emit(EngineEvent.LoadError(next, e)) }
            } finally {
                synchronized(lock) { busy = false }
                flushEvents()
            }
        }
    }

    /** Load on the load dispatcher; with a time limit (ms) the load is raced and a timeout is "soft". */
    private suspend fun load(next: MixTrack, limitMs: Long?): Pcm {
        val d = scope.async(loadDispatcher) { hooks.loadBuffer(next.track) }
        if (limitMs == null) return d.await()
        val r = withTimeoutOrNull(limitMs) { d.await() }
        if (r == null) { d.cancel(); throw LoadTimeout() }
        return r
    }

    private fun noteFailure() { failCount++; retryAt = now() + min(30.0, 2.0.pow(failCount)) }

    private fun planNext() {
        val c = synchronized(lock) { if (busy || plan != null) return; cur } ?: return
        val next = safePick(c.item) ?: return
        val limitMs: Long
        synchronized(lock) {
            if (busy || cur !== c || plan != null) return
            busy = true
            emit(EngineEvent.Loading(next))
            // never let a slow download hide the end of the current track
            val left = c.deck.endTime() - now()
            limitMs = (max(4.0, left - 4) * 1000).toLong()
        }
        flushEvents()
        val deck = decks.first { it !== c.deck }
        scope.launch {
            try {
                val pcm = load(next, limitMs)
                synchronized(lock) {
                    if (cur !== c || plan != null) return@synchronized
                    deck.reset()
                    deck.load(next, pcm)
                    val p = try { buildPlan(c, deck, next) } catch (e: Throwable) { deck.reset(); c.deck.restore(now() + 0.02); throw e }
                    if (p == null) { deck.reset(); emit(EngineEvent.StateChanged); return@synchronized }
                    plan = p
                    urgent = Urgency.NONE; failCount = 0
                    emit(EngineEvent.Planned(p.info()))
                }
            } catch (e: LoadTimeout) {
                synchronized(lock) { noteFailure(); emit(EngineEvent.LoadSlow(next)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                synchronized(lock) { noteFailure(); emit(EngineEvent.LoadError(next, e)) }
            } finally {
                synchronized(lock) { busy = false }
                flushEvents()
            }
        }
    }

    /** Cancel a scheduled-but-not-started transition (Mix now / settings change / queue change). Lock held. */
    private fun cancelPlan(): Boolean {
        val p = plan ?: return true
        val now = now()
        if (now >= p.firstEventTime - 0.08) return false
        p.inDeck.reset()
        p.outDeck.cancelFrom(p.firstEventTime, p.preGlideT != null)
        plan = null
        emit(EngineEvent.PlanCancelled(p.info()))
        return true
    }

    /** A blend is already running: bring the bass swap forward to the next beat and fade out over one bar. */
    private fun fastFinish(p: Plan): Boolean {
        if (p.kind != "blend" || p.fast || p.swapped) return false
        val now = now()
        val o = p.outDeck; val i = p.inDeck; val a = p.outgoing.a
        val pos = o.posAt(now + 0.35)
        val j = a.beats.indexOfFirst { it >= pos }
        if (j < 0) return false
        val tQ = o.timeAtPos(a.beats[j])
        if (tQ >= p.tSw - 0.1) return false // the swap is basically now anyway
        val beat = 60 / (a.bpm * o.rateAt(tQ))
        val t = max(now + 0.03, tQ - beat)
        for (d in arrayOf(o, i)) for (prm in d.params) prm.cancelAndHoldAtTime(t)
        i.fader.linearRampToValueAtTime(1.0, tQ); i.high.linearRampToValueAtTime(1.0, tQ); i.hpf.linearRampToValueAtTime(10.0, tQ)
        // inside a mashup the held values are NOT a few dB off: past the half-way point the bass (mashupOut) or the vocals (mashupIn) have already swapped
        val late = t >= p.tS0 + (p.tSw - p.tS0) / 2
        val bassDone = late && p.variant == "mashupOut"; val vocalIn = late && p.variant == "mashupIn"
        if (!bassDone) { i.low.setValueAtTime(0.0, tQ - 0.02); i.low.linearRampToValueAtTime(1.0, tQ + 0.04) }
        val own = p.custom; val midIn = own?.midIn ?: MID_IN_2
        if (own != null && !vocalIn) i.mid.linearRampToValueAtTime(midIn, tQ) // Custom can hold the mids anywhere up to 40 %: glide, don't jump
        // vocals swap with the bass, like a planned blend (the held mids are at most a few dB off these)
        curve(i.mid, tQ, tQ + beat * 0.5, if (vocalIn) 1.0 else midIn, 1.0, "smooth", 6)
        val tEnd = tQ + 4 * beat
        if (!bassDone) { o.low.setValueAtTime(1.0, tQ - 0.02); o.low.linearRampToValueAtTime(0.0, tQ + 0.04) }
        curve(o.mid, tQ, tQ + beat * 0.5, if (vocalIn) MID_KILL else 0.85, if (vocalIn) MID_KILL else MID_OUT, "smooth", 6)
        o.hpf.setValueAtTime(10.0, tQ); o.hpf.exponentialRampToValueAtTime(600.0, tEnd)
        curve(o.fader, tQ, tEnd, 1.0, 0.0, "out", 10)
        var tFree = tEnd + 0.3
        if (settingsField.fx && own?.vibe?.tail != false) {
            o.delayTime.setValueAtTime(beat * 0.75, t); o.echoFb.setValueAtTime(0.4, t)
            curve(o.echoSend, tEnd - 2 * beat, tEnd - 0.02, 0.0, 0.45 * (own?.fxAmt ?: 1.0), "lin", 4)
            o.echoSend.linearRampToValueAtTime(0.0, tEnd + 0.03)
            tFree = tEnd + 3
        }
        p.tSw = tQ; p.tEnd = tEnd; p.tFree = tFree; p.fast = true; p.label = p.label + " · sped up"
        emit(EngineEvent.StateChanged)
        return true
    }

    // ================================================================= planning (lock held)
    private class Ctx(
        val A: Analysis, val B: Analysis, val cur: Cur, val inDeck: Deck, val outDeck: Deck, val next: MixTrack,
        val tm: TempoMatch, val kS: Double, val semis: Double, val curBar: Int, val minPlayBar: Int,
        val urgent: Urgency, val st: StyleParams, val style: StyleParams, val now: Double,
        val auto: AutoRoll? = null, val autoVariant: String? = null,
    )

    internal fun buildPlan(cur: Cur, inDeck: Deck, next: MixTrack): Plan? {
        val A = cur.a; val B = next.a; val outDeck = cur.deck
        val now = now()
        var st = Planner.resolve(settingsField)
        // Auto: roll this transition once per outgoing song (re-plans keep the same roll), as a one-off style
        var auto: AutoRoll? = null
        // Custom does the same with the user's own odds; the roll is made again when a Custom setting (or FX) changed since
        val custom = st.custom
        val rollKey = custom?.key(settingsField.fx)
        if (cur.auto?.key != rollKey) cur.auto = null
        if (st.auto || custom != null) {
            auto = cur.auto ?: (if (custom != null) CustomVibe.roll(st, settingsField.fx, random) else Planner.rollAuto(random)).also { cur.auto = it }
            st = auto.style
        }
        val style = st
        val urgent = this.urgent
        val tm = tempoMatch(A.bpm, B.bpm, custom?.maxTempo ?: Planner.MAX_TEMPO_DIFF)
        val confOk = A.conf.beat >= 0.42 && B.conf.beat >= 0.42
        val posSoon = outDeck.posAt(now + 0.8)
        val curBar = barAtPos(A, posSoon)
        val semis = 12 * kotlin.math.log2(exp(-tm.d))
        val kS = keyScore(A.key, B.key, semis)
        val minPlayBar = if (urgent.truthy) curBar else max(curBar, cur.startBar + st.minLead)
        val autoCut = auto != null && auto.mode.startsWith("cut-") && !urgent.truthy
        val o = Ctx(A, B, cur, inDeck, outDeck, next, tm, kS, semis, curBar, minPlayBar, urgent, st, style, now, auto, if (autoCut) auto!!.mode.substring(4) else null)
        var plan: Plan? = null
        if (urgent != Urgency.SKIP && tm.ok && confOk && !autoCut) plan = planBlend(o)
        if (plan == null) plan = planCut(o)
        if (plan == null) plan = planTail(o)
        return plan
    }

    private fun planBlend(o: Ctx): Plan? {
        val A = o.A; val B = o.B; val outDeck = o.outDeck; val inDeck = o.inDeck; val urgent = o.urgent; val now = o.now
        var L = if (urgent.truthy) 4 else o.st.blend
        val F = if (urgent.truthy) 2 else o.st.fade
        var drumsOnly = false
        // Auto can ask for a mashup (vocal band of one song over the bass/drums/highs of the other). It needs a long enough
        // overlap, no rush, and keys that fit: a vocal over a clashing bed is the one thing a mashup must not be.
        val auto = o.auto
        var mash: String? = if (auto != null && !urgent.truthy && (auto.mode == "mashupIn" || auto.mode == "mashupOut") && L >= 8 && o.kS >= MASHUP_MIN_KEY) auto.mode else null
        if (auto != null && auto.mode == "drums") drumsOnly = true
        if (settingsField.harmonic && o.kS < 0.42) { L = min(L, 4); drumsOnly = true; mash = null }
        if (drumsOnly) mash = null
        val k = o.tm.k // incoming beats per outgoing beat
        val E = entryBarFor(B, o.style, "blend")
        // limit L so incoming start position stays inside the file
        while (L >= 4 && beatTime(B, barToBeat(B, E) - 4.0 * L * k) < 0) L -= 4
        if (L < 4) { why = "no room before entry bar $E"; return null }
        if (L < 8) mash = null // the entry was too close to the start of the file: a 4-bar overlap is not enough for a mashup
        var S = chooseExitBar(A, o.style, o.cur.startBar, max(o.curBar + 1 + L, o.minPlayBar + L), F, urgent)
        if (S == null && o.minPlayBar > o.curBar) S = chooseExitBar(A, o.style, o.cur.startBar, o.curBar + 1 + L, F, Urgency.NOW)
        if (S == null) { why = "no exit bar (min ${max(o.curBar + 1 + L, o.minPlayBar + L)}, last ${A.lastMusicBar})"; return null }
        // ---- tempo: meet in the middle (outgoing glides half-way while it is still alone)
        val bq = B.bpm * o.tm.q
        val mid = sqrt(A.bpm * bq)
        val rOutTarget = mid / A.bpm
        // glide length: 8 bars, 16 for bigger tempo gaps (slow enough that nobody hears the pitch move)
        var tG0: Double? = null
        val gBar = max(o.curBar + 2, S - L - (if (abs(o.tm.d) > 0.045) 16 else 8))
        if (!urgent.truthy && S - L - gBar >= 4) {
            val tg = outDeck.timeAtPos(barTime(A, gBar))
            val r0 = outDeck.rateAt(tg)
            if (tg > now + 0.4 && tg >= outDeck.lastRateT + 0.01 && abs(rOutTarget - r0) > 0.0015) {
                val D = barTime(A, S - L) - barTime(A, gBar)
                outDeck.rampRate(tg, tg + (2 * D) / (r0 + rOutTarget), rOutTarget)
                tG0 = tg
            }
        }
        // ---- per-beat phase lock: incoming beat i lands exactly on outgoing beat j
        val jOut0 = barToBeat(A, S - L); val jSw = barToBeat(A, S); val jEnd = barToBeat(A, S + F)
        val jIn0 = barToBeat(B, E) - 4.0 * L * k
        fun tA(j: Int) = outDeck.timeAtPos(beatTime(A, j))
        fun pB(j: Int) = beatTime(B, jIn0 + (j - jOut0) * k)
        val times = DoubleArray(jEnd - jOut0 + 1) { tA(jOut0 + it) }
        val rates = DoubleArray(times.size - 1) { (pB(jOut0 + it + 1) - pB(jOut0 + it)) / (times[it + 1] - times[it]) }
        val t0 = times[0]
        val pre = min(0.05, pB(jOut0) / rates[0])
        val startPos = max(0.0, pB(jOut0) - pre * rates[0])
        val bad = rates.any { !(it > 0.86 && it < 1.14) }
        if (bad || t0 - pre < now + 0.15 || startPos < 0) {
            why = "bad=$bad t0-now=${t0 - pre - now} startPos=$startPos"
            if (tG0 != null) outDeck.cancelFrom(tG0)
            return null
        }
        inDeck.play(t0 - pre, startPos, rates[0])
        for (i in 1 until rates.size) inDeck.setRate(times[i], rates[i])
        val tSw = tA(jSw); val tEnd = times[times.size - 1]
        val rLast = rates[rates.size - 1]
        val glideSec = ((if (abs(rLast - 1) > 0.03) 32 else 16) * 240.0) / B.bpm
        if (abs(rLast - 1) > 0.002) inDeck.rampRate(tEnd + 0.01, tEnd + 0.01 + glideSec, 1.0)

        // ---- mixer automation: a 3-phase constant-power EQ blend (how club DJs do it)
        //  1) incoming fades in on hats & percussion only: bass killed, mids low, low-cut opening
        //  2) second half: mids cross over gradually so there are never two full vocals at once
        //  3) bass swap exactly on the downbeat, incoming takes the mids, outgoing fades (equal power) under a rising low-cut
        val tS0 = t0
        val barSec = (tSw - tS0) / L; val beat = barSec / 4
        val tIn = tS0 - pre
        val tHalf = tS0 + (L / 2.0) * barSec
        val I = inDeck; val O = outDeck
        val own = o.st.custom // Custom: the parts of the blend the user can change
        val sweep = own?.vibe?.sweep ?: true
        val ride = if (own?.vibe?.ride == false) 0.0 else rideDb(A, S, B, E)
        I.trim.setValueAtTime(dbToLin(B.gainDb + ride), tIn - 0.01)
        if (ride != 0.0) { I.trim.setValueAtTime(dbToLin(B.gainDb + ride), tEnd); I.trim.linearRampToValueAtTime(dbToLin(B.gainDb), tEnd + 8 * barSec) }
        // vocal-safe (JS): the incoming's mids (its vocal) stay right down through the lead-in, then the bass AND the
        // mids swap together on the downbeat, so two lead vocals are never up at once
        val midIn = own?.midIn ?: MID_IN_2 // Custom: how much of the new vocal is let through before the swap
        val m1 = if (drumsOnly) 0.05 else midIn * (MID_IN_1 / MID_IN_2); val m2 = if (drumsOnly) 0.08 else midIn; val h2 = if (drumsOnly) 0.95 else 0.9
        val oM = if (drumsOnly) 0.9 else 0.85
        curve(I.fader, tIn, tHalf, 0.0, 1.0, "in")
        I.low.setValueAtTime(0.0, tIn)
        I.mid.setValueAtTime(m1, tIn)
        if (mash == "mashupIn") {
            // the NEW vocal band comes in over the CURRENT music at the half-way point; the old mids (its vocal) go. The bass stays with the old track until the swap.
            curve(I.high, tIn, tHalf, 0.7, h2, "smooth", 8)
            curve(I.mid, tHalf, tHalf + beat, m1, 1.0, "smooth", 6)
            curve(I.high, tHalf, tHalf + beat * 2, h2, 0.8, "smooth", 4)
            curve(O.mid, tHalf, tHalf + beat, 1.0, MID_KILL, "smooth", 6)
            curve(O.high, tHalf, tSw - 0.02, 1.0, 0.95, "smooth", 6)
            if (sweep) expRamp(I.hpf, tIn, tHalf, 300.0, 10.0)
            O.low.setValueAtTime(1.0, tSw - 0.02); O.low.linearRampToValueAtTime(0.0, tSw + 0.04)
            I.low.setValueAtTime(0.0, tSw - 0.02); I.low.linearRampToValueAtTime(1.0, tSw + 0.04)
            curve(I.high, tSw, tSw + beat * 2, 0.8, 1.0, "smooth", 4)
        } else if (mash == "mashupOut") {
            // the NEW music (bass, drums, highs) comes in at the half-way point and the old bass goes, but the OLD vocal band stays on top of it. The vocals swap on the downbeat.
            curve(I.high, tIn, tHalf, 0.7, h2, "smooth", 8)
            if (sweep) expRamp(I.hpf, tIn, tHalf, 300.0, 10.0)
            O.low.setValueAtTime(1.0, tHalf - 0.02); O.low.linearRampToValueAtTime(0.0, tHalf + 0.06)
            I.low.setValueAtTime(0.0, tHalf - 0.02); I.low.linearRampToValueAtTime(1.0, tHalf + 0.06)
            curve(O.high, tHalf, tSw - 0.02, 1.0, 0.5, "smooth", 6) // the old track's own highs and hats step back, the new ones carry the beat
            curve(I.high, tHalf, tSw - 0.02, h2, 1.0, "smooth", 6)
            curve(I.mid, tSw, tSw + beat * 0.5, m1, 1.0, "smooth", 6)
            curve(O.mid, tSw, tSw + beat * 0.5, 1.0, MID_OUT, "smooth", 6)
        } else {
            curve(I.mid, tHalf, tSw - 0.02, m1, m2, "smooth", 10)
            curve(I.high, tIn, tSw - 0.02, 0.7, h2, "smooth", 8)
            if (sweep || drumsOnly) expRamp(I.hpf, tIn, tHalf, if (drumsOnly) 500.0 else 300.0, if (drumsOnly) 260.0 else 10.0)
            if (drumsOnly) { I.hpf.setValueAtTime(260.0, tSw - 0.03); I.hpf.exponentialRampToValueAtTime(10.0, tSw + beat * 0.5) }
            curve(O.mid, tHalf, tSw - 0.02, 1.0, oM, "smooth", 10)
            curve(O.high, tHalf, tSw - 0.02, 1.0, 0.82, "smooth", 8)
            // bass swap on the downbeat (one kick + one bassline at a time, always)
            O.low.setValueAtTime(1.0, tSw - 0.02); O.low.linearRampToValueAtTime(0.0, tSw + 0.04)
            I.low.setValueAtTime(0.0, tSw - 0.02); I.low.linearRampToValueAtTime(1.0, tSw + 0.04)
            // mid (vocal) swap on the same downbeat
            curve(I.mid, tSw, tSw + beat * 0.5, m2, 1.0, "smooth", 6)
            curve(I.high, tSw, tSw + beat * 2, h2, 1.0, "smooth", 4)
            curve(O.mid, tSw, tSw + beat * 0.5, oM, MID_OUT, "smooth", 6)
        }
        if (sweep) expRamp(O.hpf, tSw, tEnd, 10.0, if (F <= 2) 700.0 else 380.0)
        curve(O.fader, tSw, tEnd, 1.0, 0.0, "out", 16)
        var tFree = tEnd + 0.3
        if (settingsField.fx && (own?.vibe?.tail ?: (F <= 4))) {
            O.delayTime.setValueAtTime(beat * 0.75, tSw - 0.05)
            O.echoFb.setValueAtTime(0.42, tSw - 0.05)
            curve(O.echoSend, tEnd - min(barSec, tEnd - tSw), tEnd - 0.02, 0.0, 0.5 * (own?.fxAmt ?: 1.0), "lin", 4)
            O.echoSend.linearRampToValueAtTime(0.0, tEnd + 0.03)
            tFree = tEnd + 3
        }
        val firstEventTime = min(tG0 ?: Double.POSITIVE_INFINITY, tIn - 0.02)
        return Plan(
            kind = "blend", variant = mash ?: (if (drumsOnly) "drums" else if (L >= 16) "long" else "blend"),
            label = when {
                mash == "mashupIn" -> "Mashup: new vocal over the current music ($L bars)"
                mash == "mashupOut" -> "Mashup: current vocal over the new music ($L bars)"
                drumsOnly -> if (auto != null && auto.mode == "drums" && !(settingsField.harmonic && o.kS < 0.42)) "Drums-only blend" else "Drum-only blend (key clash avoided)"
                else -> "Beatmatched $L-bar blend + bass swap"
            },
            L = L, F = F, S = S, E = E, tm = o.tm, keyScore = o.kS, semis = o.semis, rOut = outDeck.rateAt(tS0), rIn = rates[0],
            tS0 = tS0, tSw = tSw, tEnd = tEnd, tFree = tFree, firstEventTime = firstEventTime, preGlideT = tG0,
            outDeck = outDeck, inDeck = inDeck, outgoing = o.cur, incoming = Cur(inDeck, o.next, E), custom = own,
        )
    }

    private fun planCut(o: Ctx): Plan? {
        val A = o.A; val urgent = o.urgent
        val build = if (urgent.truthy) 1 else o.st.custom?.vibe?.build ?: 2
        val skipVariant = if (urgent == Urgency.SKIP) (if (settingsField.fx) "echo" else "filter") else null
        val forced = skipVariant ?: o.autoVariant?.takeIf { settingsField.fx || it == "filter" }
        var S = chooseExitBar(A, o.style, o.cur.startBar, max(o.curBar + 1 + build, o.minPlayBar), 1, urgent)
        if (S == null && o.minPlayBar > o.curBar) S = chooseExitBar(A, o.style, o.cur.startBar, o.curBar + 1 + build, 1, Urgency.NOW)
        if (S == null) return null
        val E = entryBarFor(o.B, o.style, "cut")
        val tSw = o.outDeck.timeAtPos(barTime(A, S))
        val tB0 = o.outDeck.timeAtPos(barTime(A, S - build))
        if (tB0 < o.now + 0.3) return null
        return scheduleCut(o, S, E, tSw, tB0, build, forced,
            if (skipVariant != null) "Skip · " + (if (skipVariant == "echo") "echo out + drop" else "filter + drop") else null)
    }

    /** Current track is about to end: quick filter fade into the next one. */
    private fun planTail(o: Ctx): Plan {
        val A = o.A
        val musicEnd = o.outDeck.timeAtPos(min(o.outDeck.pcm!!.duration, barTime(A, A.lastMusicBar + 1)))
        val tSw = max(o.now + 1.2, musicEnd - 0.4)
        val tB0 = max(o.now + 0.4, tSw - 3)
        val E = entryBarFor(o.B, o.style, "cut")
        return scheduleCut(o, null, E, tSw, tB0, 0, "filter", "Quick filter fade")
    }

    private fun scheduleCut(o: Ctx, S: Int?, E: Int, tSw: Double, tB0: Double, build: Int, forceVariant: String?, label: String?): Plan {
        val A = o.A; val B = o.B; val O = o.outDeck; val I = o.inDeck
        val fx = settingsField.fx
        val variants = if (fx) arrayOf("echo", "echo", "reverb", "filter") else arrayOf("filter")
        // Custom: when a blend isn't possible, use the drops the user picked (if any)
        val own = o.st.custom
        val picked = own?.cuts?.takeIf { it.isNotEmpty() }?.let { Planner.weightedPick(it, random) }
        val amt = own?.fxAmt ?: 1.0
        val variant = forceVariant ?: debugVariant ?: picked ?: variants[random.nextInt(variants.size)]
        val beatOut = if (build > 0) (tSw - tB0) / (build * 4) else 60 / A.bpm
        var tFree: Double
        if (variant == "echo") {
            O.delayTime.setValueAtTime(beatOut * 0.75, tB0 - 0.05)
            O.echoFb.setValueAtTime(0.55, tB0 - 0.05)
            curve(O.echoSend, tB0, tSw - 0.01, 0.0, 0.75 * amt, "lin", 4)
            O.echoSend.linearRampToValueAtTime(0.0, tSw + 0.05)
            expRamp(O.hpf, tB0, tSw, 10.0, 700.0)
            O.fader.setValueAtTime(1.0, tSw - 0.006); O.fader.linearRampToValueAtTime(0.0, tSw + 0.035)
            // the echo tail is at the old tempo: let it ring, but tuck it under the new track quickly
            O.echoFb.setValueAtTime(0.55, tSw); O.echoFb.linearRampToValueAtTime(0.3, tSw + beatOut)
            O.echoOut.setValueAtTime(0.85, tSw); O.echoOut.linearRampToValueAtTime(0.3, tSw + 2 * beatOut)
            tFree = tSw + 4
        } else if (variant == "reverb") {
            curve(O.revSend, tB0, tSw - 0.01, 0.0, 0.9 * amt, "lin", 4)
            O.revSend.linearRampToValueAtTime(0.0, tSw + 0.06)
            expRamp(O.hpf, tB0, tSw, 10.0, 500.0)
            O.fader.setValueAtTime(1.0, tSw - 0.006); O.fader.linearRampToValueAtTime(0.0, tSw + 0.035)
            tFree = tSw + 4
        } else {
            // low-pass sweep at full level (no silent gap), the new track drops on the downbeat
            val t0 = min(tB0, tSw - 0.5)
            expRamp(O.lpf, t0, tSw, O.nyq, 320.0)
            O.fader.setValueAtTime(1.0, tSw - 0.01); O.fader.linearRampToValueAtTime(0.0, tSw + 0.06)
            tFree = tSw + 0.4
        }
        val pos = barTime(B, E)
        val pre = min(0.03, pos)
        val ride = if (S != null && own?.vibe?.ride != false) rideDb(A, S, B, E, 3.0) else 0.0
        val barIn = 240 / B.bpm
        I.trim.setValueAtTime(dbToLin(B.gainDb + ride), tSw - pre - 0.01)
        if (ride != 0.0) { I.trim.setValueAtTime(dbToLin(B.gainDb + ride), tSw + barIn); I.trim.linearRampToValueAtTime(dbToLin(B.gainDb), tSw + 8 * barIn) }
        I.play(tSw - pre, pos - pre, 1.0)
        curve(I.fader, tSw - pre, tSw + 0.005, 0.0, 1.0, "in", 3)
        val names = mapOf("echo" to "Echo out + drop", "reverb" to "Reverb wash + drop", "filter" to "Filter fade + drop")
        return Plan(
            kind = "cut", variant = variant, label = label ?: (names.getValue(variant) + (if (o.tm.ok) "" else " (tempo jump)")),
            L = 0, F = 0, S = S, E = E, tm = o.tm, keyScore = keyScore(A.key, B.key, 0.0), semis = 0.0,
            rOut = O.rateAt(tSw), rIn = 1.0, // cuts play at rate 1: no pitch shift
            tS0 = tB0, tSw = tSw, tEnd = tSw, tFree = tFree, firstEventTime = tB0 - 0.1, preGlideT = null,
            outDeck = O, inDeck = I, outgoing = o.cur, incoming = Cur(I, o.next, E),
        )
    }

    // ================================================================= test support (internal)
    /** smoothtest/mixtest setup: deck A plays [item] from bar [startBar] at time [at], fader up. */
    internal fun debugSetCurrent(item: MixTrack, pcm: Pcm, startBar: Int, at: Double, deckIndex: Int = 0): Deck {
        synchronized(lock) {
            val d = decks[deckIndex]
            d.load(item, pcm)
            d.trim.setValue(dbToLin(item.a.gainDb))
            d.play(at, barTime(item.a, startBar), 1.0)
            d.fader.setValue(1.0)
            cur = Cur(d, item, startBar)
            running = true
            return d
        }
    }

    /** Build (and install) a plan into [next] on the other deck, like smoothtest's eng.buildPlan(). */
    internal fun debugBuildPlan(next: MixTrack, pcm: Pcm, install: Boolean = true): Plan? = synchronized(lock) {
        val c = cur!!
        val d = decks.first { it !== c.deck }
        d.load(next, pcm)
        val p = buildPlan(c, d, next)
        if (p != null && install) plan = p
        p
    }

    /** Auto tests: make the playing song's next transition this roll (instead of a random one). */
    internal fun debugForceAuto(roll: AutoRoll) { synchronized(lock) { cur!!.auto = roll } }

    internal val debugRoll: AutoRoll? get() = synchronized(lock) { cur?.auto }
    internal val debugPlan: Plan? get() = synchronized(lock) { plan }
    internal val debugNow: Double get() = synchronized(lock) { now() }
    internal var debugUrgent: Urgency
        get() = synchronized(lock) { urgent }
        set(v) { synchronized(lock) { urgent = v } }

    companion object {
        /** Blend mid (vocal) levels (JS): incoming during the lead-in (1st half, 2nd half), outgoing after the swap. */
        const val MID_IN_1 = 0.1
        const val MID_IN_2 = 0.16
        const val MID_OUT = 0.06
        /** mashups: the vocal band that has to go (still faintly audible, like a DJ's EQ kill), and the key-compatibility floor */
        const val MID_KILL = 0.05
        const val MASHUP_MIN_KEY = 0.5

        fun dbToLin(d: Double): Double = 10.0.pow(d / 20)

        /** JS curve(): setValueAtTime + n linear ramps along a shape ('lin' | 'in' | 'out' | 'smooth'). */
        internal fun curve(param: Automation, t0: Double, t1: Double, v0: Double, v1: Double, shape: String = "lin", n: Int = 14) {
            param.setValueAtTime(v0, t0)
            if (t1 <= t0 + 0.001) { param.setValueAtTime(v1, t0 + 0.001); return }
            for (i in 1..n) {
                val x = i.toDouble() / n
                val y = when (shape) {
                    "in" -> sin(x * PI / 2)
                    "out" -> 1 - cos(x * PI / 2)
                    "smooth" -> 0.5 - 0.5 * cos(PI * x)
                    else -> x
                }
                param.linearRampToValueAtTime(v0 + (v1 - v0) * y, t0 + x * (t1 - t0))
            }
        }

        internal fun expRamp(param: Automation, t0: Double, t1: Double, f0: Double, f1: Double) {
            param.setValueAtTime(f0, t0)
            param.exponentialRampToValueAtTime(f1, max(t0 + 0.01, t1))
        }

        /**
         * DJ-style gain riding: how many dB to pull the incoming track down (or up) at the swap so the
         * hand-over is level, before easing it back to its normal level. Uses per-bar loudness.
         */
        internal fun rideDb(A: Analysis, S: Int, B: Analysis, E: Int, maxCut: Double = 4.0): Double {
            fun avg(a: Analysis, b0: Int, b1: Int): Double? {
                var m = 0.0; var n = 0
                for (b in max(0, b0) until min(a.barLufs.size, b1)) { m += 10.0.pow(a.barLufs[b] / 10.0); n++ }
                return if (n > 0) 10 * log10(m / n) else null
            }
            val out = avg(A, S - 4, S) ?: return 0.0
            val inn = avg(B, E, E + 4) ?: return 0.0
            val diff = (inn + B.gainDb) - (out + A.gainDb)
            if (diff > 1.5) return -min(maxCut, diff - 1.5)
            if (diff < -2) return min(2.0, -diff - 2)
            return 0.0
        }
    }
}
