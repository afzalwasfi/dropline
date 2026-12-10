package com.dropline.autodj.playback

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.dropline.autodj.DropLineApp

/**
 * Media3 session service (foregroundServiceType="mediaPlayback"): the system media notification,
 * lock-screen controls and headset / Bluetooth buttons. Media3 promotes it to a foreground service
 * while the [EnginePlayer] is playing, which keeps the mix running with the screen off.
 * It is bound by [AndroidEngineHost] on the first Start.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val app = application as DropLineApp
        val player = EnginePlayer(app.controllerImpl, mainLooper)
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent().setClassName(this, "com.dropline.autodj.MainActivity")
        launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, player).setId("dropline").setSessionActivity(pi).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady) stopSelf()
    }

    override fun onDestroy() {
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
