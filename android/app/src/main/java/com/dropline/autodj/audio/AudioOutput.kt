package com.dropline.autodj.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import com.dropline.core.engine.DropLineEngine
import com.dropline.core.engine.EngineHooks
import com.dropline.core.engine.MixEngine

/** The one place that decides which [MixEngine] implementation the app runs. */
object EngineFactory {
    fun create(sampleRate: Int, hooks: EngineHooks): MixEngine = DropLineEngine(sampleRate, hooks, tickIntervalMs = 100)
}

/**
 * Float stereo [AudioTrack] at the device's native output rate, fed by a THREAD_PRIORITY_AUDIO
 * render thread that pulls `engine.render(buf, 1024)` continuously (also while the engine is
 * paused: it then renders silence and its clock stops, per the MixEngine contract).
 */
class AudioOutput(context: Context) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** Native output rate (usually 48000); every track is decoded to this rate. */
    val sampleRate: Int = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in 8000..192000 } ?: 48000

    @Volatile private var thread: Thread? = null
    @Volatile private var stop = false
    private var track: AudioTrack? = null

    fun start(engine: MixEngine) {
        if (thread != null) return
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        // >= ~85 ms of buffering: robust against scheduling hiccups with the screen off; the engine
        // schedules everything on its own clock, so latency only delays what you hear, not the mix.
        val bytes = maxOf(minBytes * 2, BLOCK * 8 * 4 * 2)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(bytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
            .build()
        track = t
        stop = false
        t.play()
        thread = Thread({ loop(engine, t) }, "DropLine-audio").apply { start() }
    }

    private fun loop(engine: MixEngine, t: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buf = FloatArray(BLOCK * 2)
        while (!stop) {
            try {
                engine.render(buf, BLOCK)
            } catch (e: Throwable) {
                Log.e("DropLine", "render failed", e)
                buf.fill(0f)
            }
            var off = 0
            while (off < buf.size && !stop) {
                val n = t.write(buf, off, buf.size - off, AudioTrack.WRITE_BLOCKING)
                if (n < 0) { Log.e("DropLine", "AudioTrack.write error $n"); try { Thread.sleep(20) } catch (_: InterruptedException) {}; break }
                off += n
            }
        }
    }

    fun release() {
        stop = true
        thread?.let { runCatching { it.join(500) } }
        thread = null
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
    }

    companion object { const val BLOCK = 1024 }
}
