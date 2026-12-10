package com.dropline.core.engine

import com.dropline.core.model.Analysis
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One deck (port of the JS Deck): buffer source with a piecewise-linear playbackRate timeline
 * (vinyl-style, cubic Hermite resampling) -> trim -> 3-band Linkwitz-Riley isolator (220 / 4000 Hz)
 * -> HPF -> LPF -> fader -> bus, plus a pre-fader echo send (delay with HP 380 / LP 6000 inside the
 * feedback loop -> echoOut -> bus) and a pre-fader reverb send.
 *
 * Every parameter is an [Automation] with Web Audio semantics. Gains are evaluated at sub-block
 * boundaries and interpolated linearly per sample; filter frequencies per sub-block.
 * The position/tempo timeline is exactly the JS `segs` model, and playback follows it in closed
 * form, so [posAt]/[timeAtPos] are exact for what is heard.
 */
class Deck internal constructor(private val sr: Int, val index: Int) {
    val name: String = if (index == 0) "A" else "B"
    val nyq: Double = sr / 2.0 - 200

    // ---- params (same names as the JS nodes)
    val trim = Automation(1.0)
    val low = Automation(1.0)
    val mid = Automation(1.0)
    val high = Automation(1.0)
    val hpf = Automation(10.0)
    val lpf = Automation(nyq)
    val fader = Automation(0.0)
    val echoSend = Automation(0.0)
    val echoFb = Automation(0.45)
    val delayTime = Automation(0.35)
    val revSend = Automation(0.0)
    val echoOut = Automation(0.85)
    val params = arrayOf(trim, low, mid, high, hpf, lpf, fader, echoSend, echoFb, delayTime, revSend, echoOut)

    // ---- what is loaded
    var item: MixTrack? = null
        private set
    val a: Analysis? get() = item?.a
    var pcm: Pcm? = null
        private set
    var started = false
        private set

    // ---- tempo timeline
    class Seg(var t0: Double, var p0: Double, var r0: Double, var k: Double)
    val segs = ArrayList<Seg>()
    var lastRateT = 0.0
        private set

    // ---- DSP
    private val bq = Biquad.BUTTER
    private val iso = Isolator(sr)
    private val hpfF = Biquad(sr, true, 10.0, 1.5)
    private val lpfF = Biquad(sr, false, nyq, 1.5)
    private val echoHp = Biquad(sr, true, 380.0, bq)
    private val echoLp = Biquad(sr, false, 6000.0, bq)
    private val maxDelay = 4 * sr + 2
    private val delL = FloatArray(maxDelay)
    private val delR = FloatArray(maxDelay)
    private var delW = 0
    private var echoIdle = Int.MAX_VALUE / 2
    private var srcEndedFrames = 0 // frames rendered since the source ended (filters ringing out)

    private val xl = DoubleArray(SUB); private val xr = DoubleArray(SUB)
    private var segCursor = 0

    /** Optional probe buffers (test instrumentation): post-trim (pre-EQ) and post-fader signals. */
    internal var probeTrimL: DoubleArray? = null; internal var probeTrimR: DoubleArray? = null
    internal var probeFaderL: DoubleArray? = null; internal var probeFaderR: DoubleArray? = null

    init { reset() }

    fun reset() {
        item = null; pcm = null; started = false
        segs.clear(); segs.add(Seg(0.0, 0.0, 1.0, 0.0)); lastRateT = 0.0; segCursor = 0
        for (p in params) p.cancelScheduledValues(0.0)
        trim.setValue(1.0); low.setValue(1.0); mid.setValue(1.0); high.setValue(1.0)
        hpf.setValue(10.0); lpf.setValue(nyq); fader.setValue(0.0)
        echoSend.setValue(0.0); echoFb.setValue(0.45); delayTime.setValue(0.35); revSend.setValue(0.0); echoOut.setValue(0.85)
        // the echo loop keeps ringing (its nodes stay connected in the JS too)
        iso.reset(); hpfF.reset(); lpfF.reset()
        srcEndedFrames = 0
    }

    fun load(item: MixTrack, pcm: Pcm) {
        require(pcm.sampleRate == sr) { "PCM sample rate ${pcm.sampleRate} != engine rate $sr" }
        this.item = item; this.pcm = pcm
    }

    fun play(`when`: Double, offset: Double, rate: Double) {
        started = true
        segs.clear(); segs.add(Seg(`when`, max(0.0, offset), rate, 0.0)); segCursor = 0
        lastRateT = `when`
        srcEndedFrames = 0
    }

    // ---- tempo timeline: piecewise linear playbackRate -> exact buffer position at any time
    fun seg(t: Double): Seg {
        var s = segs[0]
        for (x in segs) { if (x.t0 <= t) s = x else break }
        return s
    }

    fun posAt(t: Double): Double {
        val s = seg(t)
        if (t < s.t0) return s.p0
        val dt = t - s.t0
        return s.p0 + s.r0 * dt + 0.5 * s.k * dt * dt
    }

    fun rateAt(t: Double): Double {
        val s = seg(t)
        return if (t < s.t0) s.r0 else s.r0 + s.k * (t - s.t0)
    }

    fun timeAtPos(p: Double): Double {
        val s0 = segs[0]
        if (p <= s0.p0) return s0.t0 - (s0.p0 - p) / s0.r0
        for (i in segs.indices) {
            val s = segs[i]
            val pEnd = if (i + 1 < segs.size) segs[i + 1].p0 else Double.POSITIVE_INFINITY
            if (p <= pEnd) {
                val dp = p - s.p0
                if (abs(s.k) < 1e-12) return s.t0 + dp / s.r0
                return s.t0 + (-s.r0 + sqrt(max(0.0, s.r0 * s.r0 + 2 * s.k * dp))) / s.k
            }
        }
        return Double.POSITIVE_INFINITY
    }

    fun truncate(t: Double) {
        val p = posAt(t)
        val r = rateAt(t)
        segs.removeAll { it.t0 >= t }
        // close the last segment at t with a constant continuation
        segs.add(Seg(t, p, r, 0.0))
        segCursor = 0
    }

    fun setRate(t: Double, r: Double) {
        truncate(t)
        segs[segs.size - 1].r0 = r
        lastRateT = max(lastRateT, t)
    }

    fun rampRate(t0: Double, t1: Double, r1: Double) {
        truncate(t0)
        val s = segs[segs.size - 1]
        s.k = (r1 - s.r0) / (t1 - t0)
        val dt = t1 - t0
        segs.add(Seg(t1, s.p0 + s.r0 * dt + 0.5 * s.k * dt * dt, r1, 0.0))
        lastRateT = max(lastRateT, t1)
    }

    fun cancelFrom(t: Double, rate: Boolean = true) {
        for (p in params) p.cancelScheduledValues(t)
        if (!rate || !started) return
        lastRateT = min(lastRateT, t)
        truncate(t)
    }

    fun endTime(): Double = pcm?.let { timeAtPos(it.duration) } ?: 0.0

    /** Undo a half-scheduled transition on a playing deck (keeps the tempo timeline). */
    fun restore(t: Double) {
        for (p in params) p.cancelAndHoldAtTime(t)
        val t1 = t + 0.25
        low.linearRampToValueAtTime(1.0, t1); mid.linearRampToValueAtTime(1.0, t1); high.linearRampToValueAtTime(1.0, t1)
        hpf.linearRampToValueAtTime(10.0, t1); lpf.linearRampToValueAtTime(nyq, t1)
        fader.linearRampToValueAtTime(1.0, t1); echoSend.linearRampToValueAtTime(0.0, t1); revSend.linearRampToValueAtTime(0.0, t1)
    }

    /** Is there anything to render (source playing, filters ringing out, or an echo tail)? */
    internal val sourceActive: Boolean get() = started && pcm != null && srcEndedFrames < sr

    // ------------------------------------------------------------------------------- rendering
    /**
     * Render n (<= [SUB]) frames starting at engine time t0 and ADD the results to the bus and the
     * reverb input. dt = 1/sr.
     */
    internal fun render(t0: Double, n: Int, busL: DoubleArray, busR: DoubleArray, revL: DoubleArray, revR: DoubleArray) {
        val dt = 1.0 / sr
        val t1 = t0 + n * dt
        val src = sourceActive
        if (src) {
            renderSource(t0, n, dt)
            // trim
            val g0 = trim.render(t0); val g1 = trim.valueAt(t1)
            applyGain(xl, xr, n, g0, g1)
            probeTrimL?.let { System.arraycopy(xl, 0, it, 0, n) }
            probeTrimR?.let { System.arraycopy(xr, 0, it, 0, n) }
            // isolator
            val l0 = low.render(t0); val l1 = low.valueAt(t1)
            val m0 = mid.render(t0); val m1 = mid.valueAt(t1)
            val h0 = high.render(t0); val h1 = high.valueAt(t1)
            iso.process(xl, n, l0, l1, m0, m1, h0, h1, true)
            iso.process(xr, n, l0, l1, m0, m1, h0, h1, false)
            val inv = 1.0 / n
            hpfF.setFrequency(hpf.render(t0).coerceIn(0.0, sr / 2.0))
            lpfF.setFrequency(lpf.render(t0).coerceIn(0.0, sr / 2.0))
            Biquad.cascade(hpfF, lpfF, xl, xr, n)
            // reverb send (pre-fader)
            val r0 = revSend.render(t0); val r1 = revSend.valueAt(t1)
            if (r0 != 0.0 || r1 != 0.0) {
                for (i in 0 until n) { val g = r0 + (r1 - r0) * i * inv; revL[i] += xl[i] * g; revR[i] += xr[i] * g }
            }
        }
        // echo (pre-fader send; the loop keeps ringing after the source stops)
        val e0 = echoSend.render(t0); val e1 = echoSend.valueAt(t1)
        val sending = src && (e0 != 0.0 || e1 != 0.0)
        if (sending) echoIdle = 0
        if (echoIdle < maxDelay + sr) renderEcho(t0, t1, n, e0, e1, sending, busL, busR)
        // fader
        if (src) {
            val f0 = fader.render(t0); val f1 = fader.valueAt(t1)
            val inv = 1.0 / n
            val pl = probeFaderL; val pr = probeFaderR
            for (i in 0 until n) {
                val g = f0 + (f1 - f0) * i * inv
                val yl = xl[i] * g; val yr = xr[i] * g
                busL[i] += yl; busR[i] += yr
                if (pl != null) pl[i] = yl
                if (pr != null) pr[i] = yr
            }
        } else {
            probeTrimL?.fill(0.0, 0, n); probeTrimR?.fill(0.0, 0, n)
            probeFaderL?.fill(0.0, 0, n); probeFaderR?.fill(0.0, 0, n)
        }
        for (p in params) p.advance(t0)
    }

    private fun applyGain(l: DoubleArray, r: DoubleArray, n: Int, g0: Double, g1: Double) {
        if (g0 == g1) { for (i in 0 until n) { l[i] *= g0; r[i] *= g0 }; return }
        val inv = 1.0 / n
        for (i in 0 until n) { val g = g0 + (g1 - g0) * i * inv; l[i] *= g; r[i] *= g }
    }

    private fun renderSource(t0: Double, n: Int, dt: Double) {
        val pcm = pcm!!
        val data = pcm.data
        val frames = pcm.frames
        val sc = Pcm.SCALE.toDouble()
        val dur = pcm.duration
        if (segCursor >= segs.size) segCursor = 0
        // current segment for t0
        var si = segCursor
        if (segs[si].t0 > t0) si = 0
        while (si + 1 < segs.size && segs[si + 1].t0 <= t0) si++
        var s = segs[si]
        var nextT = if (si + 1 < segs.size) segs[si + 1].t0 else Double.POSITIVE_INFINITY
        var ended = true
        for (i in 0 until n) {
            val t = t0 + i * dt
            while (t >= nextT) {
                si++; s = segs[si]
                nextT = if (si + 1 < segs.size) segs[si + 1].t0 else Double.POSITIVE_INFINITY
            }
            if (t < s.t0) { xl[i] = 0.0; xr[i] = 0.0; ended = false; continue } // not started yet
            val ddt = t - s.t0
            val pos = s.p0 + s.r0 * ddt + 0.5 * s.k * ddt * ddt
            if (pos >= dur || pos < 0) { xl[i] = 0.0; xr[i] = 0.0; continue }
            ended = false
            val p = pos * sr
            val i0 = p.toInt() // p >= 0
            val f = p - i0
            // 4-point cubic Hermite (Catmull-Rom); scaled to +-1 once at the end
            val j = 2 * i0
            if (i0 >= 1 && i0 + 2 < frames) {
                xl[i] = sc * hermite(f, data[j - 2].toDouble(), data[j].toDouble(), data[j + 2].toDouble(), data[j + 4].toDouble())
                xr[i] = sc * hermite(f, data[j - 1].toDouble(), data[j + 1].toDouble(), data[j + 3].toDouble(), data[j + 5].toDouble())
            } else {
                val im1 = i0 - 1; val i1 = i0 + 1; val i2 = i0 + 2
                val lm1 = if (im1 >= 0) data[2 * im1] * sc else 0.0
                val rm1 = if (im1 >= 0) data[2 * im1 + 1] * sc else 0.0
                val l0 = data[j] * sc; val r0 = data[j + 1] * sc
                val l1 = if (i1 < frames) data[2 * i1] * sc else 0.0
                val r1 = if (i1 < frames) data[2 * i1 + 1] * sc else 0.0
                val l2 = if (i2 < frames) data[2 * i2] * sc else 0.0
                val r2 = if (i2 < frames) data[2 * i2 + 1] * sc else 0.0
                xl[i] = hermite(f, lm1, l0, l1, l2)
                xr[i] = hermite(f, rm1, r0, r1, r2)
            }
        }
        segCursor = si
        if (ended) srcEndedFrames += n else srcEndedFrames = 0
    }

    private fun renderEcho(t0: Double, t1: Double, n: Int, e0: Double, e1: Double, sending: Boolean, busL: DoubleArray, busR: DoubleArray) {
        val fb0 = echoFb.render(t0); val fb1 = echoFb.valueAt(t1)
        val o0 = echoOut.render(t0); val o1 = echoOut.valueAt(t1)
        val d = (delayTime.render(t0).coerceIn(1.0 / sr, 4.0)) * sr
        val di = d.toInt()
        val df = d - di
        val inv = 1.0 / n
        var peak = 0.0
        for (i in 0 until n) {
            val f = i * inv
            // read the delay line (linear interpolation, like the DelayNode)
            var ra = delW - di; if (ra < 0) ra += maxDelay
            var rb = ra - 1; if (rb < 0) rb += maxDelay
            val dl = delL[ra] * (1 - df) + delL[rb] * df
            val dr = delR[ra] * (1 - df) + delR[rb] * df
            val yl = echoLp.tickL(echoHp.tickL(dl))
            val yr = echoLp.tickR(echoHp.tickR(dr))
            val og = o0 + (o1 - o0) * f
            busL[i] += yl * og; busR[i] += yr * og
            val fbg = fb0 + (fb1 - fb0) * f
            var wl = yl * fbg; var wr = yr * fbg
            if (sending) { val sg = e0 + (e1 - e0) * f; wl += xl[i] * sg; wr += xr[i] * sg }
            delL[delW] = wl.toFloat(); delR[delW] = wr.toFloat()
            delW++; if (delW == maxDelay) delW = 0
            val a = max(abs(wl), abs(wr)); if (a > peak) peak = a
        }
        if (peak > 1e-7) echoIdle = 0 else echoIdle += n
        if (echoIdle >= maxDelay + sr) { // fully decayed: clear so the loop restarts from silence
            delL.fill(0f); delR.fill(0f); echoHp.reset(); echoLp.reset()
        }
    }

    companion object {
        const val SUB = 32

        @Suppress("NOTHING_TO_INLINE")
        private inline fun hermite(f: Double, xm1: Double, x0: Double, x1: Double, x2: Double): Double {
            val c1 = 0.5 * (x1 - xm1)
            val c2 = xm1 - 2.5 * x0 + 2 * x1 - 0.5 * x2
            val c3 = 0.5 * (x2 - xm1) + 1.5 * (x0 - x1)
            return ((c3 * f + c2) * f + c1) * f + x0
        }
    }
}
