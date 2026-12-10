package com.dropline.autodj.party

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.util.Log
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.locks.LockSupport

/**
 * libwebrtc factory + audio device module for one Listen Together session.
 *
 * HOST (PCM injection, no microphone): LiveKit's libwebrtc build lets the Java ADM run its capture
 * thread WITHOUT an AudioRecord (`setAudioRecordEnabled(false)`): every 10 ms it hands its capture
 * buffer to our [JavaAudioDeviceModule.AudioBufferCallback] before passing it to WebRTC. We pace
 * that thread ourselves (it no longer blocks on the mic) and fill the buffer from [PcmFeeder] —
 * the mix engine's post-limiter output (MixEngine.addOutputTap -> [PcmRing]). No RECORD_AUDIO, no
 * mic indicator. Capture is stereo at the engine's rate; WebRTC resamples to 48 kHz for Opus, and
 * all WebRTC voice processing (AEC / AGC / NS / high-pass) is switched off on the source so music
 * goes out untouched (in stereo: the APM is bypassed when no component is enabled).
 *
 * LISTENER: WebRTC plays the received track through the ADM's AudioTrack; we set media/music
 * audio attributes (default is voice-call routing) and stereo output.
 */
internal class PartyAudio(context: Context, val feeder: PcmFeeder?, val inputRate: Int) {
    val adm: JavaAudioDeviceModule
    val factory: PeerConnectionFactory
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    @Volatile var captureError: String? = null; private set
    @Volatile var captureCallbacks = 0L; private set

    init {
        ensureInitialized(context)
        val b = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setUseStereoInput(true)
            .setUseStereoOutput(true)
            .setInputSampleRate(inputRate)
            .setOutputSampleRate(48000)
            .setAudioFormat(AudioFormat.ENCODING_PCM_16BIT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(msg: String?) { captureError = msg; Log.e(TAG, "record init: $msg") }
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, msg: String?) { captureError = msg; Log.e(TAG, "record start: $msg") }
                override fun onWebRtcAudioRecordError(msg: String?) { captureError = msg; Log.e(TAG, "record: $msg") }
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(msg: String?) { Log.e(TAG, "playout init: $msg") }
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode?, msg: String?) { Log.e(TAG, "playout start: $msg") }
                override fun onWebRtcAudioTrackError(msg: String?) { Log.e(TAG, "playout: $msg") }
            })
        if (feeder != null) b.setAudioBufferCallback(Injector(feeder))
        adm = b.createAudioDeviceModule()
        adm.setAudioRecordEnabled(false) // never open the microphone: the capture thread runs on our callback alone
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setOptions(PeerConnectionFactory.Options())
            .createPeerConnectionFactory()
    }

    /** The outgoing "mix" track (host only), shared by every call. */
    fun mixTrack(): AudioTrack {
        track?.let { return it }
        val c = MediaConstraints().apply {
            for (k in listOf("googEchoCancellation", "googEchoCancellation2", "googDAEchoCancellation", "googAutoGainControl",
                    "googAutoGainControl2", "googNoiseSuppression", "googNoiseSuppression2", "googHighpassFilter",
                    "googTypingNoiseDetection", "googAudioMirroring"))
                mandatory.add(MediaConstraints.KeyValuePair(k, "false"))
        }
        val s = factory.createAudioSource(c)
        source = s
        return factory.createAudioTrack("dropline-mix-audio", s).also { it.setEnabled(true); track = it }
    }

    fun release() {
        try { track?.dispose() } catch (_: Exception) {}
        try { source?.dispose() } catch (_: Exception) {}
        track = null; source = null
        try { factory.dispose() } catch (e: Exception) { Log.w(TAG, "factory dispose", e) }
        try { adm.release() } catch (e: Exception) { Log.w(TAG, "adm release", e) }
    }

    /**
     * Fills WebRTC's 10 ms capture buffer from the engine and paces the capture thread in real time
     * (with no AudioRecord the ADM's thread would otherwise spin).
     */
    private inner class Injector(private val feeder: PcmFeeder) : JavaAudioDeviceModule.AudioBufferCallback {
        private var next = 0L
        private var lastBuf: ByteBuffer? = null
        private var view: ShortBuffer? = null
        private var shorts = ShortArray(0)

        override fun onBuffer(buffer: ByteBuffer, audioFormat: Int, channelCount: Int, sampleRate: Int, bytesRead: Int, captureTimeNs: Long): Long {
            captureCallbacks++
            val ch = channelCount.coerceAtLeast(1)
            val frames = buffer.capacity() / (2 * ch)
            val periodNs = frames * 1_000_000_000L / sampleRate.coerceAtLeast(1)
            // real-time pacing: one buffer per period; resync after stalls instead of bursting
            val now = System.nanoTime()
            if (next == 0L || now - next > 200_000_000L) next = now
            else if (next > now) { var t = next - now; while (t > 0) { LockSupport.parkNanos(t); t = next - System.nanoTime() } }
            next += periodNs
            if (audioFormat != AudioFormat.ENCODING_PCM_16BIT) return captureTimeNs
            if (shorts.size < frames * ch) shorts = ShortArray(frames * ch)
            feeder.fill(shorts, frames, ch, sampleRate)
            if (buffer !== lastBuf) {
                lastBuf = buffer
                val d = buffer.duplicate()
                (d as java.nio.Buffer).clear()   // via Buffer: ByteBuffer.clear() is covariant only on newer APIs
                view = d.order(ByteOrder.nativeOrder()).asShortBuffer()
            }
            val v = view!!
            (v as java.nio.Buffer).clear()
            v.put(shorts, 0, frames * ch)
            return captureTimeNs
        }
    }

    companion object {
        private const val TAG = "PartyAudio"
        @Volatile private var initialized = false

        fun ensureInitialized(context: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
                initialized = true
            }
        }

        /** The device's native output rate (what the engine renders at, see ARCHITECTURE.md). */
        fun deviceRate(context: Context): Int {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            return am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in 8000..192000 } ?: 48000
        }
    }
}
