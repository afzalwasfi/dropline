package com.dropline.autodj.party

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PcmFeederTest {
    private fun stereo(frames: Int, f: (Int) -> Pair<Float, Float>) = FloatArray(frames * 2).also { a ->
        for (i in 0 until frames) { val (l, r) = f(i); a[i * 2] = l; a[i * 2 + 1] = r }
    }

    @Test fun ringWrapsAroundAndDropsWhenFull() {
        val ring = PcmRing(100)
        val out = FloatArray(200)
        repeat(5) { round ->
            ring.write(stereo(70) { i -> (round * 1000 + i).toFloat() to -(round * 1000 + i).toFloat() }, 70)
            assertEquals(70, ring.read(out, 0, 100))
            assertEquals((round * 1000 + 69).toFloat(), out[69 * 2])
            assertEquals(-(round * 1000 + 69).toFloat(), out[69 * 2 + 1])
        }
        ring.write(stereo(150) { 0f to 0f }, 150)
        assertEquals(100, ring.available())
        assertEquals(50L, ring.overruns)
    }

    @Test fun passthroughAfterPrebufferWithInt16Conversion() {
        val ring = PcmRing(48000).apply { sourceRate = 48000 }
        val feeder = PcmFeeder(ring, targetMs = 20, maxMs = 200)
        val out = ShortArray(480 * 2)
        feeder.fill(out, 480, 2, 48000)                          // nothing buffered: silence, still prebuffering
        assertTrue(out.all { it.toInt() == 0 })
        ring.write(stereo(2000) { i -> (if (i % 2 == 0) 0.5f else -0.5f) to 2f }, 2000)
        feeder.fill(out, 480, 2, 48000)
        assertEquals(16383, out[0].toInt()); assertEquals(32767, out[1].toInt())   // clipped right channel
        assertEquals(-16383, out[2].toInt())
        assertEquals(2000 - 480, ring.available())
    }

    @Test fun trimsLatencyAfterAStall() {
        val ring = PcmRing(96000).apply { sourceRate = 48000 }
        val feeder = PcmFeeder(ring, targetMs = 60, maxMs = 250)
        ring.write(stereo(48000) { 0.1f to 0.1f }, 48000)          // 1 s queued
        feeder.fill(ShortArray(960), 480, 2, 48000)
        assertEquals(48000 * 60 / 1000 - 480, ring.available())
    }

    @Test fun underrunGivesSilenceThenPrebuffers() {
        val ring = PcmRing(48000).apply { sourceRate = 48000 }
        val feeder = PcmFeeder(ring, targetMs = 10, maxMs = 200)
        ring.write(stereo(600) { 0.25f to 0.25f }, 600)
        val out = ShortArray(960)
        feeder.fill(out, 480, 2, 48000)
        feeder.fill(out, 480, 2, 48000)                          // only 120 left
        assertTrue(out[2 * 119] != 0.toShort() && out[2 * 120] == 0.toShort())
        assertEquals(1L, feeder.underruns)
        ring.write(stereo(100) { 0.25f to 0.25f }, 100)          // below target: still silent
        feeder.fill(out, 480, 2, 48000)
        assertTrue(out.all { it.toInt() == 0 })
    }

    @Test fun resamples44100To48000AndDownmixes() {
        val ring = PcmRing(200_000).apply { sourceRate = 44100 }
        val feeder = PcmFeeder(ring, targetMs = 20, maxMs = 2000)
        val hz = 1000.0
        ring.write(stereo(88200) { i -> val v = sin(2 * PI * hz * i / 44100).toFloat() * 0.5f; v to v }, 88200)
        val total = ShortArray(48000)
        val chunk = ShortArray(480)
        for (k in 0 until 100) { feeder.fill(chunk, 480, 1, 48000); System.arraycopy(chunk, 0, total, k * 480, 480) }
        var crossings = 0
        for (i in 1 until total.size) if ((total[i - 1] < 0) != (total[i] < 0)) crossings++
        assertTrue("crossings=$crossings", abs(crossings - 2000) <= 4)   // 1 kHz for 1 s at the new rate
        assertTrue(total.maxOf { it.toInt() } in 15500..16400)
        assertEquals(88200 - 44100, ring.available(), 2)
    }

    private fun assertEquals(expected: Int, actual: Int, tol: Int) = assertTrue("expected $expected±$tol, was $actual", abs(expected - actual) <= tol)
}
