package com.dropline.core.analysis

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Helpers that reproduce JavaScript (V8) numeric semantics exactly, so the analyser port makes
 * the same decisions as web/analyzer-worker.js:
 *  - all arithmetic is done in Double; values are rounded to Float only where JS stores into a
 *    Float32Array (`Math.fround` == Kotlin `toFloat()`),
 *  - transcendental functions go through [StrictMath] (fdlibm, the same library V8 ports),
 *  - `Math.round` is round-half-up (not Kotlin's half-even), `toFixed` is decimal half-up on the
 *    exact binary value, `Math.hypot` uses V8's normalised Kahan summation.
 */
internal object Js {
    /** JS `Math.round`: nearest integer, ties toward +infinity. */
    fun round(x: Double): Double {
        if (x.isNaN() || x.isInfinite()) return x
        val f = floor(x)
        return if (x - f >= 0.5) f + 1.0 else f
    }

    fun roundI(x: Double): Int = round(x).toInt()

    /** `+x.toFixed(n)` */
    fun toFixed(x: Double, n: Int): Double {
        if (x.isNaN() || x.isInfinite()) return x
        return BigDecimal(x).setScale(n, RoundingMode.HALF_UP).toDouble()
    }

    /** `(a, x, b) => Math.max(a, Math.min(b, x))` */
    fun clamp(x: Double, a: Double, b: Double): Double = max(a, min(b, x))
    fun clamp(x: Int, a: Int, b: Int): Int = max(a, min(b, x))

    /** V8 `Math.hypot(a, b)` (torque MathHypot: normalise by the max, Kahan-sum the squares). */
    fun hypot(a: Double, b: Double): Double {
        val x = abs(a)
        val y = abs(b)
        if (x == Double.POSITIVE_INFINITY || y == Double.POSITIVE_INFINITY) return Double.POSITIVE_INFINITY
        if (x.isNaN() || y.isNaN()) return Double.NaN
        var m = 0.0
        if (x > m) m = x
        if (y > m) m = y
        if (m == 0.0) return 0.0
        var sum = 0.0
        var comp = 0.0
        var n = x / m
        var summand = n * n - comp
        var prelim = sum + summand
        comp = (prelim - sum) - summand
        sum = prelim
        n = y / m
        summand = n * n - comp
        prelim = sum + summand
        comp = (prelim - sum) - summand
        sum = prelim
        return sqrt(sum) * m
    }

    /** `Math.log2` — port of V8 base::ieee754::log2 (FreeBSD msun e_log2.c). */
    fun log2(x: Double): Double = Ieee754.log2(x)

    /**
     * `Math.log`. V8's log is (near) correctly rounded, unlike fdlibm's (StrictMath): with
     * StrictMath, key.conf differed from the JS reference in the 14th digit, with Math.log
     * (a near correctly rounded intrinsic / libm) it is bit-identical.
     */
    fun log(x: Double) = Math.log(x)

    /** `Math.log10` — port of V8 base::ieee754::log10 (FreeBSD msun e_log10.c). */
    fun log10(x: Double) = Ieee754.log10(x)
    fun exp(x: Double) = StrictMath.exp(x)
    fun pow(x: Double, y: Double) = StrictMath.pow(x, y)
    fun cos(x: Double) = StrictMath.cos(x)
    fun sin(x: Double) = StrictMath.sin(x)

    /** JS truthiness fallback `v || d` for numbers (0 and NaN are falsy). */
    fun or(v: Double, d: Double): Double = if (v == 0.0 || v.isNaN()) d else v

    // ---- mean / std / percentile / zscore (analyzer-worker.js helpers)
    fun mean(a: FloatArray, s: Int = 0, e: Int = a.size): Double {
        var t = 0.0
        for (i in s until e) t += a[i]
        return if (e > s) t / (e - s) else 0.0
    }

    fun mean(a: DoubleArray, s: Int = 0, e: Int = a.size): Double {
        var t = 0.0
        for (i in s until e) t += a[i]
        return if (e > s) t / (e - s) else 0.0
    }

    fun mean(a: IntArray): Double {
        var t = 0.0
        for (v in a) t += v
        return if (a.isNotEmpty()) t / a.size else 0.0
    }

    fun std(a: FloatArray): Double {
        val m = mean(a)
        var t = 0.0
        for (v in a) { val d = v - m; t += d * d }
        return sqrt(t / max(1, a.size))
    }

    fun std(a: DoubleArray): Double {
        val m = mean(a)
        var t = 0.0
        for (v in a) { val d = v - m; t += d * d }
        return sqrt(t / max(1, a.size))
    }

    private fun pickSorted(s: DoubleArray, n: Int, p: Double): Double {
        if (n == 0) return 0.0
        java.util.Arrays.sort(s, 0, n)
        return s[clamp(floor(p * (n - 1)).toInt(), 0, n - 1)]
    }

    fun percentile(a: FloatArray, p: Double): Double {
        val s = DoubleArray(a.size)
        var n = 0
        for (v in a) if (v.isFinite()) s[n++] = v.toDouble()
        return pickSorted(s, n, p)
    }

    fun percentile(a: DoubleArray, p: Double): Double {
        val s = DoubleArray(a.size)
        var n = 0
        for (v in a) if (v.isFinite()) s[n++] = v
        return pickSorted(s, n, p)
    }

    fun median(a: DoubleArray) = percentile(a, 0.5)

    /** zscore(Array.from(x)) -> plain doubles */
    fun zscore(arr: DoubleArray): DoubleArray {
        val m = mean(arr)
        val s = or(std(arr), 1.0)
        return DoubleArray(arr.size) { (arr[it] - m) / s }
    }

    fun toDoubles(a: FloatArray) = DoubleArray(a.size) { a[it].toDouble() }

    /** Float32Array movingAvg (centred, window w, shrinking at the edges). */
    fun movingAvg(a: FloatArray, w: Int): FloatArray {
        val n = a.size
        val out = FloatArray(n)
        val h = Math.floorDiv(w, 2)
        var s = 0.0
        var cnt = 0
        var lo = 0
        var hi = -1
        for (i in 0 until n) {
            val l = max(0, i - h)
            val r = min(n - 1, i + h)
            while (hi < r) { hi++; s += a[hi]; cnt++ }
            while (lo < l) { s -= a[lo]; lo++; cnt-- }
            out[i] = (s / cnt).toFloat()
        }
        return out
    }

    fun interp(a: FloatArray, x: Double): Double {
        if (x <= 0) return a[0].toDouble()
        val i = floor(x).toInt()
        if (i >= a.size - 1) return a[a.size - 1].toDouble()
        val f = x - i
        return a[i] * (1 - f) + a[i + 1] * f
    }

    fun interp(a: DoubleArray, x: Double): Double {
        if (x <= 0) return a[0]
        val i = floor(x).toInt()
        if (i >= a.size - 1) return a[a.size - 1]
        val f = x - i
        return a[i] * (1 - f) + a[i + 1] * f
    }

    fun cosSim(a: FloatArray, b: FloatArray): Double {
        var d = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            d += x * y; na += x * x; nb += y * y
        }
        return if (na > 0 && nb > 0) d / sqrt(na * nb) else 0.0
    }

    fun db(x: Double) = 10 * log10(x + 1e-12)
}

/**
 * Ports of the V8 (base/ieee754.cc, from FreeBSD msun) log2 / log10, which differ from Java's
 * fdlibm-5.3 StrictMath.log10 in the last ulp for some inputs.
 */
internal object Ieee754 {
    private const val TWO54 = 1.80143985094819840000e+16
    private const val LG1 = 6.666666666666735130e-01
    private const val LG2 = 3.999999999940941908e-01
    private const val LG3 = 2.857142874366239149e-01
    private const val LG4 = 2.222219843214978396e-01
    private const val LG5 = 1.818357216161805012e-01
    private const val LG6 = 1.531383769920937332e-01
    private const val LG7 = 1.479819860511658591e-01
    private const val IVLN2HI = 1.44269504072144627571e+00
    private const val IVLN2LO = 1.67517131648865118353e-10
    private const val IVLN10HI = 4.34294481878168880939e-01
    private const val IVLN10LO = 2.50829467116452752298e-11
    private const val LOG10_2HI = 3.01029995663611771306e-01
    private const val LOG10_2LO = 3.69423907715893078616e-13

    private fun kLog1p(f: Double): Double {
        val s = f / (2.0 + f)
        val z = s * s
        val w = z * z
        val t1 = w * (LG2 + w * (LG4 + w * LG6))
        val t2 = z * (LG1 + w * (LG3 + w * (LG5 + w * LG7)))
        val r = t2 + t1
        val hfsq = 0.5 * f * f
        return s * (hfsq + r)
    }

    private fun hi(x: Double) = (java.lang.Double.doubleToRawLongBits(x) ushr 32).toInt()
    private fun lo(x: Double) = java.lang.Double.doubleToRawLongBits(x).toInt()
    private fun withHi(x: Double, h: Int) =
        java.lang.Double.longBitsToDouble((h.toLong() shl 32) or (java.lang.Double.doubleToRawLongBits(x) and 0xFFFFFFFFL))
    private fun clearLo(x: Double) = java.lang.Double.longBitsToDouble(java.lang.Double.doubleToRawLongBits(x) and -0x100000000L)

    /** Shared argument reduction of e_log2.c / e_log10.c: x = 2^k * (1 + f), then [body] (k, f). */
    private inline fun reduce(x0: Double, body: (k: Int, f: Double) -> Double): Double {
        var x = x0
        var hx = hi(x)
        val lx = lo(x)
        var k = 0
        if (hx < 0x00100000) {
            if (((hx and 0x7fffffff) or lx) == 0) return Double.NEGATIVE_INFINITY
            if (hx < 0) return Double.NaN
            k -= 54; x *= TWO54
            hx = hi(x)
        }
        if (hx >= 0x7ff00000) return x + x
        if (hx == 0x3ff00000 && lo(x) == 0) return 0.0
        k += (hx shr 20) - 1023
        hx = hx and 0x000fffff
        val i = (hx + 0x95f64) and 0x100000
        x = withHi(x, hx or (i xor 0x3ff00000))
        k += (i shr 20)
        return body(k, x - 1.0)
    }

    private const val LN2_HI = 6.93147180369123816490e-01
    private const val LN2_LO = 1.90821492927058770002e-10

    /** fdlibm 5.3 e_log.c (V8 base::ieee754::log). */
    fun log(x0: Double): Double {
        var x = x0
        var hx = hi(x)
        val lx = lo(x)
        var k = 0
        if (hx < 0x00100000) {
            if (((hx and 0x7fffffff) or lx) == 0) return Double.NEGATIVE_INFINITY
            if (hx < 0) return Double.NaN
            k -= 54; x *= TWO54
            hx = hi(x)
        }
        if (hx >= 0x7ff00000) return x + x
        k += (hx shr 20) - 1023
        hx = hx and 0x000fffff
        var i = (hx + 0x95f64) and 0x100000
        x = withHi(x, hx or (i xor 0x3ff00000))
        k += (i shr 20)
        val f = x - 1.0
        if ((0x000fffff and (2 + hx)) < 3) {
            if (f == 0.0) {
                if (k == 0) return 0.0
                val dk = k.toDouble()
                return dk * LN2_HI + dk * LN2_LO
            }
            val r = f * f * (0.5 - 0.33333333333333333 * f)
            if (k == 0) return f - r
            val dk = k.toDouble()
            return dk * LN2_HI - ((r - dk * LN2_LO) - f)
        }
        val s = f / (2.0 + f)
        val dk = k.toDouble()
        val z = s * s
        i = hx - 0x6147a
        val w = z * z
        val j = 0x6b851 - hx
        val t1 = w * (LG2 + w * (LG4 + w * LG6))
        val t2 = z * (LG1 + w * (LG3 + w * (LG5 + w * LG7)))
        i = i or j
        val r = t2 + t1
        return if (i > 0) {
            val hfsq = 0.5 * f * f
            if (k == 0) f - (hfsq - s * (hfsq + r)) else dk * LN2_HI - ((hfsq - (s * (hfsq + r) + dk * LN2_LO)) - f)
        } else {
            if (k == 0) f - s * (f - r) else dk * LN2_HI - ((s * (f - r) - dk * LN2_LO) - f)
        }
    }

    fun log2(x0: Double): Double = reduce(x0) { k, f ->
        val y = k.toDouble()
        val hfsq = 0.5 * f * f
        val r = kLog1p(f)
        val hi = clearLo(f - hfsq)
        val lo = (f - hi) - hfsq + r
        var valHi = hi * IVLN2HI
        var valLo = (lo + hi) * IVLN2LO + lo * IVLN2HI
        val w = y + valHi
        valLo += (y - w) + valHi
        valHi = w
        valLo + valHi
    }

    fun log10(x0: Double): Double = reduce(x0) { k, f ->
        val y = k.toDouble()
        val hfsq = 0.5 * f * f
        val r = kLog1p(f)
        val hi = clearLo(f - hfsq)
        val lo = (f - hi) - hfsq + r
        var valHi = hi * IVLN10HI
        val y2 = y * LOG10_2HI
        var valLo = y * LOG10_2LO + (lo + hi) * IVLN10LO + lo * IVLN10HI
        val w = y2 + valHi
        valLo += (y2 - w) + valHi
        valHi = w
        valLo + valHi
    }
}

/**
 * Radix-2 complex FFT, in place, identical operation order to `getFFT` in analyzer-worker.js
 * (so results are bit-identical to the JS reference).
 */
class Fft(val n: Int) {
    private val rev = IntArray(n)
    private val stages = Integer.numberOfTrailingZeros(n)
    // per-stage contiguous twiddles: stage s (size 2^(s+1)) uses cos/sin[k * n/size], k < size/2
    private val stCos = arrayOfNulls<DoubleArray>(stages)
    private val stSin = arrayOfNulls<DoubleArray>(stages)

    init {
        require(n >= 2 && Integer.bitCount(n) == 1) { "FFT size must be a power of two" }
        val cos = DoubleArray(n / 2)
        val sin = DoubleArray(n / 2)
        for (i in 0 until n / 2) {
            cos[i] = Js.cos(2 * Math.PI * i / n)
            sin[i] = Js.sin(2 * Math.PI * i / n)
        }
        for (i in 0 until n) {
            var r = 0
            var x = i
            for (j in 0 until stages) { r = (r shl 1) or (x and 1); x = x shr 1 }
            rev[i] = r
        }
        for (s in 0 until stages) {
            val size = 2 shl s
            val half = size shr 1
            val step = n / size
            stCos[s] = DoubleArray(half) { cos[it * step] }
            stSin[s] = DoubleArray(half) { sin[it * step] }
        }
    }

    /**
     * In-place forward FFT. Every butterfly performs exactly the JS operations
     * (`tre = re[l]*c + im[l]*s; tim = im[l]*c - re[l]*s; ...`) with the same twiddles; only the
     * order in which the independent butterflies of a stage are visited differs.
     */
    fun transform(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        for (s in 0 until stages) {
            val size = 2 shl s
            val half = size shr 1
            val wc = stCos[s]!!
            val ws = stSin[s]!!
            if (half < 16) {
                for (k in 0 until half) {
                    val c = wc[k]
                    val sn = ws[k]
                    var j = k
                    while (j < n) {
                        val l = j + half
                        val rl = re[l]; val il = im[l]
                        val tre = rl * c + il * sn
                        val tim = il * c - rl * sn
                        val rj = re[j]; val ij = im[j]
                        re[l] = rj - tre; im[l] = ij - tim
                        re[j] = rj + tre; im[j] = ij + tim
                        j += size
                    }
                }
            } else {
                var i = 0
                while (i < n) {
                    for (k in 0 until half) {
                        val j = i + k
                        val l = j + half
                        val c = wc[k]
                        val sn = ws[k]
                        val rl = re[l]; val il = im[l]
                        val tre = rl * c + il * sn
                        val tim = il * c - rl * sn
                        val rj = re[j]; val ij = im[j]
                        re[l] = rj - tre; im[l] = ij - tim
                        re[j] = rj + tre; im[j] = ij + tim
                    }
                    i += size
                }
            }
        }
    }

    companion object {
        private val ffts = HashMap<Int, Fft>()
        private val hanns = HashMap<Int, DoubleArray>()

        /** Shared (immutable, thread-safe) instance for size [n]. */
        fun of(n: Int): Fft = synchronized(ffts) { ffts.getOrPut(n) { Fft(n) } }

        /** Periodic Hann window `0.5 - 0.5 cos(2 pi i / n)` (shared, do not modify). */
        fun hann(n: Int): DoubleArray = synchronized(hanns) {
            hanns.getOrPut(n) { DoubleArray(n) { 0.5 - 0.5 * Js.cos(2 * Math.PI * it / n) } }
        }
    }
}
