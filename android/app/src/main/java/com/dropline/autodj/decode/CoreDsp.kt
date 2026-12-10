package com.dropline.autodj.decode

import com.dropline.core.analysis.Preprocess
import com.dropline.core.analysis.Resampler

/**
 * SEAM to the analyser agent's DSP in :core (com.dropline.core.analysis.Resampler / Preprocess).
 * Everything in the app goes through here, so switching implementations is a one-file change.
 */
object CoreDsp {
    const val ANALYSIS_RATE = Preprocess.SR

    /** Whole-array resample of one channel (high quality, zero-phase: safe to use chunk-wise, see [ChunkedResampler]). */
    fun resample(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray = Resampler.resample(input, srcRate, dstRate)

    /**
     * Analyser input from an already down-mixed mono signal at the file's NATIVE decode rate —
     * exactly what web/analysis.js produces (Blink resampler -> 22050 Hz, K-weighted copy).
     */
    fun prepareAnalysis(monoNative: FloatArray, srcRate: Int): Pair<FloatArray, FloatArray> = Preprocess.prepareMono(monoNative, srcRate)
}
