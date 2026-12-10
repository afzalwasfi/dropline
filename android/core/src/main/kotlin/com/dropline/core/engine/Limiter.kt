package com.dropline.core.engine

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Stereo-linked look-ahead peak limiter replacing the JS DynamicsCompressor
 * (threshold -2.5 dB, knee 1.5, ratio 20, attack 2 ms, release 120 ms).
 *
 * Chromium's compressor adds an automatic make-up gain (about +1.2 dB at these settings: the
 * smoothness test measured the limiter output 1.2 dB above the bus); [makeupDb] reproduces that so
 * the loudness matches. Peaks are then held under [ceilingDb] with a look-ahead gain computer:
 * required gain -> sliding minimum over the look-ahead window (+ smooth release) -> moving average
 * over the window, applied to the delayed signal. The average of values that are all <= the needed
 * gain guarantees no overshoot, and the ramp it produces is click-free (no instant attack, no pumping
 * from a fast release). Allocation-free after construction.
 */
internal class Limiter(
    sampleRate: Int,
    private val ceilingDb: Double = -1.0,
    makeupDb: Double = 1.2,
    lookaheadSec: Double = 0.0025,
    releaseSec: Double = 0.12,
) {
    private val ceiling = 10.0.pow(ceilingDb / 20)
    private val makeup = 10.0.pow(makeupDb / 20)
    private val w = max(1, (lookaheadSec * sampleRate).roundToInt())
    private val relCoef = 1 - exp(-1.0 / (releaseSec * sampleRate))

    // delay line for the audio (w samples)
    private val dl = DoubleArray(w)
    private val dr = DoubleArray(w)
    private var dPos = 0

    // sliding-window minimum of the required gain over the last w+1 samples (monotonic deque)
    private val qCap = Integer.highestOneBit(w + 2) * 2
    private val qMask = qCap - 1
    private val qVal = DoubleArray(qCap)
    private val qIdx = LongArray(qCap)
    private var qHead = 0
    private var qLen = 0
    private var n = 0L

    // moving average of the (released) envelope over w samples
    private val avgBuf = DoubleArray(w) { 1.0 }
    private var avgPos = 0
    private var avgSum = w.toDouble()
    private var env = 1.0
    private var sinceResum = 0

    /** Last block's gain reduction in dB (<= 0), for metering. */
    var lastGainDb = 0.0
        private set

    fun process(l: DoubleArray, r: DoubleArray, nFrames: Int) {
        var minG = 1.0
        for (i in 0 until nFrames) {
            val xl = l[i] * makeup
            val xr = r[i] * makeup
            val pk = max(abs(xl), abs(xr))
            val need = if (pk > ceiling) ceiling / pk else 1.0
            // push into the monotonic deque (keep increasing values)
            while (qLen > 0 && qVal[(qHead + qLen - 1) and qMask] >= need) qLen--
            val tail = (qHead + qLen) and qMask
            qVal[tail] = need; qIdx[tail] = n; qLen++
            while (qIdx[qHead] < n - w) { qHead = (qHead + 1) and qMask; qLen-- }
            val target = qVal[qHead]
            // instant attack (the averaging below makes it smooth), exponential release
            env = if (target < env) target else env + (target - env) * relCoef
            // moving average over w samples
            avgSum += env - avgBuf[avgPos]
            avgBuf[avgPos] = env
            avgPos++; if (avgPos == w) avgPos = 0
            if (++sinceResum >= 65536) { sinceResum = 0; var s = 0.0; for (v in avgBuf) s += v; avgSum = s }
            val g = min(1.0, avgSum / w)
            if (g < minG) minG = g
            // delayed audio
            val ol = dl[dPos]; val or = dr[dPos]
            dl[dPos] = xl; dr[dPos] = xr
            dPos++; if (dPos == w) dPos = 0
            var yl = ol * g; var yr = or * g
            // safety (never needed in practice)
            if (yl > 1.0) yl = 1.0 else if (yl < -1.0) yl = -1.0
            if (yr > 1.0) yr = 1.0 else if (yr < -1.0) yr = -1.0
            l[i] = yl; r[i] = yr
            n++
        }
        lastGainDb = 20 * kotlin.math.log10(minG)
    }
}
