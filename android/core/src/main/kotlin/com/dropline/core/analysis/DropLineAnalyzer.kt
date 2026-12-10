package com.dropline.core.analysis

import com.dropline.core.engine.TrackAnalyzer
import com.dropline.core.model.Analysis
import com.dropline.core.model.Conf
import com.dropline.core.model.KeyInfo
import com.dropline.core.model.Section
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Line-by-line port of web/analyzer-worker.js (ANALYSIS_VERSION 8): tempo, drift-aware beat grid,
 * downbeats, bars, sections, hook (chorus) detection, key (Camelot), loudness (LUFS), waveform.
 *
 * Numeric conventions follow the JS exactly (see [Js]): Float32Array storage is reproduced with
 * FloatArray + `toFloat()` on store, all arithmetic is Double in the same evaluation order, so
 * thresholds and argmax decisions behave identically. `kickDbg` is not produced.
 *
 * Input: 22050 Hz mono + K-weighted copy as produced by [Preprocess]. Thread-safe (no shared
 * mutable state); one analysis of a 4-minute track takes well under a second on a PC.
 */
class DropLineAnalyzer : TrackAnalyzer {

    override fun analyze(mono: FloatArray, kWeighted: FloatArray, sampleRate: Int): Analysis =
        Job(mono, kWeighted, sampleRate).run()

    private class Sec(
        val start: Int, val end: Int, val energy: Double, val low: Double, val rep: Double, val intense: Double,
    ) {
        var hook = 0.0
        var label = ""
    }

    private class KS(val pc: Int, val mode: String, val s: Double)
    private class Chg(val k: Int, val v: Double)

    /**
     * One analysis. The JS `analyze()` body is split into stage methods (state lives in fields) so
     * that every hot loop sits in a method small enough for the JIT (HotSpot / ART) to compile.
     */
    private class Job(val x: FloatArray, val kw: FloatArray, val sr: Int) {
        val t0 = System.currentTimeMillis()
        val len = x.size
        val duration = len.toDouble() / sr
        val N1 = 1024
        val H = 256
        val fps = sr.toDouble() / H
        val nFrames = max(8, Math.floorDiv(len - N1, H) + 1)

        // stft / onsets
        val fluxAll = FloatArray(nFrames)
        val fluxLow = FloatArray(nFrames)
        val fluxHigh = FloatArray(nFrames)
        val eLow = FloatArray(nFrames)
        val eMid = FloatArray(nFrames)
        val eHigh = FloatArray(nFrames)
        lateinit var Oall: FloatArray
        lateinit var Olow: FloatArray
        lateinit var Ohigh: FloatArray
        val O = FloatArray(nFrames)
        // tempo / grid
        var bestB = 120.0
        var bpm = 0.0
        var P = 0.0
        val Ophase = FloatArray(nFrames)
        var phi = 0.0
        var clarity = 0.0
        var nBeats = 0
        lateinit var valid: IntArray
        lateinit var beats: FloatArray
        var quantized = false
        var spread = 0.0
        var validFrac = 0.0
        // chroma / key
        val N2 = 4096
        val H2 = 2048
        val nF2 = max(1, Math.floorDiv(len - N2, H2) + 1)
        val chroma = FloatArray(nF2 * 12)
        val chromaE = FloatArray(nF2)
        lateinit var key: KeyInfo
        // beats / bars
        var nb2 = 0
        var dPhase = 0
        var downbeatConf = 0.0
        val cumE = DoubleArray(nFrames + 1)
        val cumL = DoubleArray(nFrames + 1)
        val cumHi = DoubleArray(nFrames + 1)
        val cumOn = DoubleArray(nFrames + 1)
        var nBars = 0
        lateinit var barTimes: FloatArray
        lateinit var barHigh: FloatArray
        lateinit var barOn: FloatArray
        lateinit var barChroma: ArrayList<FloatArray>
        var refRms = 0.0
        lateinit var relRms: FloatArray
        lateinit var relLow: FloatArray
        var firstMusicBar = 0
        var lastMusicBar = 0
        lateinit var intense: IntArray
        // structure
        lateinit var nov: FloatArray
        lateinit var novZ: DoubleArray
        var phraseOffset = 0
        lateinit var merged: ArrayList<Int>
        val sections = ArrayList<Sec>()
        var hookBar = 0
        var entryBar = 0
        var outroBar = 0
        // loudness / wave
        var lufs = 0.0
        var lufsMain = 0.0
        var peak = 0.0
        lateinit var barLufs: FloatArray
        lateinit var wave: ByteArray

        private val prof = profile
        private var tp = System.nanoTime()
        private fun mark(label: String) {
            val p = prof ?: return
            val t = System.nanoTime()
            synchronized(p) { p[label] = (p[label] ?: 0L) + (t - tp) }
            tp = t
        }

        fun run(): Analysis {
            stft(); mark("stft")
            onsets(); mark("onsets")
            coarseTempo(); mark("coarse tempo")
            fineTempo(); mark("fine tempo")
            globalPhase(); mark("global phase")
            trackBeats(); mark("beat tracking")
            kickRefine(); mark("kick refinement")
            chromagram(); mark("chroma")
            keyDetect(); mark("key")
            beatFeatures(); mark("beat features / downbeat")
            bars(); mark("bars")
            novelty(); mark("novelty / bounds")
            sectionsAndHook(); mark("repetition / sections")
            loudness(); mark("loudness")
            waveform(); mark("waveform")
            return build()
        }

        fun frameTime(f: Double) = (f * H + N1 / 2) / sr

        fun stft() {
            // Frames are processed in parallel chunks; a chunk first recomputes the frame before it
            // so `prev` (float log-magnitudes of the previous frame) is exactly what the sequential
            // JS loop would have.
            Par.chunks(nFrames, 256) { f0, f1 -> stftRange(f0, f1) }
            fluxAll[0] = 0f; fluxLow[0] = 0f; fluxHigh[0] = 0f
        }

        fun stftRange(f0: Int, f1: Int) {
            val fft1 = Fft.of(N1)
            val win1 = Fft.hann(N1)
            val nb = N1 / 2
            val binHz = sr.toDouble() / N1
            val kLow = max(1, Js.roundI(150 / binHz))
            val kHigh = Js.roundI(5000 / binHz)
            val kBandLo = Js.roundI(200 / binHz)
            val kBandHi = Js.roundI(2500 / binHz)
            val prev = FloatArray(nb)
            val re = DoubleArray(N1)
            val im = DoubleArray(N1)
            for (f in max(0, f0 - 1) until f1) {
                val off = f * H
                for (i in 0 until N1) {
                    val s = if (off + i < len) x[off + i].toDouble() else 0.0
                    re[i] = s * win1[i]; im[i] = 0.0
                }
                fft1.transform(re, im)
                var fa = 0.0; var fl = 0.0; var fh = 0.0; var el = 0.0; var em = 0.0; var eh = 0.0
                for (k in 1 until nb) {
                    val p = re[k] * re[k] + im[k] * im[k]
                    val mag = sqrt(p)
                    if (k <= kBandLo) el += p else if (k <= kBandHi) em += p else eh += p
                    val lg = Js.log(1 + 100 * mag)
                    val d = lg - prev[k]
                    prev[k] = lg.toFloat()
                    if (d > 0) {
                        fa += d
                        if (k <= kLow) fl += d
                        if (k >= kHigh) fh += d
                    }
                }
                if (f < f0) continue // warm-up frame: only provides `prev`
                fluxAll[f] = fa.toFloat(); fluxLow[f] = fl.toFloat(); fluxHigh[f] = fh.toFloat()
                eLow[f] = el.toFloat(); eMid[f] = em.toFloat(); eHigh[f] = eh.toFloat()
            }
        }

        fun prep(a: FloatArray): FloatArray {
            val m = Js.movingAvg(a, Js.roundI(fps * 0.6))
            val out = FloatArray(a.size)
            for (i in a.indices) out[i] = max(0.0, a[i] - m[i].toDouble()).toFloat()
            val s = Js.or(Js.mean(out), 1.0)
            for (i in a.indices) out[i] = (out[i] / s).toFloat()
            return out
        }

        fun onsets() {
            Oall = prep(fluxAll); Olow = prep(fluxLow); Ohigh = prep(fluxHigh)
            for (i in 0 until nFrames) O[i] = (0.5 * Oall[i] + 0.5 * Olow[i]).toFloat()
        }

        // ---- coarse tempo: autocorrelation + log-normal prior
        fun coarseTempo() {
            val maxLag = min(nFrames - 2, ceil(60 * fps / 50).toInt() * 2 + 4)
            val acf = DoubleArray(max(1, maxLag + 1))
            for (L in 1..maxLag) {
                var s = 0.0
                var n = 0
                while (n + L < nFrames) { s += O[n].toDouble() * O[n + L]; n++ }
                acf[L] = s / (nFrames - L)
            }
            var bestS = Double.NEGATIVE_INFINITY
            var b = 60.0
            while (b <= 200) {
                val L = 60 * fps / b
                if (!(2 * L >= maxLag)) {
                    val s = Js.interp(acf, L) + 0.4 * Js.interp(acf, 2 * L) + 0.2 * Js.interp(acf, L / 2)
                    val lw = Js.log2(b / 118) / 0.75
                    val w = Js.exp(-0.5 * (lw * lw))
                    val sc = s * w
                    if (sc > bestS) { bestS = sc; bestB = b }
                }
                b += 0.25
            }
        }

        // ---- fine tempo: DFT of onset envelope at beat frequency
        fun dftMag(f: Double): Double {
            val w = 2 * Math.PI * f
            val c = Js.cos(w)
            val sn = -Js.sin(w)
            var wr = Js.cos(w * 0)
            var wi = -Js.sin(w * 0)
            var ar = 0.0
            var ai = 0.0
            val o = O
            for (n in 0 until nFrames) {
                val v = o[n].toDouble()
                ar += v * wr; ai += v * wi
                val t = wr * c - wi * sn
                wi = wr * sn + wi * c
                wr = t
            }
            return Js.hypot(ar, ai)
        }

        fun tScore(b: Double): Double {
            val f = b / 60 / fps
            return dftMag(f) + 0.5 * dftMag(2 * f)
        }

        fun fineTempo() {
            var fb = bestB
            var fs = Double.NEGATIVE_INFINITY
            var b = bestB - 2.5
            while (b <= bestB + 2.5) { val s = tScore(b); if (s > fs) { fs = s; fb = b }; b += 0.02 }
            b = fb - 0.03
            while (b <= fb + 0.03) { val s = tScore(b); if (s > fs) { fs = s; fb = b }; b += 0.002 } // bound re-reads fb, as in JS
            // snap to common integer / .5 tempos when very close
            val rounded = Js.round(fb * 2) / 2
            if (abs(rounded - fb) < 0.04 && tScore(rounded) > fs * 0.995) fb = rounded
            bpm = fb
            P = 60 * fps / bpm // beat period in frames
        }

        // ---- global phase: exhaustive grid match, kick-weighted (kicks on the beat, hats off-beat)
        fun gridScore(ph: Double, sig: FloatArray): Double {
            var s = 0.0
            var c = 0
            val st = ph + ceil((0 - ph) / P) * P
            var t = max(ph, st)
            while (t < nFrames && t < nFrames - 1) { s += Js.interp(sig, t); c++; t += P }
            return if (c != 0) s / c else 0.0
        }

        fun globalPhase() {
            val OlowSm = Js.movingAvg(Olow, 3)
            val OallSm = Js.movingAvg(Oall, 3)
            for (i in 0 until nFrames) Ophase[i] = (OlowSm[i] + 0.45 * OallSm[i]).toFloat()
            var bestPs = Double.NEGATIVE_INFINITY
            var sumPs = 0.0
            var nPs = 0
            var ph = 0.0
            while (ph < P) {
                val s = gridScore(ph, Ophase)
                sumPs += s; nPs++
                if (s > bestPs) { bestPs = s; phi = ph }
                ph += 0.25
            }
            clarity = Js.clamp((bestPs - sumPs / nPs) / Js.or(bestPs, 1.0), 0.0, 1.0) // pulse salience
        }

        // ---- drift-aware beat tracking
        fun winScore(k: Int, d: Double, W: Int): Double {
            var s = 0.0
            for (j in -W..W) {
                val t = phi + (k + j) * P + d
                if (t >= 0 && t < nFrames - 1) s += Js.interp(Ophase, t)
            }
            return s
        }

        fun trackBeats() {
            // pass 1: per-beat best offset vs. the global grid (+-8 beat window) -> strength / validity
            nBeats = max(1, floor((nFrames - 1 - phi) / P).toInt() + 1)
            val offs = DoubleArray(nBeats)
            val strength = DoubleArray(nBeats)
            valid = IntArray(nBeats)
            val maxD = 0.18 * P
            for (k in 0 until nBeats) {
                var bd = 0.0
                var bs = Double.NEGATIVE_INFINITY
                var tot = 0.0
                var cnt = 0
                var d = -maxD
                while (d <= maxD) {
                    val sc = winScore(k, d, 8)
                    tot += sc; cnt++
                    if (sc > bs) { bs = sc; bd = d }
                    d += 0.5
                }
                offs[k] = bd
                strength[k] = if (bs > 0) (bs - tot / cnt) / bs else 0.0
            }
            val medStr = Js.median(strength)
            for (k in 0 until nBeats) valid[k] = if (strength[k] >= 0.5 * medStr) 1 else 0
            // pass 2: sequential tracking from the strongest beat outwards (follows drift / small tempo errors)
            var anchor = 0
            for (k in 0 until nBeats) if (strength[k] > strength[anchor]) anchor = k
            val track = DoubleArray(nBeats)
            track[anchor] = offs[anchor]
            val stepW = 0.07 * P
            fun follow(k: Int, prevD: Double, trend: Double): Double {
                if (valid[k] == 0) return prevD + trend
                var bd = prevD
                var bs = Double.NEGATIVE_INFINITY
                var d = prevD + trend - stepW
                while (d <= prevD + trend + stepW) {
                    val sc = winScore(k, d, 3)
                    if (sc > bs) { bs = sc; bd = d }
                    d += 0.25
                }
                return bd
            }
            fun trendOf(k: Int, dir: Int): Double {
                val k2 = k - 8 * dir
                if (k2 < 0 || k2 >= nBeats) return 0.0
                return (track[k] - track[k2]) / 8
            }
            for (k in anchor + 1 until nBeats) track[k] = follow(k, track[k - 1], if (valid[k] != 0) 0.0 else trendOf(k - 1, 1))
            for (k in anchor - 1 downTo 0) track[k] = follow(k, track[k + 1], if (valid[k] != 0) 0.0 else trendOf(k + 1, -1))
            // pass 3: regression re-fit of the global tempo through the tracked beats
            var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0; var sn = 0.0
            for (k in 0 until nBeats) {
                if (valid[k] == 0) continue
                val y = phi + k * P + track[k]
                sx += k; sy += y; sxx += (k * k).toDouble(); sxy += k * y; sn++
            }
            var P2 = P
            var phi2 = phi
            if (sn > 16) { P2 = (sn * sxy - sx * sy) / (sn * sxx - sx * sx); phi2 = (sy - P2 * sx) / sn }
            if (!(P2 > 0.9 * P && P2 < 1.1 * P)) { P2 = P; phi2 = phi }
            val resid = FloatArray(nBeats)
            for (k in 0 until nBeats) resid[k] = (phi + k * P + track[k] - (phi2 + k * P2)).toFloat()
            val sm = Js.movingAvg(Js.movingAvg(resid, 9), 9)
            spread = Js.percentile(sm, 0.95) - Js.percentile(sm, 0.05)
            quantized = spread < 2.0 // < ~23 ms wander -> machine-tight grid
            bpm = 60 * fps / P2
            val snapped = Js.round(bpm * 2) / 2
            if (quantized && abs(snapped - bpm) < 0.02) bpm = snapped
            beats = FloatArray(nBeats)
            if (quantized) {
                val Pq = 60 * fps / bpm
                for (k in 0 until nBeats) beats[k] = frameTime(phi2 + k * Pq + (P2 - Pq) * (nBeats / 2.0)).toFloat()
            } else {
                for (k in 0 until nBeats) beats[k] = frameTime(phi + k * P + track[k] - (resid[k].toDouble() - sm[k])).toFloat()
            }
            var validSum = 0
            for (v in valid) validSum += v
            validFrac = validSum.toDouble() / max(1, nBeats)
        }

        // ---- kick-attack refinement (~3 ms resolution): fold the low-band energy rise over all
        // beats and move the grid onto the peak
        fun kickRefine() {
            val hopR = 64
            val nR = len / hopR
            val rise = smoothLowRise(x, sr, hopR)
            val fpsR = sr.toDouble() / hopR
            val half = 0.09 // search +-90 ms around each grid beat
            val nbR = Js.roundI(half * fpsR)
            val fold = DoubleArray(2 * nbR + 1)
            for (k in 0 until nBeats) {
                if (valid[k] == 0) continue
                val c = beats[k] * fpsR
                for (d in -nbR..nbR) {
                    val i = Js.round(c + d)
                    if (i >= 0 && i < nR) fold[d + nbR] = fold[d + nbR] + rise[i.toInt()]
                }
            }
            var bi = nbR
            var bv = -1.0
            var tot = 0.0
            for (d in fold.indices) { tot += fold[d]; if (fold[d] > bv) { bv = fold[d]; bi = d } }
            val peakiness = if (tot > 0) bv / (tot / fold.size) else 0.0
            if (peakiness > 1.8) {
                // parabolic interpolation, then shift slightly earlier so playback starts on the attack
                var sub = 0.0
                if (bi > 0 && bi < fold.size - 1) {
                    val a1 = fold[bi - 1]; val a2 = fold[bi]; val a3 = fold[bi + 1]
                    val den = a1 - 2 * a2 + a3
                    if (den < 0) sub = 0.5 * (a1 - a3) / den
                }
                val shift = (bi + sub - nbR) / fpsR - 0.004
                for (k in 0 until nBeats) beats[k] = (beats[k] + shift).toFloat()
            }
        }

        // ---- chroma (N=4096, hop=2048)
        fun chromagram() {
            val binHz2 = sr.toDouble() / N2
            val k2lo = ceil(55 / binHz2).toInt()
            val k2hi = floor(4200 / binHz2).toInt()
            val pcA = IntArray(N2 / 2)
            val pcB = IntArray(N2 / 2)
            val wA = FloatArray(N2 / 2)
            for (k in k2lo..k2hi) {
                val midi = 69 + 12 * Js.log2((k * binHz2) / 440)
                val lo = floor(midi)
                val fr = midi - lo
                val loI = lo.toInt()
                pcA[k] = ((loI % 12) + 12) % 12
                pcB[k] = (((loI + 1) % 12) + 12) % 12
                wA[k] = (1 - fr).toFloat()
            }
            Par.chunks(nF2, 64) { a, b -> chromaRange(a, b, k2lo, k2hi, pcA, pcB, wA) }
        }

        fun chromaRange(fa: Int, fb: Int, k2lo: Int, k2hi: Int, pcA: IntArray, pcB: IntArray, wA: FloatArray) {
            val fft2 = Fft.of(N2)
            val win2 = Fft.hann(N2)
            val re2 = DoubleArray(N2)
            val im2 = DoubleArray(N2)
            for (f in fa until fb) {
                val off = f * H2
                for (i in 0 until N2) { re2[i] = (if (off + i < len) x[off + i].toDouble() else 0.0) * win2[i]; im2[i] = 0.0 }
                fft2.transform(re2, im2)
                var tot = 0.0
                for (k in k2lo..k2hi) {
                    val v = sqrt(re2[k] * re2[k] + im2[k] * im2[k])
                    val ia = f * 12 + pcA[k]
                    val ib = f * 12 + pcB[k]
                    chroma[ia] = (chroma[ia] + v * wA[k]).toFloat()
                    chroma[ib] = (chroma[ib] + v * (1 - wA[k].toDouble())).toFloat()
                    tot += v
                }
                chromaE[f] = tot.toFloat()
            }
        }

        fun chromaAt(t0s: Double, t1s: Double, out: FloatArray): FloatArray {
            out.fill(0f)
            val f0 = Js.clamp(floor((t0s * sr - N2 / 2) / H2), 0.0, (nF2 - 1).toDouble()).toInt()
            val f1 = Js.clamp(ceil((t1s * sr - N2 / 2) / H2), (f0 + 1).toDouble(), nF2.toDouble()).toInt()
            for (f in f0 until f1) for (c in 0 until 12) out[c] = out[c] + chroma[f * 12 + c]
            var n = 0.0
            for (c in 0 until 12) n += out[c].toDouble() * out[c]
            n = Js.or(sqrt(n), 1.0)
            for (c in 0 until 12) out[c] = (out[c] / n).toFloat()
            return out
        }

        // ---- key detection (Krumhansl-Kessler + Temperley blend, log-compressed energy-weighted chroma)
        fun keyDetect() {
            val keyCh = DoubleArray(12)
            val eThr = Js.percentile(chromaE, 0.3)
            for (f in 0 until nF2) {
                if (chromaE[f] < eThr) continue
                var mx = 0.0
                for (c in 0 until 12) mx = max(mx, chroma[f * 12 + c].toDouble())
                if (mx <= 0) continue
                for (c in 0 until 12) keyCh[c] += Js.log(1 + 10 * chroma[f * 12 + c].toDouble() / mx)
            }
            fun corr(prof: DoubleArray, tonic: Int): Double {
                val a = DoubleArray(12) { keyCh[(it + tonic) % 12] }
                val ma = Js.mean(a)
                val mb = Js.mean(prof)
                var s = 0.0; var sa = 0.0; var sb = 0.0
                for (i in 0 until 12) {
                    val da = a[i] - ma
                    val dbb = prof[i] - mb
                    s += da * dbb; sa += da * da; sb += dbb * dbb
                }
                return s / sqrt(Js.or(sa * sb, 1.0))
            }
            val keyScores0 = ArrayList<KS>()
            for (t in 0 until 12) {
                keyScores0.add(KS(t, "major", corr(K_MAJ, t) + corr(T_MAJ, t)))
                keyScores0.add(KS(t, "minor", corr(K_MIN, t) + corr(T_MIN, t)))
            }
            val keyScores = keyScores0.sortedWith { a, b -> jsCmp(b.s - a.s) }
            key = keyInfo(keyScores[0].pc, keyScores[0].mode, Js.clamp((keyScores[0].s - keyScores[1].s) * 4, 0.0, 1.0))
        }

        // ---- per-beat features & downbeat phase
        fun bt(k: Int): Double = if (k < nb2) beats[k].toDouble() else beats[nb2 - 1] + (k - nb2 + 1) * (60 / bpm)
        fun beatFrame(k: Int): Double = (bt(k) * sr - N1 / 2) / H
        fun peakNear(sig: FloatArray, fr: Double): Double {
            var m = 0.0
            val r = Js.round(fr)
            for (d in -2..2) {
                val i = r + d
                if (i >= 0 && i < sig.size) m = max(m, sig[i.toInt()].toDouble())
            }
            return m
        }
        fun rangeMean(cum: DoubleArray, f0d: Double, f1d: Double): Double {
            val f0 = Js.clamp(Js.round(f0d), 0.0, (nFrames - 1).toDouble()).toInt()
            val f1 = Js.clamp(Js.round(f1d), (f0 + 1).toDouble(), nFrames.toDouble()).toInt()
            return if (f1 > f0) (cum[f1] - cum[f0]) / (f1 - f0) else 0.0
        }

        fun beatFeatures() {
            nb2 = beats.size
            val frameEnergy = FloatArray(nFrames)
            for (i in 0 until nFrames) frameEnergy[i] = (eLow[i].toDouble() + eMid[i] + eHigh[i]).toFloat()
            for (i in 0 until nFrames) {
                cumE[i + 1] = cumE[i] + frameEnergy[i]; cumL[i + 1] = cumL[i] + eLow[i]
                cumHi[i + 1] = cumHi[i] + eHigh[i]; cumOn[i + 1] = cumOn[i] + Oall[i]
            }
            val beatChroma = ArrayList<FloatArray>(nb2)
            val beatE = FloatArray(nb2)
            val lowOn = FloatArray(nb2)
            val highOn = FloatArray(nb2)
            for (k in 0 until nb2) {
                beatChroma.add(chromaAt(bt(k), bt(k + 1), FloatArray(12)))
                beatE[k] = Js.db(rangeMean(cumE, beatFrame(k), beatFrame(k + 1))).toFloat()
                lowOn[k] = peakNear(Olow, beatFrame(k)).toFloat()
                highOn[k] = peakNear(Ohigh, beatFrame(k)).toFloat()
            }
            val chChange = FloatArray(nb2)
            val eRise = FloatArray(nb2)
            val tmpA = FloatArray(12)
            val tmpB = FloatArray(12)
            for (k in 2 until nb2 - 2) {
                tmpA.fill(0f); tmpB.fill(0f)
                for (c in 0 until 12) {
                    tmpA[c] = beatChroma[k - 2][c] + beatChroma[k - 1][c]
                    tmpB[c] = beatChroma[k][c] + beatChroma[k + 1][c]
                }
                chChange[k] = (1 - Js.cosSim(tmpA, tmpB)).toFloat()
                eRise[k] = max(0.0, (beatE[k].toDouble() + beatE[k + 1]) / 2 - (beatE[k - 2].toDouble() + beatE[k - 1]) / 2).toFloat()
            }
            val zc = Js.zscore(Js.toDoubles(chChange))
            val zl = Js.zscore(Js.toDoubles(lowOn))
            val zr = Js.zscore(Js.toDoubles(eRise))
            val zh = Js.zscore(Js.toDoubles(highOn))
            val dbScore = DoubleArray(4)
            val dbCnt = IntArray(4)
            for (k in 2 until nb2 - 2) {
                val p = k % 4
                dbScore[p] = dbScore[p] + (zc[k] + 0.35 * zl[k] + 0.6 * zr[k] + 0.35 * zh[k])
                dbCnt[p]++
            }
            for (p in 0 until 4) dbScore[p] = dbScore[p] / max(1, dbCnt[p])
            // section-change vote: big energy/harmony changes almost always land on a downbeat
            val chg0 = ArrayList<Chg>()
            for (k in 4 until nb2 - 4) {
                var a = 0.0
                var b = 0.0
                for (j in 1..4) { a += beatE[k - j]; b += beatE[k + j - 1] }
                chg0.add(Chg(k, abs(b - a) / 4 + 2 * chChange[k].toDouble()))
            }
            val chg = chg0.sortedWith { a, b -> jsCmp(b.v - a.v) }
            val votes = DoubleArray(4)
            val topN = max(6, Js.roundI(nb2 / 40.0))
            var tv = 0.0
            for (i in 0 until min(topN, chg.size)) { votes[chg[i].k % 4] = votes[chg[i].k % 4] + chg[i].v; tv += chg[i].v }
            for (p in 0 until 4) dbScore[p] = dbScore[p] + 1.2 * (if (tv != 0.0 && !tv.isNaN()) votes[p] / tv else 0.0)
            dPhase = 0
            for (p in 1 until 4) if (dbScore[p] > dbScore[dPhase]) dPhase = p
            val sortedDb = dbScore.sortedDescending()
            downbeatConf = Js.clamp((sortedDb[0] - sortedDb[1]) * 3, 0.0, 1.0)
        }

        // ---- bars
        fun barBeat(b: Int) = dPhase + 4 * b

        fun bars() {
            nBars = max(1, Math.floorDiv(nb2 - dPhase, 4))
            barTimes = FloatArray(nBars + 1)
            for (b in 0..nBars) barTimes[b] = bt(barBeat(b)).toFloat()
            val barRms = FloatArray(nBars)
            val barLow = FloatArray(nBars)
            barHigh = FloatArray(nBars)
            barOn = FloatArray(nBars)
            barChroma = ArrayList(nBars)
            for (b in 0 until nBars) {
                val f0 = beatFrame(barBeat(b))
                val f1 = beatFrame(barBeat(b + 1))
                barRms[b] = Js.db(rangeMean(cumE, f0, f1)).toFloat()
                barLow[b] = Js.db(rangeMean(cumL, f0, f1)).toFloat()
                barHigh[b] = Js.db(rangeMean(cumHi, f0, f1)).toFloat()
                barOn[b] = rangeMean(cumOn, f0, f1).toFloat()
                barChroma.add(chromaAt(barTimes[b].toDouble(), barTimes[b + 1].toDouble(), FloatArray(12)))
            }
            refRms = Js.percentile(barRms, 0.9)
            val refLow = Js.percentile(barLow, 0.9)
            relRms = FloatArray(nBars) { max(-40.0, barRms[it] - refRms).toFloat() }
            relLow = FloatArray(nBars) { max(-40.0, barLow[it] - refLow).toFloat() }
            for (b in 0 until nBars) barHigh[b] = max(refRms - 45, barHigh[b].toDouble()).toFloat()
            firstMusicBar = 0
            while (firstMusicBar < nBars - 1 && relRms[firstMusicBar] < -22) firstMusicBar++
            lastMusicBar = nBars - 1
            while (lastMusicBar > firstMusicBar && relRms[lastMusicBar] < -16) lastMusicBar--
            intense = IntArray(nBars)
            for (b in 0 until nBars) {
                // 2-bar window: many songs alternate a full bar with a lighter one
                val b2 = if (b % 2 == 0) min(nBars - 1, b + 1) else b - 1
                val r = max(relRms[b], relRms[b2])
                val l = max(relLow[b], relLow[b2])
                intense[b] = if (r > -4 && l > -7 && relRms[b] > -12) 1 else 0
            }
        }

        // ---- novelty between bars (energy + timbre + harmony), section boundaries
        fun novelty() {
            val onRef = Js.or(Js.percentile(barOn, 0.9), 1.0)
            val feat = Array(nBars) { b ->
                val v = DoubleArray(16)
                v[0] = max(-20.0, relRms[b].toDouble()) / 4
                v[1] = max(-20.0, relLow[b].toDouble()) / 5
                v[2] = max(-25.0, barHigh[b] - refRms) / 6
                v[3] = barOn[b] / onRef
                for (c in 0 until 12) v[4 + c] = barChroma[b][c] * 1.6
                v
            }
            nov = FloatArray(nBars + 1)
            val W = 4
            for (b in 1 until nBars) {
                val a0 = max(0, b - W)
                val a1 = b
                val c0 = b
                val c1 = min(nBars, b + W)
                var d = 0.0
                for (j in 0 until 16) {
                    var ma = 0.0
                    var mc = 0.0
                    for (i in a0 until a1) ma += feat[i][j]
                    for (i in c0 until c1) mc += feat[i][j]
                    ma /= (a1 - a0); mc /= (c1 - c0)
                    d += (ma - mc) * (ma - mc)
                }
                nov[b] = sqrt(d).toFloat()
            }
            // phrase grid offset (8-bar phrases)
            novZ = Js.zscore(Js.toDoubles(nov))
            var poBest = Double.NEGATIVE_INFINITY
            for (q in 0 until 8) {
                var s = 0.0
                var c = 0
                var b = q
                while (b < nBars) { if (b >= 2) { s += novZ[b]; c++ }; b += 8 }
                var s2 = 0.0
                var c2 = 0
                b = q % 4
                while (b < nBars) { if (b >= 2) { s2 += novZ[b]; c2++ }; b += 4 }
                var sc = (if (c != 0) s / c else 0.0) + 0.5 * (if (c2 != 0) s2 / c2 else 0.0)
                if (q == firstMusicBar % 8) sc += 0.25
                if (sc > poBest) { poBest = sc; phraseOffset = q }
            }
            // boundaries: novelty peaks, snapped to the 4-bar grid when close
            val thr = Js.mean(nov) + 0.4 * Js.std(nov)
            val bounds0 = ArrayList<Int>()
            for (b in 2 until nBars - 1) {
                if (nov[b] >= thr && nov[b] >= nov[b - 1] && nov[b] >= nov[b + 1]) {
                    var bb = b
                    val g = (b - phraseOffset) % 4
                    val gm = ((g % 4) + 4) % 4
                    if (gm == 1 && nov[b - 1] > 0.6 * nov[b]) bb = b - 1
                    else if (gm == 3 && nov[b + 1] > 0.6 * nov[b]) bb = b + 1
                    bounds0.add(bb)
                }
            }
            // always include phrase-grid lines with decent novelty, music start, and end
            var b = phraseOffset
            while (b < nBars) { if (b > 1 && novZ[b] > -0.2) bounds0.add(b); b += 8 }
            bounds0.add(firstMusicBar); bounds0.add(lastMusicBar + 1)
            val bounds = LinkedHashSet(bounds0.filter { it >= firstMusicBar && it <= lastMusicBar + 1 }).sorted()
            merged = ArrayList()
            for (bb in bounds) {
                if (merged.isNotEmpty() && bb - merged[merged.size - 1] < 4) {
                    val last = merged[merged.size - 1]
                    if (nov[bb] > nov[last] && last != firstMusicBar) merged[merged.size - 1] = bb
                    continue
                }
                merged.add(bb)
            }
            if (merged[merged.size - 1] != lastMusicBar + 1) merged.add(lastMusicBar + 1)
        }

        // ---- repetition (chorus) detection via bar-level chroma self-similarity, sections, hook
        fun sectionsAndHook() {
            val rep = FloatArray(nBars)
            for (b in firstMusicBar until nBars - 3) {
                var best = 0.0
                for (o in firstMusicBar until nBars - 3) {
                    if (abs(o - b) < 8) continue
                    var s = 0.0
                    for (j in 0 until 4) s += Js.cosSim(barChroma[b + j], barChroma[o + j])
                    s /= 4
                    // energy should match too
                    s -= abs(relRms[b].toDouble() - relRms[o]) * 0.02
                    if (s > best) best = s
                }
                rep[b] = best.toFloat()
            }
            for (i in 0 until merged.size - 1) {
                val s = merged[i]
                val e = merged[i + 1]
                if (e <= s) continue
                val energy = Js.mean(relRms, s, e)
                val low = Js.mean(relLow, s, e)
                val r = Js.mean(rep, s, max(s + 1, min(e, nBars - 3)))
                var inten = 0.0
                for (b in s until e) inten += intense[b]
                inten /= (e - s)
                sections.add(Sec(s, e, energy, low, r, inten))
            }
            val eZ = Js.zscore(DoubleArray(sections.size) { sections[it].energy })
            val rZ = Js.zscore(DoubleArray(sections.size) { sections[it].rep })
            val lZ = Js.zscore(DoubleArray(sections.size) { sections[it].low })
            sections.forEachIndexed { i, s ->
                s.hook = Js.or(eZ[i], 0.0) + 0.9 * Js.or(rZ[i], 0.0) + 0.4 * Js.or(lZ[i], 0.0) + (if (s.end - s.start >= 8) 0.3 else 0.0)
            }
            val early = sections.filter {
                it.start < firstMusicBar + 0.7 * (lastMusicBar - firstMusicBar) && it.end - it.start >= 4 &&
                    it.start - firstMusicBar >= 4 && lastMusicBar - it.start >= 24
            }
            var maxEarly = Double.NEGATIVE_INFINITY
            for (s in early) if (s.hook > maxEarly) maxEarly = s.hook
            val hookSec: Sec? = early.firstOrNull { it.hook >= maxEarly - 0.45 }
                ?: if (sections.isEmpty()) null else sections.fold(sections[0]) { a, s -> if (s.hook > a.hook) s else a }
            hookBar = hookSec?.start ?: firstMusicBar
            // first "main" (intense) section, for full-length mixing
            val mainSec = sections.firstOrNull { it.intense > 0.5 && it.start - firstMusicBar >= 0 } ?: hookSec
            entryBar = mainSec?.start ?: firstMusicBar
            outroBar = lastMusicBar + 1
            for (i in sections.indices.reversed()) { if (sections[i].intense > 0.5) { outroBar = sections[i].end; break } }
            for (s in sections) {
                s.label = when {
                    s === hookSec -> "hook"
                    s.start == firstMusicBar && s.intense < 0.5 -> "intro"
                    s.start >= outroBar -> "outro"
                    s.intense > 0.6 -> if (s.rep > 0.9) "chorus" else "drive"
                    s.energy < -8 -> "break"
                    else -> "verse"
                }
            }
        }

        // ---- loudness (BS.1770-style gated, mono approx +3 dB)
        fun lufsOf(arr: DoubleArray) = -0.691 + 10 * Js.log10(Js.mean(arr) + 1e-12) + 3.01
        fun blockLufs(ms: Double) = -0.691 + 10 * Js.log10(ms + 1e-12) + 3.01

        fun sumSqEven(a: FloatArray, s0: Int, s1: Int): Double {
            var m = 0.0
            var i = s0
            while (i < s1) { val v = a[i].toDouble(); m += v * v; i += 2 }
            return m
        }

        fun loudness() {
            val blk = Js.roundI(0.4 * sr)
            val hopB = Js.roundI(0.1 * sr)
            val nBlk = if (kw.size >= blk) (kw.size - blk) / hopB + 1 else 0
            val blocks = DoubleArray(nBlk) { sumSqEven(kw, it * hopB, it * hopB + blk) / (blk / 2.0) }
            var gated = blocks.filter { blockLufs(it) > -70 }.toDoubleArray()
            val rel = lufsOf(gated) - 10
            gated = gated.filter { blockLufs(it) > rel }.toDoubleArray()
            lufs = if (gated.isNotEmpty()) lufsOf(gated) else -30.0
            // loudness of the parts a DJ actually plays (choruses / drops)
            val barMs = DoubleArray(nBars)
            for (b in 0 until nBars) {
                val s0 = max(0.0, floor(barTimes[b] * sr.toDouble())).toInt()
                val s1 = min(kw.size.toDouble(), floor(barTimes[b + 1] * sr.toDouble())).toInt()
                val m = sumSqEven(kw, s0, s1)
                barMs[b] = if (s1 > s0) m / ((s1 - s0) / 2.0) else 0.0
            }
            val main = ArrayList<Double>()
            for (b in 0 until nBars) if (intense[b] != 0) main.add(barMs[b])
            var mainBars = main.toDoubleArray()
            if (mainBars.size < 8) mainBars = barMs.sortedDescending().take(max(1, Js.roundI(nBars * 0.4))).toDoubleArray()
            lufsMain = if (mainBars.isNotEmpty()) lufsOf(mainBars) else lufs
            barLufs = FloatArray(nBars) { (Js.round(max(-60.0, lufsOf(doubleArrayOf(barMs[it]))) * 10) / 10).toFloat() }
            var pk = 0.0
            for (v in x) { val a = abs(v.toDouble()); if (a > pk) pk = a }
            peak = pk
        }

        // ---- waveform (3-band, per analysis frame)
        fun waveform() {
            wave = ByteArray(nFrames * 3)
            val wl = FloatArray(nFrames) { sqrt(eLow[it].toDouble()).toFloat() }
            val wm = FloatArray(nFrames) { sqrt(eMid[it].toDouble()).toFloat() }
            val wh = FloatArray(nFrames) { sqrt(eHigh[it].toDouble()).toFloat() }
            val nl = Js.or(Js.percentile(wl, 0.99), 1.0)
            val nm = Js.or(Js.percentile(wm, 0.99), 1.0)
            val nh = Js.or(Js.percentile(wh, 0.99), 1.0)
            val ref = max(nl, max(nm, nh))
            for (i in 0 until nFrames) {
                wave[i * 3] = Js.clamp(Js.round(255 * Js.pow(wl[i] / ref, 0.8)), 0.0, 255.0).toInt().toByte()
                wave[i * 3 + 1] = Js.clamp(Js.round(255 * Js.pow(wm[i] / ref, 0.8) * 1.1), 0.0, 255.0).toInt().toByte()
                wave[i * 3 + 2] = Js.clamp(Js.round(255 * Js.pow(wh[i] / ref, 0.8) * 1.4), 0.0, 255.0).toInt().toByte()
            }
        }

        fun build(): Analysis {
            // ---- overall energy score (for set ordering)
            val intenseFrac = Js.mean(intense)
            val density = Js.clamp(Js.mean(barOn) / 1.2, 0.0, 1.0)
            val bright = Js.clamp((Js.percentile(barHigh, 0.7) - refRms + 30) / 25, 0.0, 1.0)
            val energy = Js.clamp(0.3 * Js.clamp((bpm - 75) / 70, 0.0, 1.0) + 0.25 * density + 0.25 * intenseFrac + 0.2 * bright, 0.0, 1.0)
            val beatConf = Js.clamp((clarity - 0.35) / 0.35, 0.0, 1.0) * (0.5 + 0.5 * validFrac) * (if (quantized) 1.0 else 0.85)
            return Analysis(
                version = Analysis.ANALYSIS_VERSION,
                duration = duration,
                sr = sr,
                bpm = bpm,
                beats = DoubleArray(nBeats) { Js.round(beats[it] * 10000.0) / 10000 },
                downbeatPhase = dPhase,
                nBars = nBars,
                barTimes = DoubleArray(nBars + 1) { Js.round(barTimes[it] * 10000.0) / 10000 },
                phraseOffset = phraseOffset,
                barEnergy = FloatArray(nBars) { (Js.round(relRms[it] * 10.0) / 10).toFloat() },
                barLow = FloatArray(nBars) { (Js.round(relLow[it] * 10.0) / 10).toFloat() },
                intense = intense,
                sections = sections.map {
                    Section(
                        start = it.start, end = it.end, label = it.label,
                        energy = Js.toFixed(it.energy, 1), intense = Js.toFixed(it.intense, 2),
                        rep = Js.toFixed(it.rep, 2), hook = Js.toFixed(it.hook, 2),
                    )
                },
                hookBar = hookBar,
                entryBar = entryBar,
                outroBar = outroBar,
                firstMusicBar = firstMusicBar,
                lastMusicBar = lastMusicBar,
                key = key,
                lufs = lufs,
                lufsMain = lufsMain,
                peak = peak,
                barLufs = barLufs,
                gainDb = Js.clamp(-13 - lufsMain, -12.0, 9.0),
                energy = energy,
                conf = Conf(
                    beat = Js.toFixed(beatConf, 3),
                    clarity = Js.toFixed(clarity, 4),
                    downbeat = Js.toFixed(downbeatConf, 2),
                    validFrac = Js.toFixed(validFrac, 2),
                    quantized = quantized,
                    spreadMs = Js.roundI(spread / fps * 1000),
                ),
                wave = wave,
                waveFps = fps,
                ms = System.currentTimeMillis() - t0,
            )
        }
    }

    companion object {
        /** Debug: when non-null, per-stage nanoseconds are accumulated here. */
        @JvmStatic
        @Volatile
        internal var profile: MutableMap<String, Long>? = null
        private val K_MAJ = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
        private val K_MIN = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
        private val T_MAJ = doubleArrayOf(5.0, 2.0, 3.5, 2.0, 4.5, 4.0, 2.0, 4.5, 2.0, 3.5, 1.5, 4.0)
        private val T_MIN = doubleArrayOf(5.0, 2.0, 3.5, 4.5, 2.0, 4.0, 2.0, 4.5, 3.5, 2.0, 1.5, 4.0)
        private val NOTE = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")

        /** JS sort comparator result -> Comparator int (stable sort, NaN treated as equal like V8). */
        private fun jsCmp(d: Double): Int = if (d > 0) 1 else if (d < 0) -1 else 0

        /** `keyInfo(pc, mode)` + conf: name, Camelot code. */
        fun keyInfo(pc: Int, mode: String, conf: Double): KeyInfo {
            val majPc = if (mode == "major") pc else (pc + 3) % 12
            val num = (((majPc * 7) % 12) + 7) % 12 + 1
            val letter = if (mode == "major") "B" else "A"
            return KeyInfo(pc = pc, mode = mode, name = NOTE[pc] + (if (mode == "minor") "m" else ""), camelot = "$num$letter", num = num, letter = letter, conf = conf)
        }

        /** smooth low-band (<150 Hz) amplitude envelope -> attack strength per hop */
        internal fun smoothLowRise(x: FloatArray, sr: Int, hop: Int): FloatArray {
            val n = x.size / hop
            val env = FloatArray(n)
            val rise = FloatArray(n)
            val al = Js.exp(-2 * Math.PI * 150 / sr)
            val aS = Js.exp(-1 / (0.004 * sr))
            var l1 = 0.0
            var l2 = 0.0
            var p = 0.0
            for (i in 0 until n) {
                for (j in 0 until hop) {
                    l1 = al * l1 + (1 - al) * x[i * hop + j]
                    l2 = al * l2 + (1 - al) * l1
                    p = aS * p + (1 - aS) * l2 * l2
                }
                env[i] = sqrt(p).toFloat()
            }
            for (i in 3 until n) rise[i] = max(0.0, env[i].toDouble() - env[i - 3]).toFloat()
            return rise
        }
    }
}
