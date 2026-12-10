package com.dropline.autodj.decode

import android.content.Context
import com.dropline.core.analysis.DropLineAnalyzer
import com.dropline.core.engine.TrackAnalyzer
import com.dropline.core.model.Analysis
import com.dropline.core.model.Pcm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Decoded, down-mixed mono at the file's native rate (analyser pre-input). */
class MonoAudio(val samples: FloatArray, val sampleRate: Int)

/**
 * Decoding for the two consumers:
 *  - [decodePcm]: the engine (stereo, engine sample rate, 16-bit; streamed through
 *    [ChunkedResampler], so peak memory is ~1x the result instead of several float copies)
 *  - [analyze]: the analyser (mono at native rate -> Preprocess (22050 Hz + K-weighting, same as
 *    the web app) -> DropLineAnalyzer; one analysis at a time like web/analysis.js)
 */
class TrackDecoder(context: Context, private val analyzer: TrackAnalyzer = DropLineAnalyzer()) {
    companion object { const val MAX_SECONDS = 20 * 60 }
    private val decoder = AudioDecoder(context.applicationContext)
    private val analysisLock = Mutex()

    suspend fun decodePcm(source: AudioSource, dstRate: Int): Pcm = withContext(Dispatchers.Default) {
        val job = coroutineContext.job
        var builder: StereoShortBuilder? = null
        var rs: ChunkedResampler? = null
        decoder.decode(source, { !job.isActive }, object : StereoSink {
            override fun onFormat(sampleRate: Int, durationUs: Long) {
                val estFrames = if (durationUs > 0) (durationUs / 1e6 * dstRate).toInt() + dstRate / 2 else dstRate * 240
                val b = StereoShortBuilder(estFrames)
                builder = b
                rs = ChunkedResampler(2, sampleRate, dstRate) { out, from, count -> b.append(out[0], out[1], from, count) }
            }
            override fun onStereo(buf: FloatArray, frames: Int) { rs!!.push(buf, frames) }
        })
        ensureActive()
        rs!!.finish()
        Pcm(dstRate, builder!!.build())
    }

    /** Decode and down-mix to mono (Web Audio "speakers": 0.5 * (L + R)) at the native rate. */
    suspend fun decodeMono(source: AudioSource): MonoAudio = withContext(Dispatchers.Default) {
        val job = coroutineContext.job
        var builder: FloatBuilder? = null
        var rate = 0
        var mono = FloatArray(4096)
        decoder.decode(source, { !job.isActive }, object : StereoSink {
            override fun onFormat(sampleRate: Int, durationUs: Long) {
                // like the YouTube side's 20-minute rule: DJ mixes / audiobooks would need ~700 MB here
                if (durationUs > MAX_SECONDS * 1_000_000L) throw DecodeException("longer than 20 minutes — too long to mix", permanent = true)
                rate = sampleRate
                builder = FloatBuilder(if (durationUs > 0) (durationUs / 1e6 * sampleRate).toInt() + sampleRate / 2 else sampleRate * 240)
            }
            override fun onStereo(buf: FloatArray, frames: Int) {
                if (mono.size < frames) mono = FloatArray(frames)
                for (i in 0 until frames) mono[i] = 0.5f * buf[2 * i] + 0.5f * buf[2 * i + 1]
                builder!!.append(mono, 0, frames)
            }
        })
        ensureActive()
        MonoAudio(builder!!.build(), rate)
    }

    /**
     * Decode + analyse, strictly one at a time (web/analysis.js chains decode + analysis), so two
     * native-rate float copies never coexist. [onAnalyzing] is called when the analysis starts.
     */
    suspend fun analyze(source: AudioSource, onAnalyzing: () -> Unit = {}): Analysis {
        return analysisLock.withLock {
            var mono: MonoAudio? = decodeMono(source)
            onAnalyzing()
            // the native-rate copy becomes garbage as soon as prep() returns, before the analyser allocates
            fun prep(): Pair<FloatArray, FloatArray> { val m = mono!!; mono = null; return CoreDsp.prepareAnalysis(m.samples, m.sampleRate) }
            withContext(Dispatchers.Default) {
                val (x, kw) = prep()
                analyzer.analyze(x, kw, CoreDsp.ANALYSIS_RATE)
            }
        }
    }
}
