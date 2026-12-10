package com.dropline.core.analysis

import com.dropline.core.model.Analysis
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.math.abs
import kotlin.test.assertTrue

/**
 * Parity of the Kotlin analyser with the JS reference (web/analyzer-worker.js) on the exact JS input.
 */
class AnalyzerParityTest {

    @TestFactory
    fun parity(): List<DynamicTest> = Fixtures.NAMES.map { name -> DynamicTest.dynamicTest(name) { checkTrack(name) } }

    private fun checkTrack(name: String) {
        val mono = Fixtures.f32("$name.mono22k.f32")
        val kw = Fixtures.f32("$name.kw22k.f32")
        val js = Fixtures.json(name)
        val analyzer = DropLineAnalyzer()
        val t0 = System.nanoTime()
        val a = analyzer.analyze(mono, kw, 22050)
        val firstMs = (System.nanoTime() - t0) / 1e6
        val t1 = System.nanoTime()
        analyzer.analyze(mono, kw, 22050)
        val warmMs = (System.nanoTime() - t1) / 1e6
        val failures = compareToJs(name, a, js)
        println("[$name] analysis time: first %.0f ms, warm %.0f ms (JS reported %s ms)".format(firstMs, warmMs, js["ms"]))
        assertTrue(failures.isEmpty(), "[$name] not at parity: $failures")
        assertTrue(warmMs < 3000, "[$name] analysis too slow: $warmMs ms")
    }

    companion object {
        private fun JsonObject.d(k: String) = this[k]!!.jsonPrimitive.double
        private fun JsonObject.i(k: String) = this[k]!!.jsonPrimitive.int
        private fun JsonObject.da(k: String) = this[k]!!.jsonArray.map { it.jsonPrimitive.double }.toDoubleArray()

        /** Returns the list of failed (required) checks; prints a parity table and staged probes. */
        fun compareToJs(name: String, a: Analysis, js: JsonObject, onlyCore: Boolean = false): List<String> {
            val fails = ArrayList<String>()
            val rows = ArrayList<Triple<String, String, String>>()
            fun row(field: String, jv: Any?, kv: Any?, ok: Boolean, required: Boolean = true) {
                rows.add(Triple(field + (if (ok) "" else if (required) "  <-- FAIL" else "  (diff)"), jv.toString(), kv.toString()))
                if (!ok && required) fails.add(field)
            }
            fun near(x: Double, y: Double, tol: Double) = abs(x - y) <= tol

            row("bpm", js.d("bpm"), a.bpm, near(js.d("bpm"), a.bpm, 0.05))
            val jb = js.da("beats")
            val kb = a.beats
            val dts = jb.map { t ->
                var lo = 0; var hi = kb.size - 1
                while (hi - lo > 1) { val m = (lo + hi) / 2; if (kb[m] < t) lo = m else hi = m }
                minOf(abs(kb[lo] - t), abs(kb[hi] - t))
            }.sorted()
            val p95 = dts[((dts.size - 1) * 0.95).toInt()] * 1000
            val maxDt = dts.last() * 1000
            row("beats.count", jb.size, kb.size, abs(jb.size - kb.size) <= 1)
            row("beats p95|dt| ms (max)", "-", "%.3f (%.3f)".format(p95, maxDt), p95 <= 2.0)
            row("downbeatPhase", js.i("downbeatPhase"), a.downbeatPhase, js.i("downbeatPhase") == a.downbeatPhase)
            row("hookBar", js.i("hookBar"), a.hookBar, js.i("hookBar") == a.hookBar)
            val jk = js["key"]!!.jsonObject
            row("key.camelot", jk["camelot"]!!.jsonPrimitive.content, a.key.camelot, jk["camelot"]!!.jsonPrimitive.content == a.key.camelot)
            if (onlyCore) { print(name, rows); return fails }

            row("nBars", js.i("nBars"), a.nBars, js.i("nBars") == a.nBars)
            row("phraseOffset", js.i("phraseOffset"), a.phraseOffset, js.i("phraseOffset") == a.phraseOffset)
            for (f in listOf("entryBar", "outroBar", "firstMusicBar", "lastMusicBar")) {
                val kv = when (f) { "entryBar" -> a.entryBar; "outroBar" -> a.outroBar; "firstMusicBar" -> a.firstMusicBar; else -> a.lastMusicBar }
                row(f, js.i(f), kv, js.i(f) == kv)
            }
            val js_secs = js["sections"]!!.jsonArray.map { it.jsonObject }
            val jsSecStr = js_secs.joinToString(" ") { "${it.i("start")}-${it.i("end")}:${it["label"]!!.jsonPrimitive.content}" }
            val ktSecStr = a.sections.joinToString(" ") { "${it.start}-${it.end}:${it.label}" }
            row("sections", jsSecStr, ktSecStr, jsSecStr == ktSecStr)
            if (jsSecStr != ktSecStr) { println("[$name] sections JS: $jsSecStr"); println("[$name] sections KT: $ktSecStr") }
            row("lufs", js.d("lufs"), a.lufs, near(js.d("lufs"), a.lufs, 0.1))
            row("lufsMain", js.d("lufsMain"), a.lufsMain, near(js.d("lufsMain"), a.lufsMain, 0.1))
            row("gainDb", js.d("gainDb"), a.gainDb, near(js.d("gainDb"), a.gainDb, 0.1))
            row("energy", js.d("energy"), a.energy, near(js.d("energy"), a.energy, 0.01))
            val jc = js["conf"]!!.jsonObject
            row("conf.beat", jc.d("beat"), a.conf.beat, near(jc.d("beat"), a.conf.beat, 0.02))

            // ---- staged probes (not required, but should be exact for a faithful port)
            val jw = js["wave"]!!.jsonArray.map { it.jsonPrimitive.int }
            var waveDiff = 0
            for (i in jw.indices) if (i >= a.wave.size || (a.wave[i].toInt() and 0xFF) != jw[i]) waveDiff++
            row("wave bytes differing", "0 of ${jw.size}", "$waveDiff of ${a.wave.size}", waveDiff == 0 && jw.size == a.wave.size, false)
            row("conf.clarity", jc.d("clarity"), a.conf.clarity, jc.d("clarity") == a.conf.clarity, false)
            row("conf.downbeat", jc.d("downbeat"), a.conf.downbeat, jc.d("downbeat") == a.conf.downbeat, false)
            row("conf.validFrac", jc.d("validFrac"), a.conf.validFrac, jc.d("validFrac") == a.conf.validFrac, false)
            row("conf.quantized", jc["quantized"]!!.jsonPrimitive.boolean, a.conf.quantized, jc["quantized"]!!.jsonPrimitive.boolean == a.conf.quantized, false)
            row("conf.spreadMs", jc.i("spreadMs"), a.conf.spreadMs, jc.i("spreadMs") == a.conf.spreadMs, false)
            row("bpm (exact)", js.d("bpm"), a.bpm, js.d("bpm") == a.bpm, false)
            val beatsExact = jb.size == kb.size && jb.indices.all { jb[it] == kb[it] }
            row("beats (exact, 4 dp)", "", if (beatsExact) "identical" else "differ", beatsExact, false)
            val jbt = js.da("barTimes")
            val btExact = jbt.size == a.barTimes.size && jbt.indices.all { jbt[it] == a.barTimes[it] }
            row("barTimes (exact)", "", if (btExact) "identical" else "differ", btExact, false)
            row("key.conf (exact)", jk.d("conf"), a.key.conf, jk.d("conf") == a.key.conf, false)
            fun floatArr(k: String, v: FloatArray) {
                val j = js.da(k)
                val n = j.indices.count { it >= v.size || j[it].toFloat() != v[it] } // contract stores these as Float
                row("$k differing", "0 of ${j.size}", "$n of ${v.size}", n == 0 && j.size == v.size, false)
            }
            floatArr("barEnergy", a.barEnergy)
            floatArr("barLow", a.barLow)
            floatArr("barLufs", a.barLufs)
            val ji = js["intense"]!!.jsonArray.map { it.jsonPrimitive.int }
            row("intense", "", if (ji == a.intense.toList()) "identical" else "differ", ji == a.intense.toList(), false)
            var secNum = 0
            if (js_secs.size == a.sections.size) {
                for (i in js_secs.indices) {
                    val s = js_secs[i]; val k = a.sections[i]
                    if (s.d("energy") != k.energy || s.d("intense") != k.intense || s.d("rep") != k.rep || s.d("hook") != k.hook) secNum++
                }
            } else secNum = -1
            row("sections energy/intense/rep/hook", "", if (secNum == 0) "identical" else "$secNum differ", secNum == 0, false)
            row("lufs (exact)", js.d("lufs"), a.lufs, js.d("lufs") == a.lufs, false)
            row("lufsMain (exact)", js.d("lufsMain"), a.lufsMain, js.d("lufsMain") == a.lufsMain, false)
            row("peak (exact)", js.d("peak"), a.peak, js.d("peak") == a.peak, false)
            row("energy (exact)", js.d("energy"), a.energy, js.d("energy") == a.energy, false)
            row("duration", js.d("duration"), a.duration, js.d("duration") == a.duration, false)
            print(name, rows)
            return fails
        }

        private fun print(name: String, rows: List<Triple<String, String, String>>) {
            val sb = StringBuilder("\n==== parity: $name ====\n")
            sb.append("%-36s | %-28s | %s\n".format("field", "JS", "Kotlin"))
            for ((f, j, k) in rows) {
                val jj = if (j.length > 60) j.take(57) + "..." else j
                val kk = if (k.length > 60) k.take(57) + "..." else k
                sb.append("%-36s | %-28s | %s\n".format(f, jj, kk))
            }
            println(sb)
        }
    }
}
