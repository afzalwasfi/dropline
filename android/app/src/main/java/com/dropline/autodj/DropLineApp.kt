package com.dropline.autodj

import android.app.Application
import com.dropline.autodj.data.AndroidTrackSource
import com.dropline.autodj.data.AnalysisCache
import com.dropline.autodj.data.AudioCache
import com.dropline.autodj.data.DropLineControllerImpl
import com.dropline.autodj.data.JsonStore
import com.dropline.autodj.data.AndroidPartyFactory
import com.dropline.autodj.decode.TrackDecoder
import com.dropline.autodj.playback.AndroidEngineHost
import com.dropline.autodj.state.DropLineController
import com.dropline.autodj.youtube.ChaquopyBridge
import com.dropline.autodj.youtube.YouTube
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class DropLineApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ytBridge by lazy { ChaquopyBridge(this) }
    private val audioCache by lazy { AudioCache(File(cacheDir, "audio")) }

    /** The UI's entry point: `(application as DropLineApp).controller`. */
    val controller: DropLineController by lazy {
        DropLineControllerImpl(
            source = AndroidTrackSource(this, YouTube(ytBridge), TrackDecoder(this), AnalysisCache(File(filesDir, "analysis")), audioCache),
            store = JsonStore(filesDir),
            host = AndroidEngineHost(this),
            partyFactory = AndroidPartyFactory(this),
            scope = appScope,
        )
    }

    internal val controllerImpl: DropLineControllerImpl get() = controller as DropLineControllerImpl

    override fun onCreate() {
        super.onCreate()
        appScope.launch(Dispatchers.IO) {
            runCatching { audioCache.dir.mkdirs(); audioCache.prune() }
            // Start Python + import yt-dlp in the background (it takes a few seconds on a phone),
            // after the first frames are drawn, so the first YouTube lookup is quick.
            delay(2500)
            runCatching { ytBridge.warmUp() }
        }
    }
}
