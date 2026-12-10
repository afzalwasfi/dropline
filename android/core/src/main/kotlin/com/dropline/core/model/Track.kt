package com.dropline.core.model

/** A song in the set. Identity is [uid]; everything else is display / source info. */
data class Track(
    val uid: Long,
    val title: String,
    val artist: String = "",
    val ytId: String? = null,            // YouTube id (thumbnail: https://i.ytimg.com/vi/<id>/hqdefault.jpg)
    val uri: String? = null,             // content:// or file path for local files
    val durationSec: Double? = null,
)

/**
 * Decoded audio, stereo, at the engine's sample rate, stored as interleaved 16-bit (L,R,L,R...)
 * to halve memory on phones (a 4-min track is ~46 MB instead of ~92 MB as floats).
 */
class Pcm(val sampleRate: Int, val data: ShortArray) {
    val frames: Int get() = data.size / 2
    val duration: Double get() = frames.toDouble() / sampleRate
    fun left(i: Int): Float = data[2 * i] * SCALE
    fun right(i: Int): Float = data[2 * i + 1] * SCALE
    companion object {
        const val SCALE = 1f / 32768f
        fun fromFloats(sampleRate: Int, left: FloatArray, right: FloatArray): Pcm {
            val d = ShortArray(left.size * 2)
            for (i in left.indices) {
                d[2 * i] = (left[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                d[2 * i + 1] = (right[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
            }
            return Pcm(sampleRate, d)
        }
    }
}

/** A track that is ready to mix. */
data class MixTrack(val track: Track, val a: Analysis)
