package com.dropline.autodj.decode

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/** Where to read encoded audio from. */
sealed interface AudioSource {
    data class FilePath(val path: String) : AudioSource
    data class ContentUri(val uri: String) : AudioSource

    companion object {
        fun of(uriOrPath: String): AudioSource =
            if (uriOrPath.startsWith("content://") || uriOrPath.startsWith("file://") || uriOrPath.startsWith("android.resource://")) ContentUri(uriOrPath)
            else FilePath(uriOrPath)
    }
}

/** Receives decoded audio as interleaved stereo float (L,R,...), at the stream's own sample rate. */
interface StereoSink {
    fun onFormat(sampleRate: Int, durationUs: Long)
    fun onStereo(buf: FloatArray, frames: Int)
}

/** [permanent] = retrying won't help (unsupported format, too long, no audio). */
class DecodeException(message: String, cause: Throwable? = null, val permanent: Boolean = false) : IOException(message, cause)

/**
 * MediaExtractor + MediaCodec decoder for everything Android can demux: AAC/M4A (incl. DASH
 * fragmented MP4 from YouTube), Opus/WebM, Vorbis/OGG, MP3, FLAC, WAV (8/16/24/32-bit int, float).
 * Mono is duplicated to both sides; > 2 channels are folded down to stereo (ITU, LFE dropped).
 * The output format (rate, channels, PCM encoding) is taken from INFO_OUTPUT_FORMAT_CHANGED.
 */
class AudioDecoder(private val context: Context) {

    fun decode(source: AudioSource, cancelled: () -> Boolean, sink: StereoSink) {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try {
                when (source) {
                    is AudioSource.FilePath -> {
                        val f = File(source.path)
                        if (!f.isFile || f.length() == 0L) throw DecodeException("audio file is missing")
                        ex.setDataSource(f.absolutePath)
                    }
                    is AudioSource.ContentUri -> ex.setDataSource(context, Uri.parse(source.uri), null)
                }
            } catch (e: DecodeException) { throw e } catch (e: Exception) {
                throw DecodeException("can't open this file (${e.message ?: e.javaClass.simpleName})", e)
            }
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; fmt = f; break }
            }
            if (track < 0 || fmt == null) throw DecodeException("no audio track in this file", permanent = true)
            ex.selectTrack(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else -1L
            val cd = try { MediaCodec.createDecoderByType(mime) } catch (e: Exception) {
                throw DecodeException("this audio format ($mime) can't be decoded on this phone", e, permanent = true)
            }
            codec = cd
            cd.configure(fmt, null, null, 0)
            cd.start()

            var rate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var enc = AudioFormat.ENCODING_PCM_16BIT
            var formatSent = false
            var out = FloatArray(8192)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var idleSpins = 0
            // Feed every free input buffer and drain every ready output buffer without waiting; only block
            // (briefly) when neither side made progress. Waiting on each buffer in turn caps decoding at
            // ~2x real time, which made the first track take over a minute to load.
            fun handleOutput(oi: Int): Boolean {
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = cd.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        enc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        return true
                    }
                    oi >= 0 -> {
                        idleSpins = 0
                        if (info.size > 0) {
                            if (!formatSent) { sink.onFormat(rate, durationUs); formatSent = true }
                            val bb = cd.getOutputBuffer(oi)!!.order(ByteOrder.LITTLE_ENDIAN)
                            bb.position(info.offset); bb.limit(info.offset + info.size)
                            val bps = bytesPerSample(enc)
                            val frames = info.size / (bps * ch)
                            if (out.size < frames * 2) out = FloatArray(frames * 2)
                            toStereo(bb, enc, ch, frames, out)
                            sink.onStereo(out, frames)
                        }
                        cd.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        return true
                    }
                    else -> return false   // INFO_TRY_AGAIN_LATER (or the deprecated buffers-changed)
                }
            }
            while (!outputDone) {
                if (cancelled()) throw CancellationException("decode cancelled")
                var progressed = false
                while (!inputDone) {
                    val ii = cd.dequeueInputBuffer(0)
                    if (ii < 0) break
                    val ib = cd.getInputBuffer(ii)!!
                    val n = ex.readSampleData(ib, 0)
                    if (n < 0) {
                        cd.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        cd.queueInputBuffer(ii, 0, n, ex.sampleTime.coerceAtLeast(0), 0)
                        ex.advance()
                    }
                    progressed = true
                }
                while (!outputDone && handleOutput(cd.dequeueOutputBuffer(info, 0))) progressed = true
                if (!progressed && !outputDone) {
                    val oi = cd.dequeueOutputBuffer(info, 5_000)
                    if (!handleOutput(oi) && inputDone) {
                        if (++idleSpins > 400) outputDone = true   // ~2 s without output after EOS: some decoders never flag it
                    }
                }
            }
            if (!formatSent) throw DecodeException("the file contains no audio")
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { ex.release() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val ENC_24_PACKED = 21  // AudioFormat.ENCODING_PCM_24BIT_PACKED (API 31)
        private const val ENC_32_INT = 22     // AudioFormat.ENCODING_PCM_32BIT (API 31)

        fun bytesPerSample(enc: Int) = when (enc) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_FLOAT, ENC_32_INT -> 4
            ENC_24_PACKED -> 3
            else -> 2
        }

        /** Reads [frames] frames of [ch]-channel PCM ([enc]) from [bb] into interleaved stereo float [out]. */
        fun toStereo(bb: java.nio.ByteBuffer, enc: Int, ch: Int, frames: Int, out: FloatArray) {
            val tmp = FloatArray(ch)
            for (f in 0 until frames) {
                for (c in 0 until ch) tmp[c] = readSample(bb, enc)
                when (ch) {
                    1 -> { out[2 * f] = tmp[0]; out[2 * f + 1] = tmp[0] }
                    2 -> { out[2 * f] = tmp[0]; out[2 * f + 1] = tmp[1] }
                    else -> {
                        // FL FR FC LFE BL BR (SL SR): ITU-R BS.775 fold-down, LFE dropped
                        val k = 0.70710677f
                        var l = tmp[0] + (if (ch > 2) k * tmp[2] else 0f)
                        var r = tmp[1] + (if (ch > 2) k * tmp[2] else 0f)
                        if (ch > 4) { l += k * tmp[4] }
                        if (ch > 5) { r += k * tmp[5] }
                        if (ch > 6) { l += k * tmp[6] }
                        if (ch > 7) { r += k * tmp[7] }
                        out[2 * f] = l / 2f; out[2 * f + 1] = r / 2f
                    }
                }
            }
        }

        private fun readSample(bb: java.nio.ByteBuffer, enc: Int): Float = when (enc) {
            AudioFormat.ENCODING_PCM_8BIT -> ((bb.get().toInt() and 0xFF) - 128) / 128f
            AudioFormat.ENCODING_PCM_FLOAT -> bb.float
            ENC_32_INT -> bb.int / 2147483648f
            ENC_24_PACKED -> {
                val b0 = bb.get().toInt() and 0xFF
                val b1 = bb.get().toInt() and 0xFF
                val b2 = bb.get().toInt()           // sign-extended
                ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
            }
            else -> bb.short / 32768f
        }
    }
}
