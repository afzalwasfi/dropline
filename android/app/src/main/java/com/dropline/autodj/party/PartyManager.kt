package com.dropline.autodj.party

import android.content.Context
import android.util.Log
import com.dropline.autodj.state.ChatLine
import com.dropline.autodj.state.PartyApi
import com.dropline.autodj.state.PartyMeta
import com.dropline.autodj.state.PartyUi
import com.dropline.autodj.state.RequestHandler
import com.dropline.core.engine.MixEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.webrtc.AudioTrack
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Listen Together for the native app — interoperable with the web version in both directions
 * (web/party.js + web/listen.html): same PeerJS cloud signalling, same session codes and ids
 * (`dropline-live-<CODE>`), same data messages (BinaryPack), same relay tree, same hi-fi Opus SDP.
 *
 * HOST: streams the engine's master output (post-limiter tap) to listeners over WebRTC without
 * using the microphone (see [PartyAudio]) and runs the relay tree ([RelayTree], port of PartyHost).
 * LISTENER: plays the host's (or a relay's) stream through WebRTC playout and exposes [meta].
 * Native listeners don't relay: they say `hello {canRelay:false}`, never send `playing` (so even
 * already-deployed web hosts never pick them as parents) and answer any `feed` with `feedfail`.
 *
 * All session state lives on one private thread; public methods are thread-safe and return at once.
 */
class PartyManager(context: Context, private val engine: () -> MixEngine?, scope: CoroutineScope) : PartyApi {
    private val app = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "listen-together").apply { isDaemon = true } }
    /** WebRTC / OkHttp callbacks hop onto the party thread through this (ignored once released). */
    private val exec = java.util.concurrent.Executor { r -> try { executor.execute(r) } catch (_: java.util.concurrent.RejectedExecutionException) { } }
    private val scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + exec.asCoroutineDispatcher())
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // the signalling socket is long-lived (PeerJS heartbeats every 5 s)
        .build()

    private val _state = MutableStateFlow(PartyUi())
    override val state: StateFlow<PartyUi> = _state.asStateFlow()

    private val _meta = MutableStateFlow<PartyMeta?>(null)
    /** Now-playing info received while listening (PartyUi has no field for it yet; also folded into PartyUi.status). */
    val meta: StateFlow<PartyMeta?> = _meta.asStateFlow()

    private var host: HostSession? = null
    private var listener: ListenerSession? = null
    private var lastMeta: PartyMeta? = null
    private var listenVolume = 1f
    @Volatile private var released = false

    // chat + song requests (docs/listen-together-chat.md). Party thread only.
    private var wishedName = ""                              // the name I asked for (persisted by the controller)
    private var myName = ""                                  // listener: my name as the host accepted it
    private var chatLines: List<ChatLine> = emptyList()      // listener: received lines; host: the room's history
    private var chatOn = false                               // listener: the host said `chat:true`
    private var reqOn = false                                // listener: the host said `requests:true`
    private var remoteHostName: String? = null
    private var reqStatus: String? = null
    private var reqOk = true
    private var allowRequests = true                         // host: "Allow song requests"
    private var requestHandler: RequestHandler? = null       // host: the controller
    private val seenChat = HashSet<String>()                 // listener: ids already shown (history replays, re-hello)
    private var chatLimit = PartyChat.RateLimiter(PartyChat.CHAT_GAP_MS, PartyChat.CHAT_BURST)
    private var requestLimit = PartyChat.RateLimiter(PartyChat.REQUEST_GAP_MS, 1)

    private fun resetChat() {
        chatLines = emptyList(); chatOn = false; reqOn = false; remoteHostName = null
        reqStatus = null; reqOk = true; seenChat.clear(); myName = ""
        chatLimit = PartyChat.RateLimiter(PartyChat.CHAT_GAP_MS, PartyChat.CHAT_BURST)
        requestLimit = PartyChat.RateLimiter(PartyChat.REQUEST_GAP_MS, 1)
    }

    private fun post(block: () -> Unit) { if (!released) exec.execute { try { block() } catch (e: Exception) { Log.e(TAG, "party", e) } } }
    private fun set(ui: PartyUi) {
        val active = ui.hosting || ui.joining
        _state.value = ui.copy(
            meta = if (ui.joining) _meta.value else null,
            userName = if (ui.joining) myName.ifEmpty { wishedName } else host?.room?.hostName?.takeIf { wishedName.isNotBlank() } ?: wishedName,
            chat = if (active) chatLines else emptyList(),
            chatAvailable = active && (ui.hosting || chatOn),
            requestsAvailable = if (ui.hosting) allowRequests && requestHandler != null else ui.joining && chatOn && reqOn,
            hostName = if (ui.joining) remoteHostName else null,
            requestStatus = if (ui.joining) reqStatus else null,
            requestOk = reqOk,
        )
    }
    /** Run [block] on the party thread after [ms] without relying on the coroutine scope (teardown must survive its cancellation). */
    private fun later(ms: Long, block: () -> Unit) { SCHED.schedule({ exec.execute { try { block() } catch (e: Exception) { Log.e(TAG, "party", e) } } }, ms, TimeUnit.MILLISECONDS) }

    // ---------------------------------------------------------------- PartyApi
    override fun startHost() = post {
        if (host != null) return@post
        listener?.stop(); listener = null
        resetChat()
        val s = HostSession(); host = s; s.start()
    }

    override fun stopHost() = post {
        host?.stop(); host = null
        resetChat()
        if (listener == null) set(PartyUi())
    }

    override fun join(code: String) = post {
        val c = PartyCodes.codeFromInput(code)
        if (c.length != 6) { set(PartyUi(error = "Codes are 6 letters/numbers.")); return@post }
        host?.stop(); host = null
        listener?.stop()
        _meta.value = null
        resetChat()
        val s = ListenerSession(c); listener = s; s.start()
    }

    override fun leave() = post {
        listener?.stop(); listener = null
        _meta.value = null
        resetChat()
        if (host == null) set(PartyUi())
    }

    override fun setMeta(meta: PartyMeta) = post {
        lastMeta = meta
        host?.pushMeta()
    }

    // ---------------------------------------------------------------- chat + requests (PartyApi)
    override fun setUserName(name: String) = post {
        val n = PartyChat.cleanName(name)
        if (n.isEmpty()) return@post
        wishedName = n
        host?.let { it.room.renameHost(n); it.pushMeta(); it.publish() }   // renameHost keeps it different from every listener's name
        listener?.rename(n)
        if (host == null && listener == null) set(_state.value)             // no session: just refresh the name the UI shows
    }

    override fun sendChat(text: String) = post {
        val t = PartyChat.cleanText(text)
        if (t.isEmpty()) return@post
        val h = host
        if (h != null) { h.room.hostSay(t); return@post }
        val l = listener ?: return@post
        if (chatOn && chatLimit.tryAcquire(System.currentTimeMillis())) l.send(PartyMessages.chat(t))
    }

    override fun sendRequest(query: String) = post {
        if (listener == null) return@post
        val check = PartyChat.checkQuery(query)
        val q = check.query
        if (q == null) { reqOk = false; reqStatus = check.error; listener?.refresh(); return@post }
        if (!reqOn) { reqOk = false; reqStatus = "The host isn't taking song requests right now."; listener?.refresh(); return@post }
        if (!requestLimit.tryAcquire(System.currentTimeMillis())) { reqOk = false; reqStatus = "Slow down — one request every 8 seconds."; listener?.refresh(); return@post }
        reqOk = true; reqStatus = "Sending…"
        listener?.send(PartyMessages.request(q))
        listener?.refresh()
    }

    override fun setAllowRequests(allow: Boolean) = post {
        allowRequests = allow
        host?.let { it.room.allowRequests = allow; it.pushMeta(); it.publish() }
    }

    override fun setRequestHandler(handler: RequestHandler?) = post {
        requestHandler = handler
        host?.installHandler()
    }

    override fun postSystemChat(text: String) = post { host?.room?.system(text) }

    override fun release() {
        post {
            host?.stop(); host = null
            listener?.stop(); listener = null
            released = true
            later(1000) { executor.shutdown() }              // let the hosts' "end" messages and teardown run
        }
    }

    /** Listener volume 0..1 (WebRTC playout gain). */
    override fun setListenVolume(v: Float) = post { listenVolume = v.coerceIn(0f, 1f); listener?.applyVolume() }

    // ---------------------------------------------------------------- host
    private inner class HostSession : RelayTree.Out, HostChatRoom.Out, RtcPeer.Events {
        private val ring = PcmRing(192_000)                 // ~4 s at 48 kHz (latency is trimmed by the feeder)
        private val feeder = PcmFeeder(ring)
        private val tree = RelayTree(this)
        val room = HostChatRoom(this)
        private var audio: PartyAudio? = null
        private var peer: RtcPeer? = null
        private val dataConns = HashMap<String, RtcPeer.DataConn>()
        private val calls = HashMap<String, RtcPeer.MediaConn>()
        private var attached: MixEngine? = null
        private val tap: (FloatArray, Int) -> Unit = { buf, frames -> ring.write(buf, frames) } // engine audio thread: copy only
        private var job: Job? = null
        private var closed = false
        private var serverDown = false

        /** Wrap the controller's handler so its (any-thread) reply lands back on the party thread. */
        fun installHandler() {
            val h = requestHandler
            room.requestHandler = if (h == null) null else RequestHandler { from, q, reply ->
                h.onRequest(from, q) { r -> post { reply(r) } }
            }
        }

        fun start() {
            room.hostName = wishedName.ifBlank { "Host" }
            room.allowRequests = allowRequests
            installHandler()
            set(PartyUi(hosting = true, status = "Starting…"))
            job = scope.launch {
                try {
                    val rate = engine()?.sampleRate ?: PartyAudio.deviceRate(app)
                    ring.sourceRate = rate
                    val a = PartyAudio(app, feeder, rate)
                    audio = a
                    attachEngine()
                    var lastErr: Exception? = null
                    for (i in 0 until 5) {
                        val code = PartyCodes.makeCode()
                        val p = RtcPeer(a.factory, http, exec, scope, this@HostSession)
                        try { p.open(PartyCodes.peerId(code)); peer = p; tree.code = code; break }
                        catch (e: RtcPeer.PeerError) { p.destroy(); lastErr = e; if (e.type != "unavailable-id") break }
                        catch (e: Throwable) { p.destroy(); throw e }   // cancelled while connecting: don't leak the socket
                    }
                    if (closed) return@launch
                    if (peer == null) { fail("Could not start: ${lastErr?.message ?: "no connection"}. Check your internet connection."); return@launch }
                    pushMeta()
                    publish()
                    Log.i(TAG, "hosting ${tree.code} at $rate Hz")
                    var ticks = 0
                    while (isActive && !closed) {
                        delay(500)
                        attachEngine()
                        if (++ticks % 20 == 0) pushMeta()      // like the web host's 10 s meta refresh
                        publish()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Throwable) { Log.e(TAG, "host failed", e); fail("Could not start: ${e.message ?: e.javaClass.simpleName}") }
            }
        }

        private fun attachEngine() {
            val e = engine()
            if (e === attached) return
            attached?.let { try { it.removeOutputTap(tap) } catch (_: Exception) {} }
            attached = e
            if (e != null) { ring.sourceRate = e.sampleRate; e.addOutputTap(tap) }
        }

        fun publish() {
            if (closed || host !== this) return
            chatLines = room.lines
            val code = tree.code.takeIf { peer != null }
            val err = audio?.captureError
            val status = when {
                code == null -> "Starting…"
                serverDown -> "Reconnecting to the session server…"
                err != null -> "Audio capture problem: $err"
                attached == null -> "Live — press Start to play music"
                else -> "Live"
            }
            set(PartyUi(hosting = true, code = code, shareUrl = code?.let { PartyCodes.shareUrl(it) }, listeners = tree.count, status = status))
        }

        private fun fail(msg: String) {
            if (host === this) { host = null; set(PartyUi(error = msg)) }
            teardown()
        }

        fun pushMeta() {
            val m = lastMeta ?: PartyMeta(title = "Waiting for the first track…")
            if (peer != null) tree.setMeta(LinkedHashMap(PartyMessages.metaFields(m)).apply { putAll(PartyMessages.hostFlags(room.requestsOpen, room.hostName)) })
        }

        // RelayTree.Out
        override fun callFromHost(id: String) {
            val p = peer ?: return
            val a = audio ?: return
            calls.remove(id)?.close()
            val c = p.call(id, a.mixTrack())
            calls[id] = c
            c.onClose = { if (calls[id] === c) calls.remove(id) }
        }
        override fun closeCall(id: String) { calls.remove(id)?.close() }
        override fun send(id: String, msg: Map<String, Any?>) { dataConns[id]?.send(msg) }
        override fun changed() = publish()                                  // tree (listener count) and chat room changes

        // RtcPeer.Events
        override fun onConnection(c: RtcPeer.DataConn) {
            if (closed) { c.close(); return }
            c.onOpen = { if (!dataConns.containsKey(c.peer)) dataConns[c.peer] = c }
            c.onData = { m ->
                if (m is Map<*, *>) {
                    @Suppress("UNCHECKED_CAST") val msg = m as Map<String, Any?>
                    if (msg["type"] == "hello") dataConns[c.peer] = c
                    tree.onMessage(c.peer, msg)
                    try { room.onMessage(c.peer, msg) } catch (e: Exception) { Log.w(TAG, "chat message", e) } // never let a bad message hurt the session
                }
            }
            c.onClose = { if (dataConns[c.peer] === c) { dataConns.remove(c.peer); tree.drop(c.peer); room.leave(c.peer) } }
        }
        override fun onCall(c: RtcPeer.MediaConn) { c.close() } // nobody calls the host
        override fun onDisconnected(reason: String) { serverDown = true; publish() }
        override fun onReconnected() { serverDown = false; publish() }

        fun stop() {
            if (closed) return
            closed = true
            tree.end()                                       // {type:'end'} to everyone
            job?.cancel()
            later(300) { teardown() }                        // independent of the (cancellable) coroutine scope
        }

        private fun teardown() {
            closed = true
            attached?.let { try { it.removeOutputTap(tap) } catch (_: Exception) {} }
            attached = null
            calls.clear(); dataConns.clear(); room.clear()
            peer?.destroy(); peer = null                     // closes every PeerConnection
            audio?.release(); audio = null
        }
    }

    // ---------------------------------------------------------------- listener
    private inner class ListenerSession(val code: String) : RtcPeer.Events {
        private var audio: PartyAudio? = null
        private var peer: RtcPeer? = null
        private var hostConn: RtcPeer.DataConn? = null
        private var call: RtcPeer.MediaConn? = null
        private var retries = 0
        private var unopened = 0                             // attempts in a row that never reached the host
        private var closed = false
        private var ended = false
        private var gotStream = false
        private var watchdog: Job? = null
        private var listeners = 0
        private var statusText = "Connecting…"

        fun start() {
            show("Connecting…")
            scope.launch {
                try {
                    val a = PartyAudio(app, null, 48000)
                    audio = a
                    val p = RtcPeer(a.factory, http, exec, scope, this@ListenerSession)
                    peer = p
                    p.open(null)
                    if (closed) return@launch
                    connectHost()
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Throwable) { finish(error = "Could not connect: ${e.message ?: e.javaClass.simpleName}") }
            }
        }

        private fun show(status: String) {
            statusText = status
            if (closed || listener !== this) return
            val m = _meta.value
            set(PartyUi(joining = true, code = code, shareUrl = PartyCodes.shareUrl(code), listeners = listeners,
                status = if (gotStream && m != null) "Live · ${PartyMessages.describe(m)}" else status))
        }

        private fun connectHost() {
            if (closed) return
            val p = peer ?: return
            val c = p.connect(PartyCodes.peerId(code), reliable = true)
            hostConn = c
            var opened = false
            c.onOpen = { opened = true; retries = 0; unopened = 0; hello() }
            c.onData = { m -> if (m is Map<*, *>) onMsg(m) }
            c.onClose = { if (hostConn === c) { if (opened) hostLost() else hostUnreachable() } }
            scope.launch { delay(OPEN_TIMEOUT_MS); if (hostConn === c && !c.open && !c.closed) c.close() } // never opened: retry
        }

        /** No route to the host (web/party.js hostUnreachable): a few tries, then say why instead of "session has ended". */
        private fun hostUnreachable() {
            if (closed || ended) return
            if (++unopened < OPEN_TRIES) {
                show("Still trying to reach the host (attempt ${unopened + 1} of $OPEN_TRIES)…")
                scope.launch { delay(1500); connectHost() }
            } else finish(error = "Could not reach the host. A VPN or a strict network on either side can block the connection. Turn off any VPN on both devices, or try another network, then join again.")
        }

        private fun hostLost() {
            if (closed || ended) return
            show("Lost the host — reconnecting…")
            if (retries++ < 6) scope.launch { delay(2500); connectHost() }
            else finish(status = "The session has ended.")
        }

        private fun hello() {
            hostConn?.send(PartyMessages.hello(canRelay = false, name = wishedName))
            watchdog?.cancel()
            watchdog = scope.launch { delay(12_000); if (!gotStream && !closed) hello() }
        }

        fun send(msg: Map<String, Any?>) { hostConn?.takeIf { it.open }?.send(msg) }
        fun rename(name: String) { if (hostConn?.open == true) send(PartyMessages.rename(name)) }
        fun refresh() = show(statusText)

        private fun addChat(l: ChatLine) {
            if (!seenChat.add(l.id)) return
            if (seenChat.size > PartyChat.KEEP * 4) { seenChat.clear(); seenChat.addAll(chatLines.map { it.id }) }
            chatLines = (chatLines + l).takeLast(PartyChat.KEEP)
        }

        private fun onMsg(m: Map<*, *>) {
            when (m["type"]) {
                "welcome" -> { PartyChat.cleanName(m["name"] as? String).takeIf { it.isNotEmpty() }?.let { myName = it }; show(statusText) }
                "chat" -> { PartyMessages.chatOf(m)?.let { addChat(it) }; show(statusText) }
                "chathist" -> {
                    for (e in (m["msgs"] as? List<*>).orEmpty().take(PartyChat.KEEP)) (e as? Map<*, *>)?.let(PartyMessages::chatOf)?.let { addChat(it) }
                    show(statusText)
                }
                "reqack" -> {
                    reqOk = m["ok"] == true
                    reqStatus = PartyChat.cleanText(m["msg"] as? String).ifEmpty { if (reqOk) "Requested." else "The host couldn't add that." }
                    show(statusText)
                }
                "assign" -> show(if (m["parent"] == "host") "Joining…" else "Joining via another listener…")
                "feed" -> (m["child"] as? String)?.let { hostConn?.send(PartyMessages.feedfail(it)) } // we don't relay
                "meta" -> {
                    chatOn = m["chat"] == true
                    reqOn = m["requests"] == true
                    remoteHostName = PartyChat.cleanName(m["hostName"] as? String).ifEmpty { null }
                    (m["listeners"] as? Number)?.let { listeners = it.toInt() }
                    _meta.value = PartyMessages.metaOf(m)
                    show(statusText)
                    _state.value = _state.value.copy(meta = _meta.value)
                }
                "count" -> { (m["listeners"] as? Number)?.let { listeners = it.toInt() }; show(statusText) }
                "end" -> { ended = true; finish(status = "The host ended the session.") }
            }
        }

        // RtcPeer.Events
        override fun onCall(c: RtcPeer.MediaConn) {
            if (closed) { c.close(); return }
            c.answerCall()
            gotStream = false
            val old = call
            if (old != null && old !== c) scope.launch { delay(1500); old.close() }
            call = c
            c.onTrack = { t ->
                if (call === c) {
                    old?.remoteTrack?.setEnabled(false)       // don't play two streams during a re-parent
                    gotStream = true
                    watchdog?.cancel()
                    applyVolume(t)
                    show("Live")
                }
            }
            c.onClose = { lost(c) }
        }

        override fun onPeerUnavailable(peerId: String) {
            if (peerId == PartyCodes.peerId(code) && !gotStream) finish(error = "No session with that code (or it has ended).")
        }

        private fun lost(c: RtcPeer.MediaConn) {
            if (call !== c || closed || ended) return
            call = null; gotStream = false
            show("Stream dropped — reconnecting…")
            scope.launch { delay(800); if (!closed) hello() }
        }

        fun applyVolume(t: AudioTrack? = call?.remoteTrack) { try { t?.setVolume(listenVolume.toDouble()) /* WebRTC gain 0..10, 1 = unity */ } catch (_: Exception) {} }

        private fun finish(status: String? = null, error: String? = null) {
            val mine = listener === this
            stop()
            if (mine) { listener = null; _meta.value = null; set(PartyUi(status = status, error = error)) }
        }

        fun stop() {
            if (closed) return
            closed = true
            watchdog?.cancel()
            peer?.destroy(); peer = null
            hostConn = null; call = null
            audio?.release(); audio = null
        }
    }

    companion object {
        private const val TAG = "PartyManager"
        private const val OPEN_TIMEOUT_MS = 15_000L          // same limits as web/party.js
        private const val OPEN_TRIES = 3
        private val SCHED = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "listen-together-timer").apply { isDaemon = true } }
    }
}
