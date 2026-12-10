package com.dropline.autodj.decode

/**
 * Streams audio through a whole-array resampler ([resample], e.g. core Resampler.resample) in
 * chunks, so a 4-minute track never needs full-length float copies of its source.
 *
 * Exactness: chunk starts and margins are multiples of P = srcRate / gcd(srcRate, dstRate), so
 * chunk boundaries fall exactly on output samples (P input samples == Q output samples). Each
 * chunk is resampled with [marginSamples] of real neighbouring input on both sides and only its
 * centre is kept, so — for any time-invariant resampler whose output sample k sits at input time
 * k * src / dst (no latency offset) and whose kernel is shorter than the margin — the result equals
 * resampling the whole signal at once. ChunkedResamplerTest checks that against the real resampler.
 *
 * Input: interleaved [channels]-channel float blocks via [push]; output: per-channel blocks via [sink].
 */
class ChunkedResampler(
    private val channels: Int,
    val srcRate: Int,
    val dstRate: Int,
    chunkSeconds: Double = 4.0,
    marginSamples: Int = 4096,
    private val resample: (FloatArray, Int, Int) -> FloatArray = CoreDsp::resample,
    private val sink: (out: Array<FloatArray>, from: Int, count: Int) -> Unit,
) {
    private val p: Int
    private val q: Int
    private val chunk: Int
    private val margin: Int
    private val passthrough = srcRate == dstRate

    // input retained from global index bufStart (per channel)
    private var buf: Array<FloatArray>
    private var bufStart = 0L
    private var bufLen = 0
    private var nextChunk = 0L     // global input index of the next chunk to emit
    private var inTotal = 0L
    private var finished = false
    private val passOut: Array<FloatArray>

    init {
        require(channels >= 1 && srcRate > 0 && dstRate > 0)
        val g = gcd(srcRate, dstRate)
        p = srcRate / g
        q = dstRate / g
        chunk = p * maxOf(1, ((chunkSeconds * srcRate) / p).toInt())
        margin = p * ((marginSamples + p - 1) / p)
        buf = Array(channels) { FloatArray(if (passthrough) 0 else chunk + 2 * margin + 4096) }
        passOut = Array(channels) { FloatArray(if (passthrough) 4096 else 0) }
    }

    fun push(interleaved: FloatArray, frames: Int) {
        check(!finished)
        if (frames <= 0) return
        if (passthrough) { emitPassthrough(interleaved, frames); return }
        ensureCapacity(bufLen + frames)
        for (c in 0 until channels) {
            val b = buf[c]
            var j = c
            var i = bufLen
            repeat(frames) { b[i++] = interleaved[j]; j += channels }
        }
        bufLen += frames
        inTotal += frames
        while (inTotal >= nextChunk + chunk + margin) processChunk(final = false)
    }

    fun finish() {
        if (finished) return
        finished = true
        if (passthrough) return
        while (nextChunk < inTotal) processChunk(final = true)
    }

    private fun processChunk(final: Boolean) {
        val s0 = nextChunk
        val left = minOf(margin.toLong(), s0).toInt()
        val inStart = s0 - left
        val inEnd = if (final) minOf(inTotal, s0 + chunk + margin) else s0 + chunk + margin
        val len = (inEnd - inStart).toInt()
        val off = (inStart - bufStart).toInt()
        val keepFrom = (left.toLong() * q / p).toInt()
        val coreEnd = minOf(s0 + chunk, inTotal)
        val isLast = final && coreEnd >= inTotal
        val want = ((coreEnd - s0) * q / p).toInt()
        val outs = Array(channels) { c ->
            val seg = buf[c].copyOfRange(off, off + len)
            resample(seg, srcRate, dstRate)
        }
        val avail = outs[0].size - keepFrom
        // the very last chunk keeps whatever the resampler produces for the tail (its rounding rules)
        val count = if (isLast) maxOf(0, avail) else minOf(want, maxOf(0, avail))
        if (count > 0) sink(outs, keepFrom, count)
        nextChunk = s0 + chunk
        // drop input that no later chunk needs (keep `margin` samples before the next chunk)
        val keepGlobal = maxOf(bufStart, nextChunk - margin)
        val drop = minOf(bufLen.toLong(), keepGlobal - bufStart).toInt()
        if (drop > 0) {
            for (c in 0 until channels) System.arraycopy(buf[c], drop, buf[c], 0, bufLen - drop)
            bufLen -= drop
            bufStart += drop
        }
    }

    private fun emitPassthrough(interleaved: FloatArray, frames: Int) {
        if (passOut[0].size < frames) for (c in 0 until channels) passOut[c] = FloatArray(frames)
        for (c in 0 until channels) {
            val o = passOut[c]
            var j = c
            for (i in 0 until frames) { o[i] = interleaved[j]; j += channels }
        }
        sink(passOut, 0, frames)
    }

    private fun ensureCapacity(n: Int) {
        if (buf[0].size >= n) return
        val cap = maxOf(n, buf[0].size * 3 / 2)
        for (c in 0 until channels) buf[c] = buf[c].copyOf(cap)
    }

    companion object {
        tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}

/** Growable interleaved 16-bit stereo buffer (what [com.dropline.core.model.Pcm] stores). */
class StereoShortBuilder(initialFrames: Int) {
    private var data = ShortArray(maxOf(2, initialFrames * 2))
    var frames = 0
        private set

    fun append(l: FloatArray, r: FloatArray, from: Int, count: Int) {
        val need = (frames + count) * 2
        if (data.size < need) data = data.copyOf(maxOf(need, (data.size * 5L / 4).toInt().coerceAtMost(Int.MAX_VALUE - 8)))
        var o = frames * 2
        for (i in from until from + count) {
            data[o++] = toShort(l[i])
            data[o++] = toShort(r[i])
        }
        frames += count
    }

    fun build(): ShortArray = if (data.size == frames * 2) data else data.copyOf(frames * 2)

    private fun toShort(v: Float): Short {
        val s = v * 32767f
        return (if (s >= 32767f) 32767f else if (s <= -32768f) -32768f else s).toInt().toShort()
    }
}

/** Growable mono float buffer. */
class FloatBuilder(initial: Int) {
    private var data = FloatArray(maxOf(16, initial))
    var size = 0
        private set

    fun append(src: FloatArray, from: Int, count: Int) {
        if (data.size < size + count) data = data.copyOf(maxOf(size + count, data.size * 5 / 4))
        System.arraycopy(src, from, data, size, count)
        size += count
    }

    fun build(): FloatArray = if (data.size == size) data else data.copyOf(size)
}
