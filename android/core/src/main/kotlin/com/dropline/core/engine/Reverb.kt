package com.dropline.core.engine

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Reverb return of the JS engine: a ConvolverNode (normalize = true) loaded with makeIR(ctx, 3.4).
 *
 * Implemented as true convolution with the same generated impulse response, using a two-level
 * uniformly-partitioned overlap-save FFT convolver (both channels packed into one complex FFT):
 *  - level 1: IR[0, 4096) in 256-sample partitions (FFT 512)
 *  - level 2: IR[4096, end) in 4096-sample partitions (FFT 8192); the multiply-accumulates of the
 *    older partitions are spread over the 16 level-1 blocks of each level-2 period, so the CPU spike
 *    at a level-2 boundary is only one FFT + one IFFT + one partition.
 * The convolver has 256 samples (5.8 ms at 44.1 kHz) of latency, i.e. a tiny pre-delay on the wet
 * signal (the IR itself fades in over its first 12 ms). The engine only runs it while the reverb send
 * is in use and for the length of its tail afterwards.
 */
internal class Reverb(private val sampleRate: Int, seconds: Double = 3.4, random: Random = Random(0x5eed)) {
    private val irL: DoubleArray
    private val irR: DoubleArray
    val irLength: Int

    private val b1 = 256
    private val headLen = 4096
    private val b2 = 4096
    private val level1: Level
    private val level2: Level
    private val ringSize = 8192
    private val ringL = DoubleArray(ringSize)
    private val ringR = DoubleArray(ringSize)
    private var m = 0L                 // input samples consumed
    private val in1L = DoubleArray(b1); private val in1R = DoubleArray(b1); private var fill1 = 0
    private val in2L = DoubleArray(b2); private val in2R = DoubleArray(b2); private var fill2 = 0
    private var silent = Long.MAX_VALUE / 2 // input samples since the last non-zero input
    val active: Boolean get() = silent < irLength + 2L * b2 + b1

    init {
        val ir = makeIR(sampleRate, seconds, random)
        val scale = normalizationScale(ir, sampleRate)
        irL = DoubleArray(ir[0].size) { ir[0][it] * scale }
        irR = DoubleArray(ir[1].size) { ir[1][it] * scale }
        irLength = irL.size
        level1 = Level(b1, 0, min(headLen, irLength))
        level2 = Level(b2, headLen, irLength)
    }

    /** Adds the wet signal for n input frames to outL/outR (scaled by [gain]). */
    fun process(inL: DoubleArray, inR: DoubleArray, outL: DoubleArray, outR: DoubleArray, n: Int, gain: Double) {
        for (i in 0 until n) {
            val xl = inL[i]; val xr = inR[i]
            if (xl != 0.0 || xr != 0.0) {
                if (!active) clear()
                silent = 0
            } else silent++
            in1L[fill1] = xl; in1R[fill1] = xr; fill1++
            in2L[fill2] = xl; in2R[fill2] = xr; fill2++
            if (fill1 == b1) {
                fill1 = 0
                level2.stagger()
                if (fill2 == b2) {
                    fill2 = 0
                    level2.block(in2L, in2R, (m + 1 - b2) + headLen)
                }
                level1.block(in1L, in1R, m + 1 - b1)
            }
            // output y[m - b1]
            val idx = ((m - b1) and (ringSize - 1).toLong()).toInt()
            outL[i] += gain * ringL[idx]
            outR[i] += gain * ringR[idx]
            ringL[idx] = 0.0; ringR[idx] = 0.0
            m++
        }
    }

    private fun clear() {
        ringL.fill(0.0); ringR.fill(0.0)
        level1.clear(); level2.clear()
    }

    /** One uniformly partitioned overlap-save convolver for IR[from, to). */
    private inner class Level(val bs: Int, from: Int, to: Int) {
        val n = 2 * bs
        val half = bs + 1
        val fft = Fft(n)
        val parts = maxOf(1, ceil((to - from).toDouble() / bs).toInt())
        // partition spectra, (half) bins each, re/im, L and R
        val hLr = Array(parts) { DoubleArray(half) }
        val hLi = Array(parts) { DoubleArray(half) }
        val hRr = Array(parts) { DoubleArray(half) }
        val hRi = Array(parts) { DoubleArray(half) }
        // frequency-domain delay line of input spectra
        val xLr = Array(parts) { DoubleArray(half) }
        val xLi = Array(parts) { DoubleArray(half) }
        val xRr = Array(parts) { DoubleArray(half) }
        val xRi = Array(parts) { DoubleArray(half) }
        var cur = 0 // slot of the newest input spectrum
        val prevL = DoubleArray(bs); val prevR = DoubleArray(bs)
        val re = DoubleArray(n); val im = DoubleArray(n)
        val accLr = DoubleArray(half); val accLi = DoubleArray(half)
        val accRr = DoubleArray(half); val accRi = DoubleArray(half)
        var pending = parts // next partition to accumulate (staggered mode); parts = done

        init {
            for (p in 0 until parts) {
                re.fill(0.0); im.fill(0.0)
                for (i in 0 until bs) {
                    val j = from + p * bs + i
                    if (j < to) { re[i] = irL[j]; im[i] = irR[j] }
                }
                fft.transform(re, im)
                split(re, im, hLr[p], hLi[p], hRr[p], hRi[p])
            }
            re.fill(0.0); im.fill(0.0)
        }

        fun clear() {
            for (p in 0 until parts) { xLr[p].fill(0.0); xLi[p].fill(0.0); xRr[p].fill(0.0); xRi[p].fill(0.0) }
            prevL.fill(0.0); prevR.fill(0.0)
            accLr.fill(0.0); accLi.fill(0.0); accRr.fill(0.0); accRi.fill(0.0)
            pending = parts
        }

        /** Z = FFT(xL + i xR) -> XL, XR (bins 0..n/2). */
        private fun split(re: DoubleArray, im: DoubleArray, lr: DoubleArray, li: DoubleArray, rr: DoubleArray, ri: DoubleArray) {
            for (k in 0 until half) {
                val nk = (n - k) and (n - 1)
                val ar = re[k]; val ai = im[k]; val br = re[nk]; val bi = -im[nk] // conj(Z[n-k])
                lr[k] = 0.5 * (ar + br); li[k] = 0.5 * (ai + bi)
                // (Z - conj(Z[n-k])) / 2i
                val dr = ar - br; val di = ai - bi
                rr[k] = 0.5 * di; ri[k] = -0.5 * dr
            }
        }

        private fun mac(p: Int) {
            val slot = ((cur - p) % parts + parts) % parts
            val hlr = hLr[p]; val hli = hLi[p]; val hrr = hRr[p]; val hri = hRi[p]
            val xlr = xLr[slot]; val xli = xLi[slot]; val xrr = xRr[slot]; val xri = xRi[slot]
            for (k in 0 until half) {
                accLr[k] += xlr[k] * hlr[k] - xli[k] * hli[k]
                accLi[k] += xlr[k] * hli[k] + xli[k] * hlr[k]
                accRr[k] += xrr[k] * hrr[k] - xri[k] * hri[k]
                accRi[k] += xrr[k] * hri[k] + xri[k] * hrr[k]
            }
        }

        /** Spread the older partitions' MACs (for the next block) over the level-1 blocks. */
        fun stagger() {
            if (pending >= parts) return
            val per = ceil((parts - 1).toDouble() / (b2 / b1)).toInt()
            var c = 0
            // the slot of the *next* block's newest spectrum will be cur+1; partition p pairs with (next - p)
            while (pending < parts && c < per) { macNext(pending); pending++; c++ }
        }

        private fun macNext(p: Int) {
            // for block (cur+1), partition p >= 1 uses the spectrum at slot (cur + 1 - p)
            val saved = cur
            cur = (cur + 1) % parts
            mac(p)
            cur = saved
        }

        /** A full input block arrived; y for times [t0, t0 + bs) is added to the ring. */
        fun block(inL: DoubleArray, inR: DoubleArray, t0: Long) {
            for (i in 0 until bs) {
                re[i] = prevL[i]; im[i] = prevR[i]
                re[bs + i] = inL[i]; im[bs + i] = inR[i]
            }
            System.arraycopy(inL, 0, prevL, 0, bs); System.arraycopy(inR, 0, prevR, 0, bs)
            fft.transform(re, im)
            cur = (cur + 1) % parts
            split(re, im, xLr[cur], xLi[cur], xRr[cur], xRi[cur])
            val staggered = this === level2 && parts > 1
            if (staggered) {
                // partitions 1.. were accumulated during the last period (finish any leftovers)
                while (pending < parts) { mac(pending); pending++ }
                mac(0)
            } else {
                accLr.fill(0.0); accLi.fill(0.0); accRr.fill(0.0); accRi.fill(0.0)
                for (p in 0 until parts) mac(p)
            }
            // W = YL + i YR (full spectrum from the half spectra)
            for (k in 0 until half) {
                re[k] = accLr[k] - accRi[k]
                im[k] = accLi[k] + accRr[k]
            }
            for (k in half until n) {
                val j = n - k // conj(YL[j]) + i conj(YR[j])
                re[k] = accLr[j] + accRi[j]
                im[k] = -accLi[j] + accRr[j]
            }
            fft.transform(re, im, inverse = true)
            val inv = 1.0 / n
            for (i in 0 until bs) {
                val idx = ((t0 + i) and (ringSize - 1).toLong()).toInt()
                ringL[idx] += re[bs + i] * inv
                ringR[idx] += im[bs + i] * inv
            }
            if (staggered) {
                accLr.fill(0.0); accLi.fill(0.0); accRr.fill(0.0); accRi.fill(0.0)
                pending = 1
            }
        }
    }

    companion object {
        /** JS makeIR(ctx, sec): decaying, progressively darker stereo noise with a 12 ms fade-in. */
        fun makeIR(sr: Int, sec: Double, random: Random): Array<FloatArray> {
            val n = floor(sec * sr).toInt()
            return Array(2) {
                val d = FloatArray(n)
                var lp = 0.0
                for (i in 0 until n) {
                    val t = i.toDouble() / sr
                    val env = (1 - i.toDouble() / n).pow(2) * exp(-t * 1.1)
                    val a = min(0.92, 0.15 + t * 0.3)
                    lp = lp * a + (random.nextDouble() * 2 - 1) * (1 - a)
                    d[i] = (lp * env * 2.2 * (if (i < sr * 0.012) i / (sr * 0.012) else 1.0)).toFloat()
                }
                d
            }
        }

        /** Web Audio spec ConvolverNode normalisation (normalize = true). */
        fun normalizationScale(ir: Array<FloatArray>, sr: Int): Double {
            val gainCalibration = 0.00125
            val gainCalibrationSampleRate = 44100.0
            val minPower = 0.000125
            var power = 0.0
            for (ch in ir) { var p = 0.0; for (v in ch) p += v.toDouble() * v; power += p }
            power = sqrt(power / (ir.size * ir[0].size))
            if (!power.isFinite() || power < minPower) power = minPower
            var scale = 1 / power
            scale *= gainCalibration
            scale *= gainCalibrationSampleRate / sr
            if (ir.size == 4) scale *= 0.5
            return scale
        }
    }
}
