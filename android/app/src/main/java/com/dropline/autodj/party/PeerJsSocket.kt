package com.dropline.autodj.party

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * WebSocket to the PeerJS cloud server (port of PeerJS's `Socket` class): opens
 * `wss://0.peerjs.com/peerjs?key=peerjs&id=..&token=..&version=1.5.4`, sends {"type":"HEARTBEAT"}
 * every 5 s, delivers parsed server messages. Callbacks arrive on OkHttp threads; the owner hops
 * them onto its own thread.
 */
internal class PeerJsSocket(private val client: OkHttpClient, private val listener: Listener) {
    interface Listener {
        fun onMessage(msg: PeerJsProtocol.ServerMessage)
        /** Socket closed or failed (not called after [close]). */
        fun onClosed(reason: String)
    }

    @Volatile private var ws: WebSocket? = null
    @Volatile private var closedByUs = false
    private var heartbeat: java.util.concurrent.ScheduledFuture<*>? = null

    fun open(id: String, token: String) {
        closedByUs = false
        val req = Request.Builder().url(PeerJsProtocol.socketUrl(id, token)).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                heartbeat?.cancel(false)
                heartbeat = TIMER.scheduleWithFixedDelay({ if (ws === webSocket) webSocket.send(PeerJsProtocol.heartbeat()) },
                    PeerJsProtocol.HEARTBEAT_MS, PeerJsProtocol.HEARTBEAT_MS, TimeUnit.MILLISECONDS)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                PeerJsProtocol.parse(text)?.let { listener.onMessage(it) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); gone(webSocket, "closed ($code)") }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = gone(webSocket, "closed ($code)")
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = gone(webSocket, t.message ?: t.javaClass.simpleName)
        })
    }

    private fun gone(webSocket: WebSocket, reason: String) {
        if (webSocket !== ws) return
        ws = null
        heartbeat?.cancel(false); heartbeat = null
        if (!closedByUs) listener.onClosed(reason)
    }

    val isOpen: Boolean get() = ws != null

    fun send(text: String): Boolean = ws?.send(text) ?: false

    fun close() {
        closedByUs = true
        heartbeat?.cancel(false); heartbeat = null
        val w = ws; ws = null
        try { w?.close(1000, null) } catch (_: Exception) { }
    }

    companion object {
        private val TIMER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "peerjs-heartbeat").apply { isDaemon = true } }

        /** GET /peerjs/id — a fresh random peer id from the server (what `new Peer()` does). */
        @Throws(IOException::class)
        fun retrieveId(client: OkHttpClient): String {
            val url = PeerJsProtocol.idUrl(System.currentTimeMillis(), Math.random())
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (r.code != 200) throw IOException("Could not get an ID from the server (HTTP ${r.code})")
                val id = r.body?.string()?.trim().orEmpty()
                if (id.isEmpty()) throw IOException("Could not get an ID from the server")
                return id
            }
        }
    }
}
