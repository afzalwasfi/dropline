package com.dropline.autodj.decode

import com.dropline.core.analysis.Resampler
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/** The streamed (chunked) resampling used for decoding must equal whole-array core Resampler output. */
class ChunkedResamplerTest {
    private fun signal(n: Int, rate: Int, seed: Int): FloatArray {
        val r = Random(seed)
        return FloatArray(n) { i ->
            val t = i.toDouble() / rate
            (0.4 * sin(2 * PI * (200 + 3000 * t) * t) + 0.2 * sin(2 * PI * 7000 * t) + 0.1 * (r.nextDouble() * 2 - 1)).toFloat()
        }
    }

    private fun check(src: Int, dst: Int, seconds: Double, blockSize: Int) {
        val n = (seconds * src).toInt() + 37
        val l = signal(n, src, 1)
        val rr = signal(n, src, 2)
        val wholeL = Resampler.resample(l, src, dst)
        val wholeR = Resampler.resample(rr, src, dst)
        val outL = ArrayList<Float>(); val outR = ArrayList<Float>()
        val cr = ChunkedResampler(2, src, dst, chunkSeconds = 1.0) { out, from, count ->
            for (i in from until from + count) { outL += out[0][i]; outR += out[1][i] }
        }
        val inter = FloatArray(blockSize * 2)
        var pos = 0
        while (pos < n) {
            val k = minOf(blockSize, n - pos)
            for (i in 0 until k) { inter[2 * i] = l[pos + i]; inter[2 * i + 1] = rr[pos + i] }
            cr.push(inter, k)
            pos += k
        }
        cr.finish()
        assertEquals("length $src->$dst", wholeL.size, outL.size)
        var maxErr = 0f
        for (i in wholeL.indices) {
            maxErr = maxOf(maxErr, abs(wholeL[i] - outL[i]), abs(wholeR[i] - outR[i]))
        }
        assertEquals("max error $src->$dst", 0f, maxErr, 1e-5f)
    }

    @Test fun upsample44to48() = check(44100, 48000, 4.3, 1024)
    @Test fun downsample48to44() = check(48000, 44100, 3.7, 4096)
    @Test fun upsample22to48() = check(22050, 48000, 3.2, 777)
    @Test fun oddRate() = check(32000, 48000, 2.9, 2048)
    @Test fun shortInput() = check(44100, 48000, 0.05, 333)

    @Test fun passthroughWhenRatesMatch() {
        val x = signal(5000, 48000, 3)
        val out = ArrayList<Float>()
        val cr = ChunkedResampler(1, 48000, 48000) { o, from, count -> for (i in from until from + count) out += o[0][i] }
        cr.push(x, x.size); cr.finish()
        assertEquals(x.toList(), out)
    }

    @Test fun shortBuilderClampsAndInterleaves() {
        val b = StereoShortBuilder(1)
        b.append(floatArrayOf(0f, 1.5f, -2f), floatArrayOf(0.5f, -0.5f, 1f), 0, 3)
        assertEquals(listOf<Short>(0, 16383, 32767, -16383, -32768, 32767), b.build().toList())
    }
}
