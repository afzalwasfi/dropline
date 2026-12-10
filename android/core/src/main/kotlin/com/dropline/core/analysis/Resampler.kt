package com.dropline.core.analysis

import com.dropline.core.model.Pcm
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Sample-rate conversion.
 *
 * [resample] — high quality, zero-phase, stateless windowed-sinc (Kaiser) polyphase resampler for
 * any pair of rates. Output sample `j` is the band-limited input evaluated at time `j / dstRate`
 * (no delay), so whole tracks can be converted in one call and chunks are processed in parallel.
 * Rational ratios (all common audio rates: 44100<->48000, 48000->22050, 32000, 96000, ...) use an
 * exact polyphase table; awkward ratios fall back to a finely sampled table with linear
 * interpolation between phases.
 *
 * Default quality ([Quality.HIGH]): 48 taps per output (scaled up when downsampling), Kaiser
 * beta 8.0, -6 dB at 0.93 x the lower Nyquist, passband flat (< 0.01 dB) to 0.833 x lower Nyquist
 * (18.4 kHz at 44.1 kHz), stopband >= 80 dB from 1.036 x. Multi-threaded on the common ForkJoin pool.
 *
 * [resampleBrowser] — bit-for-bit algorithm of Blink's SincResampler (what Chrome's
 * `decodeAudioData` uses to bring a decoded file to the context rate). Used by [Preprocess] so the
 * analyser sees the same 22050 Hz signal as the web app.
 */
object Resampler {

    /**
     * Kernel designs (Kaiser-windowed sinc; "Nyq" = Nyquist of the lower of the two rates; tap
     * counts are per output sample when upsampling, scaled by src/dst when downsampling).
     */
    enum class Quality(internal val halfTaps: Int, internal val beta: Double, internal val cutoff: Double) {
        /** 64 taps: flat (0.01 dB) to 0.873 Nyq, >= 80 dB stopband from 1.034 Nyq, side lobes ~ -95 dB. */
        BEST(32, 8.6, 0.95),
        /** 48 taps (default): flat (0.01 dB) to 0.833 Nyq (18.4 kHz @ 44.1k), >= 80 dB from 1.036 Nyq, side lobes ~ -88 dB. */
        HIGH(24, 8.0, 0.93),
        /** 32 taps: flat (0.01 dB) to 0.785 Nyq, >= 75 dB from 1.2 Nyq (~70 dB right above Nyquist). */
        FAST(16, 6.5, 0.91),
    }

    /** Number of output samples [resample] produces: ceil(n * dst / src). */
    fun outputLength(inputLength: Int, srcRate: Int, dstRate: Int): Int =
        ((inputLength.toLong() * dstRate + srcRate - 1) / srcRate).toInt()

    /** Resample one channel (high quality). */
    fun resample(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray =
        resample(input, srcRate, dstRate, Quality.HIGH)

    fun resample(input: FloatArray, srcRate: Int, dstRate: Int, quality: Quality, parallel: Boolean = true): FloatArray {
        require(srcRate > 0 && dstRate > 0) { "bad rates $srcRate -> $dstRate" }
        if (srcRate == dstRate) return input.copyOf()
        val outLen = outputLength(input.size, srcRate, dstRate)
        val out = FloatArray(outLen)
        if (outLen == 0) return out
        val k = kernelFor(srcRate, dstRate, quality)
        if (parallel) Par.chunks(outLen, 1 shl 14) { a, b -> k.process(input, out, a, b) } else k.process(input, out, 0, outLen)
        return out
    }

    /**
     * Resample a stereo pair in one pass (same filter as two [resample] calls — only the float
     * summation order differs — but faster: coefficients are loaded once for both channels).
     */
    fun resampleStereo(
        left: FloatArray, right: FloatArray, srcRate: Int, dstRate: Int,
        quality: Quality = Quality.HIGH, parallel: Boolean = true,
    ): Pair<FloatArray, FloatArray> {
        require(left.size == right.size) { "channel length mismatch" }
        if (srcRate == dstRate) return Pair(left.copyOf(), right.copyOf())
        val outLen = outputLength(left.size, srcRate, dstRate)
        val ol = FloatArray(outLen)
        val or = FloatArray(outLen)
        val k = kernelFor(srcRate, dstRate, quality)
        if (!k.rational) {
            if (parallel) Par.chunks(outLen, 1 shl 14) { a, b -> k.process(left, ol, a, b); k.process(right, or, a, b) }
            else { k.process(left, ol, 0, outLen); k.process(right, or, 0, outLen) }
        } else if (parallel) Par.chunks(outLen, 1 shl 14) { a, b -> k.processStereo(left, right, ol, or, a, b) }
        else k.processStereo(left, right, ol, or, 0, outLen)
        return Pair(ol, or)
    }

    /** Resample interleaved 16-bit stereo audio (e.g. decoded audio to the engine rate). */
    fun resample(pcm: Pcm, dstRate: Int, quality: Quality = Quality.HIGH): Pcm {
        if (pcm.sampleRate == dstRate) return pcm
        val n = pcm.frames
        val l = FloatArray(n)
        val r = FloatArray(n)
        val d = pcm.data
        for (i in 0 until n) { l[i] = d[2 * i] * Pcm.SCALE; r[i] = d[2 * i + 1] * Pcm.SCALE }
        val (lo, ro) = resampleStereo(l, r, pcm.sampleRate, dstRate, quality)
        return Pcm.fromFloats(dstRate, lo, ro)
    }

    // ------------------------------------------------------------------ HQ polyphase kernel

    private class Kernel(
        val phases: Int,          // L (rational) or table resolution (fallback)
        val taps: Int,            // taps per phase
        val half: Int,            // taps / 2: input index of tap 0 is ip - half + 1
        val table: FloatArray,    // (phases + 1) * taps, row p = fractional offset p / phases
        val num: Long,            // position of output j in input samples = j * num / den
        val den: Long,
        val rational: Boolean,
    ) {
        fun process(x: FloatArray, out: FloatArray, j0: Int, j1: Int) {
            if (rational) processRational(x, out, j0, j1) else processInterp(x, out, j0, j1)
        }

        /** Exact polyphase: output j sits at input position j*M/L; phase and index advance incrementally. */
        private fun processRational(x: FloatArray, out: FloatArray, j0: Int, j1: Int) {
            val n = x.size
            val t = taps
            val L = den.toInt()
            val stepI = (num / den).toInt()
            val stepR = (num % den).toInt()
            val pos0 = j0.toLong() * num
            var ip = (pos0 / den).toInt()
            var rem = (pos0 - ip.toLong() * den).toInt()
            val tab = table
            for (j in j0 until j1) {
                val start = ip - half + 1
                val row = rem * t
                out[j] = if (start >= 0 && start + t <= n) dot(x, start, tab, row, t) else edgeDot(x, start, row, t, n)
                ip += stepI
                rem += stepR
                if (rem >= L) { rem -= L; ip++ }
            }
        }

        fun processStereo(xl: FloatArray, xr: FloatArray, ol: FloatArray, or: FloatArray, j0: Int, j1: Int) {
            val n = xl.size
            val t = taps
            val L = den.toInt()
            val stepI = (num / den).toInt()
            val stepR = (num % den).toInt()
            val pos0 = j0.toLong() * num
            var ip = (pos0 / den).toInt()
            var rem = (pos0 - ip.toLong() * den).toInt()
            val h = table
            for (j in j0 until j1) {
                val start = ip - half + 1
                val row = rem * t
                if (start >= 0 && start + t <= n) {
                    var a0 = 0f; var a1 = 0f; var b0 = 0f; var b1 = 0f
                    var i = 0
                    while (i < t) { // t is even
                        val c0 = h[row + i]; val c1 = h[row + i + 1]
                        a0 += xl[start + i] * c0; b0 += xr[start + i] * c0
                        a1 += xl[start + i + 1] * c1; b1 += xr[start + i + 1] * c1
                        i += 2
                    }
                    ol[j] = a0 + a1; or[j] = b0 + b1
                } else {
                    ol[j] = edgeDot(xl, start, row, t, n); or[j] = edgeDot(xr, start, row, t, n)
                }
                ip += stepI
                rem += stepR
                if (rem >= L) { rem -= L; ip++ }
            }
        }

        private fun edgeDot(x: FloatArray, start: Int, row: Int, t: Int, n: Int): Float {
            var a = 0f
            for (i in 0 until t) {
                val xi = start + i
                if (xi < 0 || xi >= n) continue
                a += x[xi] * table[row + i]
            }
            return a
        }

        /** Awkward ratios: table of [phases] fractional offsets, linear interpolation between rows. */
        private fun processInterp(x: FloatArray, out: FloatArray, j0: Int, j1: Int) {
            val n = x.size
            val t = taps
            for (j in j0 until j1) {
                val pos = j.toLong() * num
                val ip = (pos / den).toInt()
                val rem = pos - ip.toLong() * den
                val start = ip - half + 1
                val fp = rem.toDouble() / den * phases
                val p = fp.toInt()
                val row = p * t
                val frac2 = (fp - p).toFloat()
                val a: Float
                val b: Float
                if (start >= 0 && start + t <= n) {
                    a = dot(x, start, table, row, t)
                    b = dot(x, start, table, row + t, t)
                } else {
                    a = edgeDot(x, start, row, t, n)
                    b = edgeDot(x, start, row + t, t, n)
                }
                out[j] = a + (b - a) * frac2
            }
        }
    }

    /** 4-accumulator dot product (breaks the add dependency chain; JIT-friendly). */
    private fun dot(x: FloatArray, xo: Int, h: FloatArray, ho: Int, n: Int): Float {
        var s0 = 0f; var s1 = 0f; var s2 = 0f; var s3 = 0f
        var i = 0
        val n4 = n and 3.inv()
        while (i < n4) {
            s0 += x[xo + i] * h[ho + i]
            s1 += x[xo + i + 1] * h[ho + i + 1]
            s2 += x[xo + i + 2] * h[ho + i + 2]
            s3 += x[xo + i + 3] * h[ho + i + 3]
            i += 4
        }
        while (i < n) { s0 += x[xo + i] * h[ho + i]; i++ }
        return (s0 + s1) + (s2 + s3)
    }

    private val kernelCache = HashMap<String, Kernel>()

    private fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)

    private fun bessI0(x: Double): Double {
        var s = 1.0
        var t = 1.0
        val q = x * x / 4
        var k = 1
        while (k < 200) {
            t *= q / (k.toDouble() * k)
            s += t
            if (t < s * 1e-17) break
            k++
        }
        return s
    }

    private fun kernelFor(src: Int, dst: Int, q: Quality): Kernel = synchronized(kernelCache) {
        kernelCache.getOrPut("$src/$dst/$q") { buildKernel(src, dst, q) }
    }

    private fun buildKernel(src: Int, dst: Int, q: Quality): Kernel {
        val g = gcd(src.toLong(), dst.toLong())
        val L = dst / g            // output steps per M input samples
        val M = src / g
        val rational = L <= 4096
        val phases = if (rational) L.toInt() else 2048
        val ratio = min(1.0, dst.toDouble() / src) // < 1 when downsampling
        val half = ceil(q.halfTaps / ratio).toInt()
        val taps = 2 * half
        val fc = 0.5 * q.cutoff * ratio            // cutoff in cycles per input sample
        val i0b = bessI0(q.beta)
        val rows = if (rational) phases else phases + 1
        val table = FloatArray((rows + 1) * taps)
        val tmp = DoubleArray(taps)
        for (p in 0 until rows) {
            val frac = p.toDouble() / phases
            var sum = 0.0
            for (i in 0 until taps) {
                val tt = (i - half + 1) - frac          // tap time relative to the output position
                val u = tt / (half.toDouble())
                val w = if (u <= -1.0 || u >= 1.0) 0.0 else bessI0(q.beta * sqrt(1 - u * u)) / i0b
                val a = 2 * PI * fc * tt
                val s = if (tt == 0.0) 2 * fc else sin(a) / (PI * tt)
                tmp[i] = s * w
                sum += tmp[i]
            }
            for (i in 0 until taps) table[p * taps + i] = (tmp[i] / sum).toFloat() // unity DC gain per phase
        }
        return if (rational) Kernel(phases, taps, half, table, M, L, true)
        else Kernel(phases, taps, half, table, src.toLong(), dst.toLong(), false)
    }

    // ------------------------------------------------------------------ Blink SincResampler

    private const val BLINK_KERNEL = 32
    private const val BLINK_OFFSETS = 32
    private const val BLINK_BLOCK = 512

    private val blinkCache = HashMap<Double, FloatArray>()

    /** Blink SincResampler::InitializeKernel (Blackman alpha 0.16, cutoff 0.9 x lower Nyquist). */
    private fun blinkKernel(scale: Double): FloatArray = synchronized(blinkCache) {
        blinkCache.getOrPut(scale) {
            val k = FloatArray(BLINK_KERNEL * (BLINK_OFFSETS + 1))
            val alpha = 0.16
            val a0 = 0.5 * (1.0 - alpha)
            val a1 = 0.5
            val a2 = 0.5 * alpha
            var sincScale = if (scale > 1.0) 1.0 / scale else 1.0
            sincScale *= 0.9
            val n = BLINK_KERNEL
            val halfSize = n / 2
            for (oi in 0..BLINK_OFFSETS) {
                val sub = oi.toDouble() / BLINK_OFFSETS
                for (i in 0 until n) {
                    val s = sincScale * PI * (i - halfSize - sub)
                    var sinc = if (s == 0.0) 1.0 else sin(s) / s
                    sinc *= sincScale
                    val xx = (i - sub) / n
                    val window = a0 - a1 * kotlin.math.cos(2 * PI * xx) + a2 * kotlin.math.cos(2 * PI * 2.0 * xx)
                    k[i + oi * BLINK_KERNEL] = (sinc * window).toFloat()
                }
            }
            k
        }
    }

    /** Output length Chrome uses when sample-rate converting a decoded buffer. */
    fun browserOutputLength(inputLength: Int, srcRate: Int, dstRate: Int): Int =
        if (srcRate == dstRate) inputLength else (inputLength / (srcRate.toDouble() / dstRate)).toLong().toInt()

    /** Supplies input samples: copy input[start until start + count] into dst[0 until count]. */
    fun interface SampleReader {
        fun read(start: Int, dst: FloatArray, count: Int)
    }

    /**
     * Chrome / Blink `SincResampler` (as used by `AudioBus::CreateBySampleRateConverting` in
     * `decodeAudioData`): 32-tap Blackman-windowed sinc, 32 kernel offsets with linear
     * interpolation, virtual source index accumulated per output with 512-frame block wrap.
     */
    fun resampleBrowser(input: FloatArray, srcRate: Int, dstRate: Int, parallel: Boolean = true): FloatArray {
        if (srcRate == dstRate) return input.copyOf()
        return resampleBrowser(input.size, srcRate, dstRate, parallel, input, null)
    }

    /** Streaming variant: input of length [n] is pulled through [reader] in chunks (no full-length copy). */
    fun resampleBrowser(n: Int, srcRate: Int, dstRate: Int, parallel: Boolean = true, reader: SampleReader): FloatArray {
        if (srcRate == dstRate) {
            val out = FloatArray(n)
            var s = 0
            while (s < n) { val c = min(1 shl 16, n - s); val buf = FloatArray(c); reader.read(s, buf, c); System.arraycopy(buf, 0, out, s, c); s += c }
            return out
        }
        return resampleBrowser(n, srcRate, dstRate, parallel, null, reader)
    }

    private fun resampleBrowser(n: Int, srcRate: Int, dstRate: Int, parallel: Boolean, input: FloatArray?, reader: SampleReader?): FloatArray {
        val scale = srcRate.toDouble() / dstRate
        val outLen = browserOutputLength(n, srcRate, dstRate)
        val out = FloatArray(outLen)
        if (outLen == 0) return out
        val kernel = blinkKernel(scale)
        // The virtual source index recurrence is cheap: run it once sequentially to get each chunk's
        // start state, so chunks can be convolved independently (bit-identical to one pass).
        val threads = if (parallel) java.util.concurrent.ForkJoinPool.getCommonPoolParallelism().coerceAtLeast(1) else 1
        val chunk = max(1 shl 14, (outLen + 4 * threads - 1) / (4 * threads))
        val nChunks = (outLen + chunk - 1) / chunk
        val startBase = IntArray(nChunks)
        val startV = DoubleArray(nChunks)
        var v = 0.0
        var base = 0
        for (j in 0 until outLen) {
            while (v >= BLINK_BLOCK) { v -= BLINK_BLOCK; base += BLINK_BLOCK }
            if (j % chunk == 0) { startBase[j / chunk] = base; startV[j / chunk] = v }
            v += scale
        }
        val body = { c: Int ->
            val j0 = c * chunk
            val j1 = min(outLen, j0 + chunk)
            if (input != null) {
                blinkProcess(input, 0, n, out, kernel, scale, j0, j1, startBase[c], startV[c])
            } else {
                // input window needed by this chunk (positions advance by `scale` per output)
                val lo = startBase[c] + startV[c].toInt() - BLINK_KERNEL / 2
                val hi = lo + ceil((j1 - j0) * scale).toInt() + BLINK_KERNEL + 2
                val a = max(0, lo)
                val b = min(n, hi)
                val buf = FloatArray(max(0, b - a))
                if (b > a) reader!!.read(a, buf, b - a)
                blinkProcess(buf, a, n, out, kernel, scale, j0, j1, startBase[c], startV[c])
            }
        }
        if (nChunks == 1) body(0) else Par.chunks(nChunks, 1) { a, b -> for (c in a until b) body(c) }
        return out
    }

    /**
     * Blink SincResampler::Process inner loop for outputs [j0, j1). `x[i - xBase]` holds input
     * sample i for every i the chunk needs inside [0, n); samples outside [0, n) are zero.
     */
    private fun blinkProcess(
        x: FloatArray, xBase: Int, n: Int, out: FloatArray, kernel: FloatArray, scale: Double,
        j0: Int, j1: Int, base0: Int, v0: Double,
    ) {
        val half = BLINK_KERNEL / 2
        var base = base0
        var v = v0
        for (j in j0 until j1) {
            while (v >= BLINK_BLOCK) { v -= BLINK_BLOCK; base += BLINK_BLOCK }
            val si = v.toInt()
            val rem = v - si
            val voi = rem * BLINK_OFFSETS
            val oi = voi.toInt()
            val k1 = oi * BLINK_KERNEL
            val k2 = k1 + BLINK_KERNEL
            val start = base + si - half
            var s1: Float
            var s2: Float
            if (start >= 0 && start + BLINK_KERNEL <= n) {
                s1 = dot(x, start - xBase, kernel, k1, BLINK_KERNEL)
                s2 = if (voi != oi.toDouble()) dot(x, start - xBase, kernel, k2, BLINK_KERNEL) else 0f // f == 0 -> unused
            } else {
                s1 = 0f; s2 = 0f
                for (i in 0 until BLINK_KERNEL) {
                    val xi = start + i
                    if (xi < 0 || xi >= n) continue
                    s1 += x[xi - xBase] * kernel[k1 + i]
                    s2 += x[xi - xBase] * kernel[k2 + i]
                }
            }
            val f = voi - oi
            out[j] = ((1.0 - f) * s1 + f * s2).toFloat()
            v += scale
        }
    }
}
