package com.dropline.autodj.playback

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.dropline.autodj.audio.AudioOutput
import com.dropline.autodj.audio.EngineFactory
import com.dropline.autodj.data.EngineHost
import com.dropline.autodj.data.TransportListener
import com.dropline.core.engine.EngineHooks
import com.dropline.core.engine.MixEngine
import com.google.common.util.concurrent.ListenableFuture

/**
 * Android side of the transport: AudioTrack output, audio focus (pause on loss, pause+resume on
 * transient loss, duck on can-duck), ACTION_AUDIO_BECOMING_NOISY -> pause, wake/wifi locks while
 * playing (screen-off playback and downloads), and binding the Media3 [PlaybackService] (which
 * shows the media notification / lock-screen controls and goes foreground while playing).
 */
class AndroidEngineHost(context: Context) : EngineHost {
    private val app = context.applicationContext
    private val output = AudioOutput(app)
    override val outputRate: Int get() = output.sampleRate
    private val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var listener: TransportListener? = null
    private var playing = false
    private var focusRequest: AudioFocusRequestCompat? = null
    private var resumeOnGain = false
    private var noisyRegistered = false
    private var sessionFuture: ListenableFuture<MediaController>? = null

    private val wakeLock = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DropLine:mix").apply { setReferenceCounted(false) }
    @Suppress("DEPRECATION")
    private val wifiLock = (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
        ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DropLine:downloads")?.apply { setReferenceCounted(false) }

    override fun createEngine(hooks: EngineHooks): MixEngine {
        val e = EngineFactory.create(output.sampleRate, hooks)
        output.start(e)
        return e
    }

    override fun onTransport(playing: Boolean, listener: TransportListener) {
        this.listener = listener
        main.post { apply(playing) }
    }

    private fun apply(play: Boolean) {
        playing = play
        if (play) {
            connectSession()
            requestFocus()
            registerNoisy()
            runCatching { wakeLock.acquire(6 * 60 * 60 * 1000L) }
            runCatching { wifiLock?.acquire() }
        } else {
            if (!resumeOnGain) abandonFocus()
            unregisterNoisy()
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
        }
    }

    // ------------------------------------------------------------------ audio focus
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val l = listener ?: return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnGain = false; l.setDucked(false); l.setPlaying(false) }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (playing) { resumeOnGain = true; l.setInterrupted(true) }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> l.setDucked(true)
            AudioManager.AUDIOFOCUS_GAIN -> {
                l.setDucked(false)
                if (resumeOnGain) { resumeOnGain = false; l.setInterrupted(false) }
            }
        }
    }

    private fun requestFocus() {
        resumeOnGain = false
        val req = focusRequest ?: AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributesCompat.Builder().setUsage(AudioAttributesCompat.USAGE_MEDIA).setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(focusListener, main)
            .setWillPauseWhenDucked(false)
            .build().also { focusRequest = it }
        val r = AudioManagerCompat.requestAudioFocus(am, req)
        if (r == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            Log.w("DropLine", "audio focus denied (call in progress?)")
            listener?.setPlaying(false)
        }
    }

    private fun abandonFocus() {
        focusRequest?.let { AudioManagerCompat.abandonAudioFocusRequest(am, it) }
    }

    // ------------------------------------------------------------------ headphones unplugged
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) listener?.setPlaying(false)
        }
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        ContextCompat.registerReceiver(app, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        noisyRegistered = true
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        runCatching { app.unregisterReceiver(noisyReceiver) }
        noisyRegistered = false
    }

    // ------------------------------------------------------------------ media session
    /** Binding a controller creates the PlaybackService + session; Media3 then goes foreground while playing. */
    private fun connectSession() {
        if (sessionFuture != null) return
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        sessionFuture = MediaController.Builder(app, token).buildAsync()
    }

    override fun release() {
        main.post {
            apply(false)
            abandonFocus()
            sessionFuture?.let { MediaController.releaseFuture(it) }
            sessionFuture = null
        }
        output.release()
    }
}
