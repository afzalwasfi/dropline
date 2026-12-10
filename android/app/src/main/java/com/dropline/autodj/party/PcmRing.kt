package com.dropline.autodj.party

import java.util.concurrent.atomic.AtomicLong

/**
 * Single-producer / single-consumer ring of interleaved stereo float frames. The producer is the
 * engine's audio thread (MixEngine output tap: must never block or allocate), the consumer is
 * WebRTC's capture thread. Lock-free: positions are monotonically increasing frame counters.
 */
class PcmRing(capacityFrames: Int) {
    private val cap = capacityFrames
    private val buf = FloatArray(cap * 2)
    private val writePos = AtomicLong(0)
    private val readPos = AtomicLong(0)

    @Volatile var sourceRate: Int = 48000
    /** Frames dropped because the consumer fell behind by more than the whole ring. */
    @Volatile var overruns = 0L; private set

    fun available(): Int = (writePos.get() - readPos.get()).toInt().coerceIn(0, cap)

    /** Producer side. Drops what doesn't fit (the consumer trims latency anyway). */
    fun write(src: FloatArray, frames: Int) {
        val w = writePos.get()
        val free = cap - (w - readPos.get()).toInt()
        val n = minOf(frames, free, src.size / 2)
        if (n < frames) overruns += (frames - n)
        if (n <= 0) return
        var idx = ((w % cap).toInt())
        var s = 0
        var left = n
        while (left > 0) {
            val run = minOf(left, cap - idx)
            System.arraycopy(src, s * 2, buf, idx * 2, run * 2)
            s += run; left -= run; idx = 0
        }
        writePos.set(w + n)
    }

    /** Consumer side: copies up to [frames] frames into [dst] (interleaved), returns frames read. */
    fun read(dst: FloatArray, dstOffsetFrames: Int, frames: Int): Int {
        val r = readPos.get()
        val n = minOf(frames, (writePos.get() - r).toInt())
        if (n <= 0) return 0
        var idx = (r % cap).toInt()
        var d = dstOffsetFrames
        var left = n
        while (left > 0) {
            val run = minOf(left, cap - idx)
            System.arraycopy(buf, idx * 2, dst, d * 2, run * 2)
            d += run; left -= run; idx = 0
        }
        readPos.set(r + n)
        return n
    }

    /** Consumer side: drop [frames] oldest frames. */
    fun skip(frames: Int) {
        val r = readPos.get()
        val n = minOf(frames, (writePos.get() - r).toInt())
        if (n > 0) readPos.set(r + n)
    }

    /** Consumer side: forget everything buffered. */
    fun clear() { readPos.set(writePos.get()) }
}

/**
 * Consumer that turns the ring into WebRTC capture buffers: 16-bit little-endian PCM, [outRate],
 * 1 or 2 channels, 10 ms at a time. Keeps the latency between [targetMs] and [maxMs] (engine and
 * capture clocks drift; after a stall it jumps back to the target), pre-buffers after an underrun
 * (silence instead of crackle) and resamples when the engine runs at another rate (linear).
 */
class PcmFeeder(private val ring: PcmRing, private val targetMs: Int = 60, private val maxMs: Int = 250) {
    private var scratch = FloatArray(2 * 1024)
    private var prebuffering = true
    // resampler state: frames a (prev) and b (next), position t in [0,1) between them
    private var aL = 0f; private var aR = 0f; private var bL = 0f; private var bR = 0f; private var t = 0.0
    private var lastRate = 0
    var underruns = 0L; private set

    /** Fill [out] (interleaved shorts, [channels] per frame) with [frames] frames at [outRate]. */
    fun fill(out: ShortArray, frames: Int, channels: Int, outRate: Int) {
        val srcRate = ring.sourceRate
        if (srcRate != lastRate) { lastRate = srcRate; t = 0.0; aL = 0f; aR = 0f; bL = 0f; bR = 0f }
        val step = srcRate.toDouble() / outRate
        val need = if (srcRate == outRate) frames else Math.floor(t + frames * step).toInt()
        val target = srcRate * targetMs / 1000
        val max = srcRate * maxMs / 1000
        var avail = ring.available()
        if (avail > max) { ring.skip(avail - target); avail = target }
        if (prebuffering) {
            if (avail >= target) prebuffering = false
            else { silence(out, frames, channels); return }
        }
        if (scratch.size < need * 2) scratch = FloatArray(need * 2 + 64)
        val got = ring.read(scratch, 0, need)
        if (got < need) {
            underruns++
            java.util.Arrays.fill(scratch, got * 2, need * 2, 0f)
            prebuffering = true
        }
        if (srcRate == outRate) {
            for (i in 0 until frames) write(out, i, channels, scratch[i * 2], scratch[i * 2 + 1])
        } else {
            var k = 0
            for (i in 0 until frames) {
                val f = t.toFloat()
                write(out, i, channels, aL + (bL - aL) * f, aR + (bR - aR) * f)
                t += step
                while (t >= 1.0) {
                    aL = bL; aR = bR
                    if (k < need) { bL = scratch[k * 2]; bR = scratch[k * 2 + 1] } else { bL = 0f; bR = 0f }
                    k++; t -= 1.0
                }
            }
        }
    }

    private fun silence(out: ShortArray, frames: Int, channels: Int) = java.util.Arrays.fill(out, 0, frames * channels, 0)

    private fun write(out: ShortArray, i: Int, channels: Int, l: Float, r: Float) {
        if (channels >= 2) { out[i * channels] = toS16(l); out[i * channels + 1] = toS16(r) }
        else out[i] = toS16((l + r) * 0.5f)
    }

    private fun toS16(v: Float): Short {
        val x = (v * 32767f)
        return when { x >= 32767f -> 32767; x <= -32768f -> -32768; else -> x.toInt() }.toShort()
    }
}
