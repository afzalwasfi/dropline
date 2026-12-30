package com.dropline.autodj.data

import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.PartyApi
import com.dropline.autodj.youtube.YtItem
import com.dropline.core.engine.CustomVibe
import com.dropline.core.engine.EngineHooks
import com.dropline.core.engine.MixEngine
import com.dropline.core.model.Analysis
import com.dropline.core.model.Pcm
import com.dropline.core.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.serialization.Serializable

/*
 * Ports between the (Android-free) controller and the platform. The Android implementations live
 * in AndroidPorts.kt; the JVM tests use fakes. This keeps the whole queue/engine wiring testable
 * on the PC with the PassthroughEngine / DropLineEngine.
 */

/** What to prepare (a snapshot of an [Item]'s source, safe to use outside the lock). */
data class PrepareRequest(val uid: Long, val kind: Kind, val ytId: String?, val uri: String?, val size: Long?, val cacheKey: String?)

data class LocalFileInfo(val uri: String, val title: String, val size: Long?, val mime: String?)

interface TrackSource {
    /** YouTube links / playlists / search text -> videos. Throws with a user-friendly message. */
    suspend fun resolve(query: String): List<YtItem>
    /** Cached analysis, or download + decode + analyse. [onStage] reports DOWNLOADING(progress) / DECODING / ANALYZING. */
    suspend fun prepare(req: PrepareRequest, onStage: (ItemStatus, Float?) -> Unit): Analysis
    /** Decode to stereo PCM at [sampleRate] (re-downloading YouTube audio if the cache was pruned). */
    suspend fun loadPcm(track: Track, sampleRate: Int): Pcm
    /** Display name / size of a picked file; takes the persistable read permission. Null if unreadable. */
    suspend fun describeLocal(uri: String): LocalFileInfo?
}

@Serializable
data class SavedSettings(
    val style: String = "hooks",
    val smart: Boolean = true,
    val harmonic: Boolean = true,
    val fx: Boolean = true,
    val replay: Boolean = true,
    val volume: Float = 0.9f,
    val shuffle: Boolean = true,
    val custom: CustomVibe? = null,       // the Custom vibe's own settings; null = never opened
)

@Serializable
data class SavedItem(
    val kind: String,                 // "yt" | "file"
    val ytId: String? = null,
    val uri: String? = null,
    val size: Long? = null,
    val title: String,
    val channel: String = "",
    val duration: Double? = null,
)

interface Store {
    fun loadSettings(): SavedSettings?
    fun saveSettings(s: SavedSettings)
    fun loadQueue(): List<SavedItem>
    fun saveQueue(items: List<SavedItem>)
    /** The Listen Together username (null = none chosen yet). */
    fun loadUserName(): String? = null
    fun saveUserName(name: String) {}
}

/** Called back by the host for system-initiated transport changes (audio focus, noisy, media buttons). */
interface TransportListener {
    fun setPlaying(play: Boolean)
    fun setDucked(ducked: Boolean)
    /** Short audio-focus loss (call, voice assistant): pause now, resume when it ends. */
    fun setInterrupted(interrupted: Boolean) = setPlaying(!interrupted)
}

interface EngineHost {
    /** Create the engine at the output rate and start feeding the audio output from it. */
    fun createEngine(hooks: EngineHooks): MixEngine
    /** Playing state changed (audio focus, media session, wake locks). */
    fun onTransport(playing: Boolean, listener: TransportListener)
    fun release()
    /** Output sample rate, known before the engine exists (lets the first track be decoded ahead of Start). */
    val outputRate: Int? get() = null
}

fun interface PartyFactory {
    fun create(engine: () -> MixEngine?, scope: CoroutineScope): PartyApi
}

/** web decodedCache: decoded PCM of at most [max] tracks (a re-planned mix reuses it); concurrent loads are shared. */
class PcmCache(private val scope: CoroutineScope, private val max: Int = 2) {
    private val done = LinkedHashMap<Long, Pcm>()
    private val loading = HashMap<Long, Deferred<Pcm>>()

    suspend fun get(uid: Long, load: suspend () -> Pcm): Pcm {
        val d = synchronized(this) {
            done[uid]?.let { done.remove(uid); done[uid] = it; return it }
            loading.getOrPut(uid) { scope.async { load() } }
        }
        try {
            val pcm = d.await()
            synchronized(this) {
                if (loading[uid] === d) {
                    loading.remove(uid)
                    done[uid] = pcm
                    while (done.size > max) done.remove(done.keys.first())
                }
            }
            return pcm
        } catch (e: Throwable) {
            synchronized(this) { if (loading[uid] === d) loading.remove(uid) }
            throw e
        }
    }

    fun evict(uid: Long) = synchronized(this) { done.remove(uid); loading.remove(uid)?.cancel() ; Unit }
    fun size() = synchronized(this) { done.size }
    fun cachedUids(): Set<Long> = synchronized(this) { done.keys.toSet() }
}
