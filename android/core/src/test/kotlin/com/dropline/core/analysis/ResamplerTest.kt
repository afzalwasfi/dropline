package com.dropline.core.analysis

import com.dropline.core.model.Pcm
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ResamplerTest {

    private fun sine(n: Int, f: Double, rate: Int, amp: Double = 0.5) = FloatArray(n) { (amp * sin(2 * PI * f * it / rate)).toFloat() }

    /** Error of resampling a sine vs the ideal sine at the new rate (dB re signal), skipping edges. */
    private fun sineErrDb(f: Double, src: Int, dst: Int, q: Resampler.Quality = Resampler.Quality.HIGH): Double {
        val x = sine(src * 2, f, src)
        val y = Resampler.resample(x, src, dst, q)
        val ref = sine(y.size, f, dst)
        var e = 0.0; var s = 0.0
        for (i in 2000 until y.size - 2000) { val d = y[i].toDouble() - ref[i]; e += d * d; s += ref[i].toDouble() * ref[i] }
        return 10 * log10(e / s)
    }

    /** Output level (dB re input) of a sine that should be rejected (above the target Nyquist). */
    private fun rejectDb(f: Double, src: Int, dst: Int, q: Resampler.Quality = Resampler.Quality.HIGH): Double {
        val x = sine(src * 2, f, src)
        val y = Resampler.resample(x, src, dst, q)
        var e = 0.0
        for (i in 2000 until y.size - 2000) e += y[i].toDouble() * y[i]
        val rms = sqrt(e / (y.size - 4000))
        return 20 * log10(rms / (0.5 / sqrt(2.0)) + 1e-30)
    }

    @Test
    fun quality() {
        assertEquals(48000, Resampler.outputLength(44100, 44100, 48000))
        assertEquals(44100, Resampler.resample(FloatArray(48000), 48000, 44100).size)
        val rows = ArrayList<String>()
        for ((src, dst) in listOf(44100 to 48000, 48000 to 44100, 48000 to 22050, 44100 to 22050, 22050 to 48000, 48000 to 44099)) {
            for (q in Resampler.Quality.values()) {
                val lowNyq = minOf(src, dst) / 2.0
                val e1k = sineErrDb(1000.0, src, dst, q)
                val e8 = sineErrDb(0.8 * lowNyq, src, dst, q)
                val e85 = sineErrDb(0.85 * lowNyq, src, dst, q)
                val stop = if (dst < src) rejectDb(minOf(1.06 * lowNyq, src / 2.0 - 100), src, dst, q) else Double.NaN
                rows.add("%5d->%5d %-5s  err@1k %6.1f dB  err@0.80Nyq %6.1f dB  err@0.85Nyq %6.1f dB  alias@1.06Nyq %6.1f dB".format(src, dst, q, e1k, e8, e85, stop))
                if (q != Resampler.Quality.FAST) {
                    assertTrue(e1k < -85, "1 kHz error $e1k dB ($src->$dst)")
                    assertTrue(e8 < -70, "0.8 Nyquist error $e8 dB ($src->$dst)")
                    if (!stop.isNaN()) assertTrue(stop < -75, "stopband $stop dB ($src->$dst)")
                }
            }
        }
        println(rows.joinToString("\n", "Resampler quality:\n"))
    }

    @Test
    fun imagesRejectedWhenUpsampling() {
        // 44.1k -> 48k: a 20 kHz tone must not create an image at 44.1k - 20k = 24.1k (aliases to 23.9k at 48k)
        val src = 44100; val dst = 48000
        val x = sine(src * 2, 20000.0, src)
        val y = Resampler.resample(x, src, dst)
        // project onto the image frequency 48000 - 24100 = 23900 Hz
        var re = 0.0; var im = 0.0; var n = 0
        for (i in 2000 until y.size - 2000) { val w = 2 * PI * 23900.0 * i / dst; re += y[i] * Math.cos(w); im += y[i] * Math.sin(w); n++ }
        val img = 20 * log10(2 * sqrt(re * re + im * im) / n / 0.5)
        println("44.1k->48k: image of 20 kHz at 23.9 kHz: %.1f dB".format(img))
        assertTrue(img < -60, "image $img dB")
    }

    @Test
    fun performance() {
        val rnd = Random(1)
        val secs = 240
        val l44 = FloatArray(44100 * secs) { rnd.nextFloat() - 0.5f }
        val r44 = FloatArray(44100 * secs) { rnd.nextFloat() - 0.5f }
        val l48 = FloatArray(48000 * secs) { rnd.nextFloat() - 0.5f }
        val r48 = FloatArray(48000 * secs) { rnd.nextFloat() - 0.5f }
        fun time(label: String, reps: Int = 3, block: () -> Unit) {
            block() // warm up
            var best = Double.MAX_VALUE
            repeat(reps) { val t = System.nanoTime(); block(); best = minOf(best, (System.nanoTime() - t) / 1e6) }
            println("perf: %-58s %7.0f ms".format(label, best))
        }
        val threads = java.util.concurrent.ForkJoinPool.getCommonPoolParallelism()
        println("perf: common pool parallelism = $threads, cores = ${Runtime.getRuntime().availableProcessors()}")
        time("4-min stereo 44.1k -> 48k HIGH (default, both channels)") { Resampler.resample(l44, 44100, 48000); Resampler.resample(r44, 44100, 48000) }
        time("4-min stereo 44.1k -> 48k HIGH resampleStereo (one pass)") { Resampler.resampleStereo(l44, r44, 44100, 48000) }
        time("4-min stereo 44.1k -> 48k BEST (both channels)") { Resampler.resample(l44, 44100, 48000, Resampler.Quality.BEST); Resampler.resample(r44, 44100, 48000, Resampler.Quality.BEST) }
        time("4-min stereo 48k -> 44.1k HIGH (both channels)") { Resampler.resample(l48, 48000, 44100); Resampler.resample(r48, 48000, 44100) }
        time("4-min stereo 44.1k -> 48k FAST (both channels)") { Resampler.resample(l44, 44100, 48000, Resampler.Quality.FAST); Resampler.resample(r44, 44100, 48000, Resampler.Quality.FAST) }
        time("4-min stereo 44.1k -> 48k HIGH single-thread") { Resampler.resample(l44, 44100, 48000, Resampler.Quality.HIGH, parallel = false); Resampler.resample(r44, 44100, 48000, Resampler.Quality.HIGH, parallel = false) }
        time("4-min Preprocess.prepare 48k stereo (browser resample + K-w)") { Preprocess.prepare(l48, r48, 48000) }
        time("4-min Preprocess.prepare 44.1k stereo") { Preprocess.prepare(l44, r44, 44100) }
        val pcm = Pcm.fromFloats(44100, l44, r44)
        time("4-min Pcm 44.1k -> 48k (Resampler.resample(Pcm))", 1) { Resampler.resample(pcm, 48000) }
    }

    @Test
    fun browserResamplerIsChunkInvariant() {
        val rnd = Random(2)
        val x = FloatArray(48000 * 20) { rnd.nextFloat() - 0.5f }
        val a = Resampler.resampleBrowser(x, 48000, 22050, parallel = false)
        val b = Resampler.resampleBrowser(x, 48000, 22050, parallel = true)
        assertEquals(a.size, b.size)
        for (i in a.indices) assertEquals(a[i], b[i], "sample $i")
        val (sl, sr) = Resampler.resampleStereo(x, x, 48000, 44100)
        val c0 = Resampler.resample(x, 48000, 44100)
        for (i in c0.indices) { assertTrue(kotlin.math.abs(sl[i] - c0[i]) < 1e-5f && sl[i] == sr[i], "stereo sample $i") }
        val c = Resampler.resample(x, 48000, 44100, Resampler.Quality.HIGH, parallel = false)
        val d = Resampler.resample(x, 48000, 44100, Resampler.Quality.HIGH, parallel = true)
        for (i in c.indices) assertEquals(c[i], d[i], "sample $i")
    }
}
