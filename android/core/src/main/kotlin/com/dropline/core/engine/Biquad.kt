package com.dropline.core.engine

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Web Audio BiquadFilterNode, lowpass/highpass only, with the spec's coefficient formulas
 * (Audio EQ Cookbook; for lowpass/highpass the Q parameter is in dB:
 * alpha = sin(w0) / (2 * 10^(Q/20))). Q = [BUTTER] (-3.0103 dB) gives a Butterworth section.
 *
 * Stereo, direct form I with double state (robust while the frequency is being automated, and
 * precise for a 10 Hz high-pass whose poles sit almost on z = 1).
 */
class Biquad(private val sampleRate: Int, private val highpass: Boolean, freq: Double, q: Double = BUTTER) {
    var b0 = 0.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
    // state: x1,x2,y1,y2 for L and R
    var xl1 = 0.0; var xl2 = 0.0; var yl1 = 0.0; var yl2 = 0.0
    var xr1 = 0.0; var xr2 = 0.0; var yr1 = 0.0; var yr2 = 0.0
    var freq = Double.NaN
        private set
    var q = q
        private set

    init { setFrequency(freq) }

    fun setFrequency(f: Double) {
        if (f == freq) return
        freq = f
        compute()
    }

    fun setQ(qDb: Double) { if (qDb != q) { q = qDb; compute() } }

    private fun compute() {
        val nyquist = sampleRate / 2.0
        val f0 = (freq / nyquist).coerceIn(0.0, 1.0) // normalized like the spec
        if (f0 >= 1.0) { // spec special cases
            if (highpass) set(0.0, 0.0, 0.0, 0.0, 0.0) else set(1.0, 0.0, 0.0, 0.0, 0.0)
            return
        }
        if (f0 <= 0.0) {
            if (highpass) set(1.0, 0.0, 0.0, 0.0, 0.0) else set(0.0, 0.0, 0.0, 0.0, 0.0)
            return
        }
        val w0 = PI * f0
        val alpha = sin(w0) / (2 * 10.0.pow(q / 20))
        val cw = cos(w0)
        val a0 = 1 + alpha
        val nb0: Double; val nb1: Double
        if (highpass) { nb0 = (1 + cw) / 2; nb1 = -(1 + cw) } else { nb0 = (1 - cw) / 2; nb1 = 1 - cw }
        set(nb0 / a0, nb1 / a0, nb0 / a0, (-2 * cw) / a0, (1 - alpha) / a0)
    }

    private fun set(nb0: Double, nb1: Double, nb2: Double, na1: Double, na2: Double) {
        b0 = nb0; b1 = nb1; b2 = nb2; a1 = na1; a2 = na2
    }

    fun reset() {
        xl1 = 0.0; xl2 = 0.0; yl1 = 0.0; yl2 = 0.0
        xr1 = 0.0; xr2 = 0.0; yr1 = 0.0; yr2 = 0.0
    }

    /** In-place stereo processing of n frames (separate L/R buffers). */
    fun process(l: DoubleArray, r: DoubleArray, n: Int) {
        val b0 = b0; val b1 = b1; val b2 = b2; val a1 = a1; val a2 = a2
        var xl1 = xl1; var xl2 = xl2; var yl1 = yl1; var yl2 = yl2
        var xr1 = xr1; var xr2 = xr2; var yr1 = yr1; var yr2 = yr2
        for (i in 0 until n) {
            val xl = l[i]
            val yl = b0 * xl + b1 * xl1 + b2 * xl2 - a1 * yl1 - a2 * yl2
            xl2 = xl1; xl1 = xl; yl2 = yl1; yl1 = yl
            l[i] = yl
            val xr = r[i]
            val yr = b0 * xr + b1 * xr1 + b2 * xr2 - a1 * yr1 - a2 * yr2
            xr2 = xr1; xr1 = xr; yr2 = yr1; yr1 = yr
            r[i] = yr
        }
        // flush denormals / dead state (denormals are very slow on x86)
        if (kotlin.math.abs(yl1) < 1e-25 && kotlin.math.abs(yl2) < 1e-25) { yl1 = 0.0; yl2 = 0.0 }
        if (kotlin.math.abs(yr1) < 1e-25 && kotlin.math.abs(yr2) < 1e-25) { yr1 = 0.0; yr2 = 0.0 }
        this.xl1 = xl1; this.xl2 = xl2; this.yl1 = yl1; this.yl2 = yl2
        this.xr1 = xr1; this.xr2 = xr2; this.yr1 = yr1; this.yr2 = yr2
    }

    /** Copy-processing: out = filter(in). */
    fun process(inL: DoubleArray, inR: DoubleArray, outL: DoubleArray, outR: DoubleArray, n: Int) {
        System.arraycopy(inL, 0, outL, 0, n)
        System.arraycopy(inR, 0, outR, 0, n)
        process(outL, outR, n)
    }

    /** Mono single-sample processing (used inside the echo feedback loop); uses the L state. */
    fun tickL(x: Double): Double {
        val y = b0 * x + b1 * xl1 + b2 * xl2 - a1 * yl1 - a2 * yl2
        xl2 = xl1; xl1 = x; yl2 = yl1; yl1 = y
        return y
    }

    fun tickR(x: Double): Double {
        val y = b0 * x + b1 * xr1 + b2 * xr2 - a1 * yr1 - a2 * yr2
        xr2 = xr1; xr1 = x; yr2 = yr1; yr1 = y
        return y
    }

    companion object {
        /** In place: l/r = second(first(l/r)), both sections in one loop (4 independent recursions per sample). */
        fun cascade(p: Biquad, q: Biquad, l: DoubleArray, r: DoubleArray, n: Int) {
            val pb0 = p.b0; val pb1 = p.b1; val pb2 = p.b2; val pa1 = p.a1; val pa2 = p.a2
            val qb0 = q.b0; val qb1 = q.b1; val qb2 = q.b2; val qa1 = q.a1; val qa2 = q.a2
            var pxl1 = p.xl1; var pxl2 = p.xl2; var pyl1 = p.yl1; var pyl2 = p.yl2
            var pxr1 = p.xr1; var pxr2 = p.xr2; var pyr1 = p.yr1; var pyr2 = p.yr2
            var qyl1 = q.yl1; var qyl2 = q.yl2; var qyr1 = q.yr1; var qyr2 = q.yr2
            // q's input history is p's output history
            for (i in 0 until n) {
                val xl = l[i]
                val yl = pb0 * xl + pb1 * pxl1 + pb2 * pxl2 - pa1 * pyl1 - pa2 * pyl2
                val zl = qb0 * yl + qb1 * pyl1 + qb2 * pyl2 - qa1 * qyl1 - qa2 * qyl2
                pxl2 = pxl1; pxl1 = xl; pyl2 = pyl1; pyl1 = yl; qyl2 = qyl1; qyl1 = zl
                l[i] = zl
                val xr = r[i]
                val yr = pb0 * xr + pb1 * pxr1 + pb2 * pxr2 - pa1 * pyr1 - pa2 * pyr2
                val zr = qb0 * yr + qb1 * pyr1 + qb2 * pyr2 - qa1 * qyr1 - qa2 * qyr2
                pxr2 = pxr1; pxr1 = xr; pyr2 = pyr1; pyr1 = yr; qyr2 = qyr1; qyr1 = zr
                r[i] = zr
            }
            if (kotlin.math.abs(qyl1) < 1e-25 && kotlin.math.abs(qyl2) < 1e-25) { qyl1 = 0.0; qyl2 = 0.0 }
            if (kotlin.math.abs(qyr1) < 1e-25 && kotlin.math.abs(qyr2) < 1e-25) { qyr1 = 0.0; qyr2 = 0.0 }
            if (kotlin.math.abs(pyl1) < 1e-25 && kotlin.math.abs(pyl2) < 1e-25) { pyl1 = 0.0; pyl2 = 0.0 }
            if (kotlin.math.abs(pyr1) < 1e-25 && kotlin.math.abs(pyr2) < 1e-25) { pyr1 = 0.0; pyr2 = 0.0 }
            p.xl1 = pxl1; p.xl2 = pxl2; p.yl1 = pyl1; p.yl2 = pyl2; p.xr1 = pxr1; p.xr2 = pxr2; p.yr1 = pyr1; p.yr2 = pyr2
            q.xl1 = pyl1; q.xl2 = pyl2; q.yl1 = qyl1; q.yl2 = qyl2; q.xr1 = pyr1; q.xr2 = pyr2; q.yr1 = qyr1; q.yr2 = qyr2
        }

        /** Q in dB for a Butterworth lowpass/highpass biquad (Web Audio Q is in dB for these types). */
        const val BUTTER = -3.0103
    }
}
