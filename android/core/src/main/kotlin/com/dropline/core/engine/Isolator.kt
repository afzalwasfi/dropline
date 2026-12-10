package com.dropline.core.engine

/**
 * The deck's 3-band Linkwitz-Riley isolator (exactly the JS node graph: low = LP220·LP220,
 * mid = HP220·HP220·LP XO·LP XO, high = HP XO·HP XO, every section a Web Audio Butterworth
 * biquad), fused into one per-sample loop per channel for speed (the three bands are independent
 * dependency chains, so the CPU overlaps them). Fixed coefficients -> transposed direct form II.
 *
 * Exact identity used to save one section: for Butterworth sections designed with the same w0/alpha
 * (the Web Audio formulas), LP^2 + HP^2 = AP, the 2nd-order allpass with the same denominator, so
 * HP220·HP220(x) = AP220(x) - LP220·LP220(x) - the low band is already computed.
 */
internal class Isolator(sr: Int) {
    companion object {
        /** Mid/high crossover (JS XO_HIGH): the mid band holds nearly all of a lead vocal, so a mid kill takes it out. */
        const val XO_HIGH = 4000.0
    }

    private val lp220 = Biquad(sr, false, 220.0)
    private val lpXo = Biquad(sr, false, XO_HIGH)
    private val hpXo = Biquad(sr, true, XO_HIGH)
    // 8 sections x 2 states, per channel
    private val stL = DoubleArray(16)
    private val stR = DoubleArray(16)

    fun reset() { stL.fill(0.0); stR.fill(0.0) }

    /** In place: x = low*gl + mid*gm + high*gh, gains linearly interpolated from (g0) to (g1) over n. */
    fun process(x: DoubleArray, n: Int, l0: Double, l1: Double, m0: Double, m1: Double, h0: Double, h1: Double, left: Boolean) {
        val st = if (left) stL else stR
        val a0 = lp220.b0; val a1 = lp220.b1; val a2 = lp220.b2; val aa1 = lp220.a1; val aa2 = lp220.a2
        val c0 = lpXo.b0; val c1 = lpXo.b1; val c2 = lpXo.b2; val ca1 = lpXo.a1; val ca2 = lpXo.a2
        val d0 = hpXo.b0; val d1 = hpXo.b1; val d2 = hpXo.b2; val da1 = hpXo.a1; val da2 = hpXo.a2
        var s0 = st[0]; var s1 = st[1]; var s2 = st[2]; var s3 = st[3]
        var s4 = st[4]; var s5 = st[5]
        var s8 = st[8]; var s9 = st[9]; var s10 = st[10]; var s11 = st[11]
        var s12 = st[12]; var s13 = st[13]; var s14 = st[14]; var s15 = st[15]
        val inv = 1.0 / n
        val dl = (l1 - l0) * inv; val dm = (m1 - m0) * inv; val dh = (h1 - h0) * inv
        for (i in 0 until n) {
            val v = x[i]
            // low: LP220 -> LP220
            val y1 = a0 * v + s0; s0 = a1 * v - aa1 * y1 + s1; s1 = a2 * v - aa2 * y1
            val y2 = a0 * y1 + s2; s2 = a1 * y1 - aa1 * y2 + s3; s3 = a2 * y1 - aa2 * y2
            // mid: HP220 -> HP220 (= AP220 - LP220·LP220) -> LP XO -> LP XO
            val ap = aa2 * v + s4; s4 = aa1 * v - aa1 * ap + s5; s5 = v - aa2 * ap
            val u2 = ap - y2
            val u3 = c0 * u2 + s8; s8 = c1 * u2 - ca1 * u3 + s9; s9 = c2 * u2 - ca2 * u3
            val u4 = c0 * u3 + s10; s10 = c1 * u3 - ca1 * u4 + s11; s11 = c2 * u3 - ca2 * u4
            // high: HP XO -> HP XO
            val w1 = d0 * v + s12; s12 = d1 * v - da1 * w1 + s13; s13 = d2 * v - da2 * w1
            val w2 = d0 * w1 + s14; s14 = d1 * w1 - da1 * w2 + s15; s15 = d2 * w1 - da2 * w2
            x[i] = y2 * (l0 + dl * i) + u4 * (m0 + dm * i) + w2 * (h0 + dh * i)
        }
        st[0] = s0; st[1] = s1; st[2] = s2; st[3] = s3; st[4] = s4; st[5] = s5
        st[8] = s8; st[9] = s9; st[10] = s10; st[11] = s11; st[12] = s12; st[13] = s13; st[14] = s14; st[15] = s15
        // flush denormals
        for (k in 0 until 16) if (st[k] < 1e-30 && st[k] > -1e-30) st[k] = 0.0
    }
}
