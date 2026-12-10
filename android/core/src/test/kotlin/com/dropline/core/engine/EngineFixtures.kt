package com.dropline.core.engine

import com.dropline.core.model.Analysis
import com.dropline.core.model.Conf
import com.dropline.core.model.KeyInfo
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import com.dropline.core.model.Section
import com.dropline.core.model.Track
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random

/** Fixtures exported from the JS implementation + synthetic beat-grid tracks. */
object EngineFixtures {
    const val SR = 44100
    private val json = Json { ignoreUnknownKeys = true }
    private val analysisCache = ConcurrentHashMap<String, Analysis>()
    private val pcmCache = ConcurrentHashMap<String, Pcm>()

    val dir: File by lazy {
        val p = System.getProperty("dropline.fixtures") ?: error("dropline.fixtures not set")
        File(p)
    }

    fun analysis(name: String): Analysis = analysisCache.getOrPut(name) {
        val root = json.parseToJsonElement(File(dir, "$name.analysis.json").readText()).jsonObject
        // `wave` is a plain 0..255 number array in the JS output -> signed bytes
        val wave = root["wave"]!!.jsonArray.map { JsonPrimitive(it.jsonPrimitive.double.toInt().toByte()) }
        val fixed = JsonObject(root + ("wave" to JsonArray(wave)))
        json.decodeFromJsonElement(Analysis.serializer(), fixed)
    }

    fun hasAudio(name: String) = File(dir, "$name.stereo44k.f32").exists()

    /** Interleaved float32 LE stereo at 44.1 kHz -> Pcm. */
    fun pcm(name: String): Pcm = pcmCache.getOrPut(name) {
        val bytes = File(dir, "$name.stereo44k.f32").readBytes()
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val d = ShortArray(fb.remaining())
        for (i in d.indices) d[i] = (fb.get(i) * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
        Pcm(SR, d)
    }

    private var uid = 1000L
    fun mix(name: String, a: Analysis = analysis(name)): MixTrack = MixTrack(Track(uid++, name), a)

    // ------------------------------------------------------------------ synthetic tracks
    /**
     * A kick-drum track with an exact beat grid: [bars] bars at [bpm], kick on every beat (sharp
     * attack), hats on the off-beats, a sustained bass/pad tone so the bands have content.
     */
    fun synthTrack(bpm: Double, bars: Int, keyPc: Int = 9, mode: String = "minor", lead: Double = 0.5, seed: Int = 1, hookBar: Int = 16, sr: Int = SR): Pair<Analysis, Pcm> {
        val SR = sr
        val beat = 60 / bpm
        val nBeats = bars * 4
        val dur = lead + nBeats * beat + 2.0
        val n = (dur * SR).toInt()
        val l = FloatArray(n); val r = FloatArray(n)
        val rnd = Random(seed)
        for (b in 0 until nBeats) {
            val t0 = lead + b * beat
            val i0 = Math.round(t0 * SR).toInt()
            // kick: pitched-down sine with instant attack
            val len = (0.18 * SR).toInt()
            var ph = 0.0
            for (i in 0 until len) {
                val t = i.toDouble() / SR
                val f = 50 + 90 * exp(-t * 30)
                ph += 2 * PI * f / SR
                val v = (0.8 * sin(ph) * exp(-t * 14)).toFloat()
                if (i0 + i < n) { l[i0 + i] += v; r[i0 + i] += v }
            }
            // hat on the off-beat
            val h0 = Math.round((t0 + beat / 2) * SR).toInt()
            for (i in 0 until (0.03 * SR).toInt()) {
                val v = ((rnd.nextFloat() * 2 - 1) * 0.12 * exp(-i / (0.008 * SR))).toFloat()
                if (h0 + i < n) { l[h0 + i] += v; r[h0 + i] -= v }
            }
        }
        // quiet pad (mids)
        val f0 = 220.0 * Math.pow(2.0, (keyPc - 9) / 12.0)
        for (i in 0 until n) {
            val t = i.toDouble() / SR
            val v = (0.05 * (sin(2 * PI * f0 * t) + 0.5 * sin(2 * PI * f0 * 1.5 * t))).toFloat()
            l[i] += v; r[i] += v
        }
        val beats = DoubleArray(nBeats) { lead + it * beat }
        val barTimes = DoubleArray(bars + 1) { lead + it * 4 * beat }
        val sections = (0 until bars step 8).map { s -> Section(s, minOf(bars, s + 8), if (s == hookBar) "hook" else "verse", -2.0, 0.5, 0.5, 0.5) }
        val pcLabel = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")[keyPc] + (if (mode == "minor") "m" else "")
        val cam = Planner.camelotOf(keyPc, mode)
        val a = Analysis(
            duration = dur, sr = 22050, bpm = bpm, beats = beats, downbeatPhase = 0, nBars = bars, barTimes = barTimes,
            phraseOffset = 0, barEnergy = FloatArray(bars), barLow = FloatArray(bars), intense = IntArray(bars) { 1 },
            sections = sections, hookBar = hookBar, entryBar = 8, outroBar = bars - 8, firstMusicBar = 0, lastMusicBar = bars - 1,
            key = KeyInfo(keyPc, mode, pcLabel, "${cam.num}${cam.letter}", cam.num, cam.letter.toString(), 0.9),
            lufs = -14.0, lufsMain = -14.0, peak = 0.9, barLufs = FloatArray(bars) { -14f }, gainDb = 0.0, energy = 0.7,
            conf = Conf(0.95, 0.8, 1.0, 1.0, true, 5), wave = ByteArray(0), waveFps = 86.1328125,
        )
        return a to Pcm.fromFloats(sr, l, r)
    }

    /** Synthetic audio that follows an existing analysis' beat grid (for fixtures without decoded audio). */
    fun synthForAnalysis(a: Analysis, seed: Int): Pcm {
        val n = (a.duration * SR).toInt()
        val l = FloatArray(n); val r = FloatArray(n)
        val rnd = Random(seed)
        for (bt in a.beats) {
            val i0 = Math.round(bt * SR).toInt()
            var ph = 0.0
            for (i in 0 until (0.18 * SR).toInt()) {
                val t = i.toDouble() / SR
                ph += 2 * PI * (50 + 90 * exp(-t * 30)) / SR
                val v = (0.7 * sin(ph) * exp(-t * 14)).toFloat()
                if (i0 + i in 0 until n) { l[i0 + i] += v; r[i0 + i] += v }
            }
        }
        val f0 = 220.0 * Math.pow(2.0, (a.key.pc - 9) / 12.0)
        for (i in 0 until n) {
            val t = i.toDouble() / SR
            val v = (0.08 * sin(2 * PI * f0 * t) + 0.02 * (rnd.nextFloat() * 2 - 1)).toFloat()
            l[i] += v; r[i] += v
        }
        return Pcm.fromFloats(SR, l, r)
    }

    // ------------------------------------------------------------------ measurement helpers
    fun db(p: Double) = 10 * kotlin.math.log10(p + 1e-12)

    /** mean power per window of [win] samples. */
    fun winPow(x: FloatArray, win: Int): DoubleArray {
        val n = x.size / win
        return DoubleArray(n) { i -> var s = 0.0; for (j in 0 until win) { val v = x[i * win + j].toDouble(); s += v * v }; s / win }
    }

    fun lowpass(x: FloatArray, fc: Double): FloatArray {
        val a = exp(-2 * PI * fc / SR)
        val y = FloatArray(x.size)
        var l1 = 0.0; var l2 = 0.0
        for (i in x.indices) { l1 = a * l1 + (1 - a) * x[i]; l2 = a * l2 + (1 - a) * l1; y[i] = l2.toFloat() }
        return y
    }

    fun smooth(p: DoubleArray, k: Int) = DoubleArray(p.size) { i ->
        var s = 0.0; var c = 0
        for (j in maxOf(0, i - k + 1)..i) { s += p[j]; c++ }
        s / c
    }

    fun median(a: List<Double>): Double { val s = a.sorted(); return if (s.isEmpty()) Double.NaN else s[s.size / 2] }
    fun pct(a: List<Double>, q: Double): Double { val s = a.sorted(); return if (s.isEmpty()) Double.NaN else s[minOf(s.size - 1, floor(s.size * q).toInt())] }
    fun r1(v: Double) = Math.round(v * 10) / 10.0
}

/** Fake hooks for offline tests. */
open class FakeHooks(
    val pcmOf: (MixTrack) -> Pcm,
    var picker: (MixTrack?) -> MixTrack? = { null },
) : EngineHooks {
    val events = ArrayList<Pair<Double, EngineEvent>>()
    var clock: () -> Double = { 0.0 }
    override fun pickNext(current: MixTrack?): MixTrack? = picker(current)
    override suspend fun loadBuffer(track: com.dropline.core.model.Track): Pcm = pcmOf(byUid.getValue(track.uid))
    val byUid = HashMap<Long, MixTrack>()
    fun register(vararg m: MixTrack) { for (x in m) byUid[x.track.uid] = x }
    override fun onEvent(event: EngineEvent) { events.add(clock() to event) }
}
