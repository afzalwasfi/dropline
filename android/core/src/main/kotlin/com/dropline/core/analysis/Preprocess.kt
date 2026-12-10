package com.dropline.core.analysis

import com.dropline.core.model.Pcm
import kotlin.math.sqrt

/**
 * Analyser input preparation — reproduces web/analysis.js `doAnalyze`:
 *
 *  1. `decodeAudioData` in a 22050 Hz context: each channel is sample-rate converted with Blink's
 *     SincResampler ([Resampler.resampleBrowser]),
 *  2. a GainNode with channelCount 1 / 'speakers' down-mixes stereo to mono: 0.5 * (L + R)
 *     (done before resampling here — it is linear, so identical up to float rounding, at half the cost),
 *  3. the OfflineAudioContext is `max(22050, length)` frames long (short files are zero padded),
 *  4. the K-weighted copy = BiquadFilterNode highpass (f = 38 Hz, Q = 0.5 dB) -> highshelf
 *     (f = 1500 Hz, gain = +4 dB), coefficients per the W3C Web Audio spec (Audio EQ Cookbook with Q
 *     in dB for low/high-pass), processed like Blink's Biquad (double coefficients/state, float I/O).
 *
 * For exact parity with the web app pass the audio at the rate it was decoded at (the file's native
 * rate, e.g. 48000 for opus), because that is the rate Chrome resampled from.
 */
object Preprocess {
    const val SR = 22050

    /** Stereo float channels at [srcRate] -> (mono22k, kWeighted22k). */
    fun prepare(left: FloatArray, right: FloatArray, srcRate: Int): Pair<FloatArray, FloatArray> {
        require(left.size == right.size) { "channel length mismatch" }
        val m = Resampler.resampleBrowser(left.size, srcRate, SR) { start, dst, count ->
            for (i in 0 until count) dst[i] = 0.5f * left[start + i] + 0.5f * right[start + i]
        }
        return finish(m)
    }

    /** Interleaved 16-bit stereo (e.g. the decoded track) -> (mono22k, kWeighted22k). */
    fun prepare(pcm: Pcm): Pair<FloatArray, FloatArray> {
        val d = pcm.data
        val m = Resampler.resampleBrowser(pcm.frames, pcm.sampleRate, SR) { start, dst, count ->
            for (i in 0 until count) {
                val f = 2 * (start + i)
                dst[i] = 0.5f * (d[f] * Pcm.SCALE) + 0.5f * (d[f + 1] * Pcm.SCALE)
            }
        }
        return finish(m)
    }

    /** Already down-mixed mono at [srcRate] -> (mono22k, kWeighted22k). */
    fun prepareMono(mono: FloatArray, srcRate: Int): Pair<FloatArray, FloatArray> =
        finish(Resampler.resampleBrowser(mono, srcRate, SR))

    private fun finish(mono22k: FloatArray): Pair<FloatArray, FloatArray> {
        val m = if (mono22k.size < SR) mono22k.copyOf(SR) else mono22k // OfflineAudioContext length max(SR, n)
        return Pair(m, kWeight(m, SR))
    }

    /** Web Audio 'speakers' stereo -> mono down-mix. */
    fun downmix(left: FloatArray, right: FloatArray): FloatArray =
        FloatArray(left.size) { 0.5f * left[it] + 0.5f * right[it] }

    /** K-weighting approximation used by the web app: highpass 38 Hz (Q 0.5 dB) + highshelf 1500 Hz +4 dB. */
    fun kWeight(x: FloatArray, sampleRate: Int = SR): FloatArray {
        val hp = Biquad.highpass(38.0, 0.5, sampleRate.toDouble())
        val hs = Biquad.highshelf(1500.0, 4.0, sampleRate.toDouble())
        val y = FloatArray(x.size)
        hp.process(x, y)
        hs.process(y, y)
        return y
    }

    /** Web Audio BiquadFilterNode (spec coefficient formulas, Blink processing: double state, float I/O). */
    class Biquad(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) {
        private val b0 = b0 / a0
        private val b1 = b1 / a0
        private val b2 = b2 / a0
        private val a1 = a1 / a0
        private val a2 = a2 / a0

        /** In-place safe. Filter state starts at zero for every call. */
        fun process(src: FloatArray, dst: FloatArray) {
            var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            for (i in src.indices) {
                val x = src[i]
                val y = (b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2).toFloat()
                dst[i] = y
                x2 = x1; x1 = x.toDouble(); y2 = y1; y1 = y.toDouble()
            }
        }

        companion object {
            /** Web Audio "highpass": Q is in dB. */
            fun highpass(f0: Double, qDb: Double, fs: Double): Biquad {
                val w0 = 2 * Math.PI * f0 / fs
                val alpha = StrictMath.sin(w0) / (2 * StrictMath.pow(10.0, qDb / 20))
                val c = StrictMath.cos(w0)
                return Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha)
            }

            /** Web Audio "highshelf" (S = 1). */
            fun highshelf(f0: Double, gainDb: Double, fs: Double): Biquad {
                val a = StrictMath.pow(10.0, gainDb / 40)
                val w0 = 2 * Math.PI * f0 / fs
                val c = StrictMath.cos(w0)
                val alpha = StrictMath.sin(w0) / 2 * sqrt((a + 1 / a) * (1 / 1.0 - 1) + 2)
                val sa = 2 * sqrt(a) * alpha
                return Biquad(
                    a * ((a + 1) + (a - 1) * c + sa),
                    -2 * a * ((a - 1) + (a + 1) * c),
                    a * ((a + 1) + (a - 1) * c - sa),
                    (a + 1) - (a - 1) * c + sa,
                    2 * ((a - 1) - (a + 1) * c),
                    (a + 1) - (a - 1) * c - sa,
                )
            }
        }
    }
}
