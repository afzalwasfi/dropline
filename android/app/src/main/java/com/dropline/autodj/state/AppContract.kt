package com.dropline.autodj.state

import com.dropline.core.engine.CustomVibe
import com.dropline.core.engine.EngineSnapshot
import com.dropline.core.engine.Settings
import com.dropline.core.engine.SkipResult
import com.dropline.core.engine.Style
import kotlinx.coroutines.flow.StateFlow

/*
 * CONTRACT between the Compose UI (package com.dropline.autodj.ui) and the app/platform layer
 * (packages data, playback, youtube, decode, audio). The UI only talks to [DropLineController]
 * and renders [AppState]. Do not change without updating android/ARCHITECTURE.md and both sides.
 */

enum class ItemStatus { RESOLVING, QUEUED, DOWNLOADING, DECODING, ANALYZING, READY, NEXT, PLAYING, PLAYED, ERROR }

data class QueueItem(
    val uid: Long,
    val title: String,
    val artist: String,
    val thumbnailUrl: String?,        // YouTube hqdefault, or null for local files
    val durationSec: Double?,
    val status: ItemStatus,
    val progress: Float?,             // 0..1 while downloading, else null
    val bpm: Double?,
    val camelot: String?,
    val keyName: String?,
    val energy: Double?,              // 0..1
    val matchPct: Int?,               // fit with the playing track (smart order), null if n/a
    val pinned: Boolean,              // "play next"
    val error: String?,
)

data class LogLine(val timeMs: Long, val text: String, val isError: Boolean = false)

data class AppState(
    val queue: List<QueueItem> = emptyList(),
    val settings: Settings = Settings(),
    val replay: Boolean = true,                   // "Never stop"
    val engine: EngineSnapshot? = null,           // null until the engine exists (first Start)
    val nowPlaying: QueueItem? = null,
    val upNext: QueueItem? = null,
    val transition: TransitionUi? = null,
    val statusText: String = "Add music, then press Start",
    val log: List<LogLine> = emptyList(),         // newest first, capped
    val party: PartyUi = PartyUi(),
    val volume: Float = 0.9f,                     // saved output volume 0..1
    val mixDetail: String? = null,                // mix-card line when no transition is planned
)

/** Human-readable view of the current/next transition for the mix card. */
data class TransitionUi(
    val label: String,                // "Beatmatched 8-bar blend + bass swap"
    val detail: String,               // "8A → 9A ✓ harmonic · 128.0 BPM locked"
    val phase: Phase,
    val secondsToStart: Double?,      // while WAITING
    val progress: Float,              // 0..1 across the transition
) { enum class Phase { WAITING, BLENDING, SWAPPED } }

data class PartyUi(
    val hosting: Boolean = false,
    val code: String? = null,
    val shareUrl: String? = null,
    val listeners: Int = 0,
    val joining: Boolean = false,
    val status: String? = null,
    val error: String? = null,
    val meta: PartyMeta? = null,      // what the host is playing (while joined as a listener)
    // ---- chat + song requests (docs/listen-together-chat.md) ----
    val chat: List<ChatLine> = emptyList(),   // newest last, capped (PartyChat.KEEP)
    val chatAvailable: Boolean = false,       // hosting: always; joined: the host said `chat:true`
    val requestsAvailable: Boolean = false,   // hosting: "Allow song requests" is on; joined: the host said `requests:true`
    val userName: String = "",                // my name as the host accepted it (hosting: my host name); "" = not known yet
    val hostName: String? = null,             // the host's name (while joined)
    val requestStatus: String? = null,        // answer to my last song request (`reqack`), or why it was not sent
    val requestOk: Boolean = true,
)

/** One line of the Listen Together chat. [host] = written by the host, [system] = join / leave / request notice. */
data class ChatLine(
    val id: String,
    val name: String,
    val text: String,
    val timeMs: Long,
    val host: Boolean = false,
    val system: Boolean = false,
)

/** Outcome of a song request the host app handled. [title] is the song that was queued (when [ok]). */
data class RequestResult(val ok: Boolean, val message: String, val title: String? = null)

/**
 * Host side of song requests: Listen Together has already validated and rate-limited [query] (a plain song name).
 * Resolve it, queue it as the next song and call [reply] exactly once (from any thread).
 */
fun interface RequestHandler {
    fun onRequest(from: String, query: String, reply: (RequestResult) -> Unit)
}

interface DropLineController {
    val state: StateFlow<AppState>
    /** Lightweight per-frame data for waveforms / visualiser (pull from the UI's frame loop). */
    fun engineSnapshot(): EngineSnapshot?
    fun spectrum(): FloatArray?

    // transport
    fun playPause()
    fun skip(): SkipResult
    fun mixNow(): Boolean
    fun setVolume(v: Float)

    // adding music
    fun addText(text: String)                         // YouTube links / playlist links / song names, one per line
    fun addLocalFiles(uris: List<String>)             // content:// uris from the system picker

    // queue
    fun remove(uid: Long)
    fun togglePin(uid: Long)
    fun clearPlayed()
    fun pickAnotherNext()                             // re-roll the planned next track

    // settings
    fun setStyle(style: Style)
    /** Custom vibe: new settings (saved at once; the planned mix follows shortly after the last change). */
    fun setCustom(vibe: CustomVibe)
    fun setOption(smart: Boolean? = null, harmonic: Boolean? = null, fx: Boolean? = null, replay: Boolean? = null, shuffle: Boolean? = null)

    // Listen Together
    fun startParty()
    fun stopParty()
    fun joinParty(code: String)
    fun leaveParty()

    // Listen Together chat + song requests (no-ops by default so older fakes keep compiling)
    fun sendChat(text: String) {}
    /** Listener: ask the host for a song by NAME (never a link). Host: ignored. */
    fun sendRequest(query: String) {}
    /** My display name (persisted); also sent to the host / used as the host's own name. */
    fun setUserName(name: String) {}
    /** Host: accept song requests from listeners (on by default each session). */
    fun setAllowRequests(allow: Boolean) {}
}

/** Now-playing info sent to Listen Together listeners (same fields the web host sends). */
data class PartyMeta(
    val title: String,
    val channel: String = "",
    val ytId: String? = null,
    val bpm: Double? = null,
    val key: String? = null,          // Camelot, e.g. "8A"
    val keyName: String? = null,
    val next: String? = null,
    val mix: String? = null,          // next transition label
)

/**
 * Listen Together (implemented by `com.dropline.autodj.party.PartyManager(context, engine: () -> MixEngine?, scope)`).
 * The controller delegates its party methods here and mirrors [state] into [AppState.party].
 */
interface PartyApi {
    val state: StateFlow<PartyUi>
    fun startHost()
    fun stopHost()
    fun join(code: String)
    fun leave()
    fun setMeta(meta: PartyMeta)
    fun sendChat(text: String) {}
    fun sendRequest(query: String) {}
    fun setUserName(name: String) {}
    fun setAllowRequests(allow: Boolean) {}
    /** Host: who handles validated song requests (the controller). */
    fun setRequestHandler(handler: RequestHandler?) {}
    /** Host: a system line in the chat (e.g. "x requested …"). */
    fun postSystemChat(text: String) {}
    /** Volume of the stream heard while joined as a listener, 0..1. */
    fun setListenVolume(v: Float) {}
    fun release()
}
