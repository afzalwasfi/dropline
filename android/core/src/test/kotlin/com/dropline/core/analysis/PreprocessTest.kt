package com.dropline.core.analysis

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Preprocess (web/analysis.js) vs the JS analyser input.
 *
 * Note: the fixtures' sources are 48 kHz opus. The browser made mono22k by resampling 48k -> 22.05k
 * directly; stereo44k is itself a browser 48k -> 44.1k conversion. So here we resample from 44.1 kHz
 * with the same (Blink) algorithm: not bit-exact (~-54 dB residual) — feeding the native 48 kHz
 * decode, as the app does, reproduces the browser exactly.
 */
class PreprocessTest {

    @Test
    fun kWeightingMatchesWebAudio() {
        for (name in Fixtures.NAMES) {
            val mono = Fixtures.f32("$name.mono22k.f32")
            val kwJs = Fixtures.f32("$name.kw22k.f32")
            val kw = Preprocess.kWeight(mono)
            val c = Fixtures.compare(kwJs, kw)
            println("[%s] K-weighting vs JS kw22k: corr %.9f, residual %.1f dB".format(name, c.corr, c.residDb))
            assertTrue(c.residDb < -80, "[$name] K-weighting residual ${c.residDb} dB")
        }
    }

    @TestFactory
    fun preprocessStereo44k(): List<DynamicTest> = Fixtures.STEREO.map { name ->
        DynamicTest.dynamicTest(name) {
            val (l, r) = Fixtures.stereo(name)
            val monoJs = Fixtures.f32("$name.mono22k.f32")
            val kwJs = Fixtures.f32("$name.kw22k.f32")
            Preprocess.prepare(l, r, 44100) // warm-up
            val t0 = System.nanoTime()
            val (mono, kw) = Preprocess.prepare(l, r, 44100)
            val ms = (System.nanoTime() - t0) / 1e6
            val cm = Fixtures.compare(monoJs, mono)
            val ck = Fixtures.compare(kwJs, kw)
            println("[%s] Preprocess 44.1k stereo (%.1f s) in %.0f ms: length %d vs JS %d".format(name, l.size / 44100.0, ms, mono.size, monoJs.size))
            println("[%s]   mono22k: corr %.7f residual %.1f dB | kw22k: corr %.7f residual %.1f dB".format(name, cm.corr, cm.residDb, ck.corr, ck.residDb))
            assertEquals(monoJs.size, mono.size, "length")
            assertTrue(cm.corr > 0.999 && ck.corr > 0.999, "correlation")
            assertTrue(cm.residDb < -45 && ck.residDb < -45, "residual")

            val a = DropLineAnalyzer().analyze(mono, kw, 22050)
            val js = Fixtures.json(name)
            val fails = AnalyzerParityTest.compareToJs("$name (Kotlin-preprocessed)", a, js, onlyCore = true)
            assertTrue(fails.isEmpty(), "[$name] analysis of Kotlin-preprocessed audio differs: $fails")
        }
    }

    @Test
    fun shortInputIsPaddedToOneSecond() {
        val l = FloatArray(4800) { (Math.sin(it * 0.05) * 0.5).toFloat() }
        val (m, k) = Preprocess.prepare(l, l, 48000)
        assertEquals(22050, m.size)
        assertEquals(22050, k.size)
        val a = DropLineAnalyzer().analyze(m, k, 22050) // must not throw on tiny / silent input
        assertTrue(a.nBars >= 1)
        val z = FloatArray(22050)
        DropLineAnalyzer().analyze(z, z, 22050)
    }
}
