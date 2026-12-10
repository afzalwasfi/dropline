package com.dropline.core.analysis

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assumptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt

/** JS reference fixtures (android/core/fixtures, exported by web/fixturetest.html). */
internal object Fixtures {
    val NAMES = listOf("levels", "summer", "animals", "genda", "lover")
    val STEREO = listOf("levels", "summer", "animals")

    val dir: File? by lazy {
        System.getProperty("dropline.fixtures")?.let { File(it) }?.takeIf { it.isDirectory }
    }

    fun file(name: String): File {
        val d = dir
        Assumptions.assumeTrue(d != null, "fixtures dir not configured (dropline.fixtures)")
        val f = File(d, name)
        Assumptions.assumeTrue(f.isFile, "missing fixture $f")
        return f
    }

    fun f32(name: String): FloatArray {
        val bytes = file(name).readBytes()
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out
    }

    fun json(name: String): JsonObject = Json.parseToJsonElement(file("$name.analysis.json").readText()).jsonObject

    /** De-interleave L/R. */
    fun stereo(name: String): Pair<FloatArray, FloatArray> {
        val s = f32("$name.stereo44k.f32")
        val n = s.size / 2
        return Pair(FloatArray(n) { s[2 * it] }, FloatArray(n) { s[2 * it + 1] })
    }

    class Cmp(val corr: Double, val residDb: Double)

    /** Correlation and residual energy (dB relative to [ref]) over the common length. */
    fun compare(ref: FloatArray, y: FloatArray): Cmp {
        val n = minOf(ref.size, y.size)
        var sr = 0.0; var sy = 0.0
        for (i in 0 until n) { sr += ref[i]; sy += y[i] }
        val mr = sr / n; val my = sy / n
        var cov = 0.0; var vr = 0.0; var vy = 0.0; var e = 0.0; var er = 0.0
        for (i in 0 until n) {
            val a = ref[i] - mr; val b = y[i] - my
            cov += a * b; vr += a * a; vy += b * b
            val d = ref[i].toDouble() - y[i]
            e += d * d; er += ref[i].toDouble() * ref[i]
        }
        return Cmp(cov / sqrt(vr * vy), 10 * log10(e / er))
    }
}
