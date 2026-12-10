package com.dropline.autodj.ui.preview

import com.dropline.core.model.Analysis
import com.dropline.core.model.Conf
import com.dropline.core.model.KeyInfo
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Section
import com.dropline.core.model.Track
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** A song of the simulated set used by [FakeDropLineController] (previews, screenshot tests, fallback). */
internal data class FakeSong(
    val title: String,
    val artist: String,
    val ytId: String?,
    val bpm: Double,
    val camelot: String,
    val keyName: String,
    val energy: Double,
    val duration: Double,
)

internal val FakeSongs = listOf(
    FakeSong("Summer", "Calvin Harris", "ebXbLfLACGM", 128.0, "9B", "G", 0.82, 223.0),
    FakeSong("Levels", "Avicii", "_ovdm2yX4MA", 126.0, "12B", "E", 0.88, 199.0),
    FakeSong("Animals", "Martin Garrix", "gCYcHz2k5x0", 128.0, "4A", "Fm", 0.93, 192.0),
    FakeSong("Titanium (feat. Sia)", "David Guetta", "JRfuAukYTKg", 126.0, "5B", "Eb", 0.74, 245.0),
    FakeSong("Don't You Worry Child", "Swedish House Mafia", "1y6smkh6c-0", 129.0, "3A", "Bbm", 0.80, 212.0),
    FakeSong("Kala Chashma", "Badshah, Neha Kakkar", "k4yXQkG2s1E", 106.0, "8A", "Am", 0.77, 174.0),
    FakeSong("Clarity (feat. Foxes)", "Zedd", "IxxstCcJlsc", 128.0, "9A", "Em", 0.71, 271.0),
    FakeSong("One More Time", "Daft Punk", "FGBhQbmPwH8", 123.0, "11B", "A", 0.69, 320.0),
    FakeSong("Local file · demo-mix.mp3", "On this phone", null, 124.0, "6A", "Gm", 0.66, 236.0),
)

internal fun FakeSong.toTrack(uid: Long) = Track(
    uid = uid, title = title, artist = artist, ytId = ytId,
    uri = if (ytId == null) "content://media/demo/$uid" else null, durationSec = duration,
)

/** Builds a plausible [Analysis]: beat grid, bars, labelled sections, hook, and a 3-band waveform. */
internal fun fakeAnalysis(song: FakeSong, seed: Int): Analysis {
    val rnd = Random(seed)
    val beatLen = 60.0 / song.bpm
    val first = 0.12 + rnd.nextDouble() * 0.3
    val nBeats = floor((song.duration - first) / beatLen).toInt()
    val beats = DoubleArray(nBeats) { first + it * beatLen }
    val nBars = nBeats / 4
    val barTimes = DoubleArray(nBars + 1) { first + it * 4 * beatLen }

    // song form in bars: intro 16 · verse 16 · build 8 · hook 16 · break 8 · verse 16 · hook 16 · drive 16 · outro rest
    val plan = listOf("intro" to 16, "verse" to 16, "drive" to 8, "hook" to 16, "break" to 8, "verse" to 16, "hook" to 16, "drive" to 16)
    val sections = ArrayList<Section>()
    var b = 0
    for ((label, len) in plan) {
        if (b >= nBars - 8) break
        val end = min(nBars - 8, b + len)
        val e = when (label) { "hook" -> 1.0; "drive" -> 0.8; "verse" -> 0.6; "break" -> 0.35; else -> 0.45 }
        sections += Section(b, end, label, e, if (e > 0.7) 1.0 else 0.0, 0.5, if (label == "hook") 0.9 else 0.1)
        b = end
    }
    sections += Section(b, nBars, "outro", 0.4, 0.0, 0.2, 0.0)
    val hookBar = sections.first { it.label == "hook" }.start

    fun sectionAt(bar: Int) = sections.firstOrNull { bar >= it.start && bar < it.end } ?: sections.last()

    val fps = 60.0
    val nF = (song.duration * fps).toInt()
    val wave = ByteArray(nF * 3)
    var smA = 0.5; var smB = 0.5
    for (f in 0 until nF) {
        val t = f / fps
        val bar = ((t - first) / (4 * beatLen)).toInt().coerceIn(0, max(0, nBars - 1))
        val sec = sectionAt(bar)
        val en = sec.energy
        val beatPos = (t - first) / beatLen
        val beatPh = beatPos - floor(beatPos)
        val sixteenth = (beatPos * 4).let { it - floor(it) }
        val breakdown = sec.label == "break" || sec.label == "intro" && bar < 4
        val kick = if (breakdown) 0.0 else exp(-beatPh * 11.0)
        val bass = if (breakdown) 0.12 else 0.32 * (1 - exp(-beatPh * 6.0)) * exp(-beatPh * 1.2)
        val snare = if (((beatPos.toInt()) % 2 == 1) && !breakdown) exp(-beatPh * 14.0) else 0.0
        val hat = exp(-sixteenth * 20.0) * (if (sixteenth < 0.5 && (beatPos * 4).toInt() % 2 == 1) 1.0 else 0.55)
        smA = smA * 0.85 + rnd.nextDouble() * 0.15
        smB = smB * 0.6 + rnd.nextDouble() * 0.4
        val phrase = 0.85 + 0.15 * sin(t * 2 * PI / (beatLen * 16))
        val low = ((0.12 + 0.78 * kick + bass) * (0.5 + 0.5 * en) * phrase).coerceAtMost(1.0)
        val mid = ((0.18 + 0.32 * en) * (0.6 + 0.8 * smA) + 0.38 * snare * en + 0.08 * kick) * phrase
        val high = (0.08 + 0.5 * hat * en * (0.6 + 0.6 * smB) + 0.25 * snare * en)
        val fade = min(1.0, t / 2.0) * min(1.0, (song.duration - t) / 3.0)
        wave[f * 3] = (low * fade * 255).toInt().coerceIn(0, 255).toByte()
        wave[f * 3 + 1] = (mid * fade * 255).toInt().coerceIn(0, 255).toByte()
        wave[f * 3 + 2] = (high * fade * 255).toInt().coerceIn(0, 255).toByte()
    }
    val num = song.camelot.dropLast(1).toInt()
    val letter = song.camelot.takeLast(1)
    return Analysis(
        duration = song.duration, sr = 22050, bpm = song.bpm, beats = beats, downbeatPhase = 0,
        nBars = nBars, barTimes = barTimes, phraseOffset = 0,
        barEnergy = FloatArray(nBars) { -6f * (1 - sectionAt(it).energy.toFloat()) },
        barLow = FloatArray(nBars) { 0.5f }, intense = IntArray(nBars) { if (sectionAt(it).energy > 0.7) 1 else 0 },
        sections = sections, hookBar = hookBar, entryBar = hookBar, outroBar = sections.last().start,
        firstMusicBar = 0, lastMusicBar = nBars - 1,
        key = KeyInfo(0, if (letter == "A") "minor" else "major", song.keyName, song.camelot, num, letter, 0.8),
        lufs = -9.0, lufsMain = -8.5, peak = -0.3, barLufs = FloatArray(nBars) { -9f }, gainDb = -4.0,
        energy = song.energy, conf = Conf(0.9, 0.8, 0.8, 0.95, true, 12),
        wave = wave, waveFps = fps,
    )
}

internal fun fakeMixTrack(song: FakeSong, uid: Long) = MixTrack(song.toTrack(uid), fakeAnalysis(song, uid.toInt() * 7919 + 13))
