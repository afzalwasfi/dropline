package com.dropline.autodj.party

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.webrtc.AudioTrack
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A PeerJS 1.5.4-compatible peer on top of native libwebrtc (port of PeerJS's Peer, Negotiator,
 * MediaConnection and DataConnection — see [PeerJsProtocol] for the wire format).
 *
 * Threading: every method must be called on [exec] (a single thread); WebRTC and OkHttp callbacks
 * are hopped onto it. [scope] must dispatch on [exec] too.
 */
internal class RtcPeer(
    private val factory: PeerConnectionFactory,
    private val http: OkHttpClient,
    private val exec: Executor,
    private val scope: CoroutineScope,
    private val events: Events,
) {
    interface Events {
        fun onConnection(c: DataConn) {}
        fun onCall(c: MediaConn) {}
        /** EXPIRE: a message to [peerId] could not be delivered (no such peer). */
        fun onPeerUnavailable(peerId: String) {}
        /** Lost the signalling server (P2P links keep running); reconnecting automatically. */
        fun onDisconnected(reason: String) {}
        fun onReconnected() {}
    }

    class PeerError(val type: String, msg: String) : Exception(msg)

    var id: String? = null; private set
    private val token = PartyCodes.randomToken()
    private val conns = LinkedHashMap<String, Conn>()                       // by connectionId
    private val lost = HashMap<String, MutableList<PeerJsProtocol.ServerMessage>>()
    private var openWaiter: CompletableDeferred<Unit>? = null
    private var reconnectJob: Job? = null
    private var reconnectDelay = 1000L
    var destroyed = false; private set
    val connected: Boolean get() = socket.isOpen && openWaiter?.isCompleted == true

    private val socket = PeerJsSocket(http, object : PeerJsSocket.Listener {
        override fun onMessage(msg: PeerJsProtocol.ServerMessage) = exec.execute { handle(msg) }
        override fun onClosed(reason: String) = exec.execute { socketLost(reason) }
    })

    // ------------------------------------------------------------------ server connection
    /** Connects to the server as [wantedId] (or a server-assigned id); throws [PeerError]. */
    suspend fun open(wantedId: String?): String {
        val pid = wantedId ?: try { withContext(Dispatchers.IO) { PeerJsSocket.retrieveId(http) } }
        catch (e: Exception) { throw PeerError("server-error", e.message ?: "Could not get an ID from the server.") }
        id = pid
        val w = CompletableDeferred<Unit>()
        openWaiter = w
        socket.open(pid, token)
        try { withTimeout(15_000) { w.await() } }
        catch (e: kotlinx.coroutines.TimeoutCancellationException) { socket.close(); throw PeerError("network", "Could not reach the session server") }
        reconnectDelay = 1000L
        return pid
    }

    private fun handle(m: PeerJsProtocol.ServerMessage) {
        if (destroyed) return
        if (m.type != PeerJsProtocol.CANDIDATE) Log.i(TAG, "signal ${m.type} from ${m.src ?: "server"} ${m.connectionId ?: ""}")
        when (m.type) {
            PeerJsProtocol.OPEN -> {
                val w = openWaiter
                if (w != null && !w.isCompleted) w.complete(Unit) else { reconnectDelay = 1000L; events.onReconnected() }
            }
            PeerJsProtocol.ID_TAKEN -> abort("unavailable-id", "ID \"$id\" is taken")
            PeerJsProtocol.INVALID_KEY -> abort("invalid-key", "API KEY is invalid")
            PeerJsProtocol.ERROR -> abort("server-error", m.errorMsg ?: "Server error")
            PeerJsProtocol.LEAVE -> m.src?.let { src -> conns.values.filter { it.peer == src }.forEach { it.close() } }
            PeerJsProtocol.EXPIRE -> m.src?.let { events.onPeerUnavailable(it) }
            PeerJsProtocol.OFFER -> onOffer(m)
            else -> {
                val cid = m.connectionId ?: return
                val c = conns[cid]
                if (c != null && c.peer == m.src) c.onSignal(m)
                else lost.getOrPut(cid) { ArrayList() }.add(m)
            }
        }
    }

    private fun abort(type: String, msg: String) {
        val w = openWaiter
        if (w != null && !w.isCompleted) { w.completeExceptionally(PeerError(type, msg)); socket.close(); return }
        Log.w(TAG, "server: $type $msg")
        if (type == "unavailable-id") { socket.close(); scheduleReconnect() } // old socket not yet dropped by the server
    }

    private fun socketLost(reason: String) {
        if (destroyed) return
        val w = openWaiter
        if (w != null && !w.isCompleted) { w.completeExceptionally(PeerError("network", "Could not reach the session server ($reason)")); return }
        events.onDisconnected(reason)
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true || destroyed) return
        reconnectJob = scope.launch {
            delay(reconnectDelay)
            reconnectDelay = (reconnectDelay * 2).coerceAtMost(30_000)
            val pid = id
            if (!destroyed && pid != null && !socket.isOpen) socket.open(pid, token) // same id + token = PeerJS reconnect()
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        reconnectJob?.cancel()
        for (c in conns.values.toList()) c.close()
        conns.clear(); lost.clear()
        socket.close()
    }

    private fun send(text: String) { if (!socket.send(text)) Log.w(TAG, "signalling message not sent (socket down)") }

    // ------------------------------------------------------------------ outgoing connections
    /** `peer.connect(id, {reliable, serialization})` */
    fun connect(peerId: String, reliable: Boolean = true, serialization: String = DataCodec.BINARY): DataConn {
        val cid = "dc_" + PartyCodes.randomToken()
        val c = DataConn(peerId, cid, serialization, reliable)
        c.createPc()
        c.attach(c.pc!!.createDataChannel(cid, DataChannel.Init().apply { ordered = reliable }))
        conns[cid] = c
        c.launchOffer(munge = false) { sdp -> PeerJsProtocol.dataOffer(peerId, sdp, cid, cid, reliable, serialization) }
        return c
    }

    /** `peer.call(id, stream, {sdpTransform: hiFi})` with a single audio track (send-only). */
    fun call(peerId: String, track: MediaStreamTrack): MediaConn {
        val cid = "mc_" + PartyCodes.randomToken()
        val c = MediaConn(peerId, cid)
        c.createPc()
        val pc = c.pc!!
        pc.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(STREAM_ID)))
        // PeerJS's caller also opens a data channel; its closing is how the callee learns the call ended.
        c.attachSignalChannel(pc.createDataChannel(cid, DataChannel.Init().apply { ordered = false }))
        conns[cid] = c
        c.open = true
        c.launchOffer(munge = true) { sdp -> PeerJsProtocol.mediaOffer(peerId, sdp, cid) }
        return c
    }

    // ------------------------------------------------------------------ incoming connections
    private fun onOffer(m: PeerJsProtocol.ServerMessage) {
        val src = m.src ?: return
        val p = m.payload ?: return
        val cid = m.connectionId ?: return
        val offer = PeerJsProtocol.sdpOf(p) ?: return
        conns[cid]?.let { Log.w(TAG, "Offer received for existing Connection ID:$cid"); it.close() }
        val c: Conn = when (m.connectionType) {
            PeerJsProtocol.MEDIA -> MediaConn(src, cid)
            PeerJsProtocol.DATA -> {
                val ser = (p["serialization"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: DataCodec.BINARY
                val rel = (p["reliable"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
                DataConn(src, cid, if (DataCodec.isKnown(ser)) (if (ser == "default") DataCodec.BINARY else ser) else DataCodec.BINARY, rel)
            }
            else -> { Log.w(TAG, "Received malformed connection type:${m.connectionType}"); return }
        }
        c.remoteOffer = offer
        try { c.createPc() } catch (e: Exception) { Log.e(TAG, "createPeerConnection failed", e); return }
        conns[cid] = c
        lost.remove(cid)?.forEach { c.onSignal(it) }
        when (c) {
            is DataConn -> { events.onConnection(c); c.answer() }   // PeerJS data connections answer immediately
            is MediaConn -> events.onCall(c)                          // the app calls answer()
        }
    }

    // ------------------------------------------------------------------ connections
    abstract inner class Conn(val peer: String, val connectionId: String, val type: String) {
        var pc: PeerConnection? = null
        var closed = false; private set
        internal var remoteOffer: PeerJsProtocol.Sdp? = null
        private var remoteSet = false
        private val pendingCandidates = ArrayList<IceCandidate>()
        var onClose: (() -> Unit)? = null

        fun createPc() {
            pc = factory.createPeerConnection(rtcConfig(), observer) ?: throw IllegalStateException("createPeerConnection returned null")
        }

        private val observer = object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) = exec.execute {
                if (!closed) send(PeerJsProtocol.candidate(peer, PeerJsProtocol.Candidate(c.sdp, c.sdpMid, c.sdpMLineIndex), type, connectionId))
            }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) = exec.execute {
                if (closed) return@execute
                Log.i(TAG, "$connectionId ice $s")
                if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.CLOSED) {
                    Log.i(TAG, "$connectionId ice $s -> closing"); close()
                }
            }
            override fun onDataChannel(dc: DataChannel) = exec.execute { if (closed) dc.dispose() else onRemoteDataChannel(dc) }
            override fun onTrack(t: RtpTransceiver) {
                val track = t.receiver?.track()
                exec.execute { if (!closed && track != null) onRemoteTrack(track) }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onSelectedCandidatePairChanged(e: CandidatePairChangeEvent) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
        }

        protected open fun onRemoteDataChannel(dc: DataChannel) { dc.dispose() }
        protected open fun onRemoteTrack(track: MediaStreamTrack) {}

        fun onSignal(m: PeerJsProtocol.ServerMessage) {
            if (closed) return
            when (m.type) {
                PeerJsProtocol.ANSWER -> {
                    val sdp = PeerJsProtocol.sdpOf(m.payload) ?: return
                    scope.launch { guarded { setRemote(sdp) } }
                }
                PeerJsProtocol.CANDIDATE -> {
                    val c = PeerJsProtocol.candidateOf(m.payload) ?: return
                    val ic = IceCandidate(c.sdpMid ?: "0", c.sdpMLineIndex, c.candidate)
                    if (remoteSet) pc?.addIceCandidate(ic) else pendingCandidates.add(ic)
                }
                else -> Log.w(TAG, "Unrecognized message type:${m.type} from peer:$peer")
            }
        }

        private suspend fun setRemote(sdp: PeerJsProtocol.Sdp) {
            awaitSet(remote = true, SessionDescription(SessionDescription.Type.fromCanonicalForm(sdp.type), sdp.sdp))
            remoteSet = true
            val p = live()
            for (c in pendingCandidates) p.addIceCandidate(c)
            pendingCandidates.clear()
        }

        fun launchOffer(munge: Boolean, message: (PeerJsProtocol.Sdp) -> String) {
            scope.launch {
                guarded {
                    val d = awaitCreate(offer = true)
                    val sdp = if (munge) HiFi.apply(d.description) else d.description
                    awaitSet(remote = false, SessionDescription(d.type, sdp))
                    send(message(PeerJsProtocol.Sdp("offer", sdp)))
                }
            }
        }

        /** Answer the remote offer (PeerJS Negotiator.handleSDP("OFFER") + _makeAnswer, with sdpTransform = hiFi). */
        fun answer() {
            val offer = remoteOffer ?: return
            scope.launch {
                guarded {
                    setRemote(offer)
                    val d = awaitCreate(offer = false)
                    val sdp = if (type == PeerJsProtocol.MEDIA) HiFi.apply(d.description) else d.description
                    awaitSet(remote = false, SessionDescription(d.type, sdp))
                    send(PeerJsProtocol.answer(peer, PeerJsProtocol.Sdp("answer", sdp), type, connectionId))
                }
            }
        }

        private suspend fun guarded(block: suspend () -> Unit) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w(TAG, "$connectionId negotiation failed: ${e.message}"); close() }
        }

        private fun live(): PeerConnection = if (closed) throw CancellationException("closed") else pc!!

        private suspend fun awaitCreate(offer: Boolean): SessionDescription = suspendCancellableCoroutine { k ->
            val o = object : SdpObserver {
                override fun onCreateSuccess(d: SessionDescription) { if (k.isActive) k.resume(d) }
                override fun onCreateFailure(e: String?) { if (k.isActive) k.resumeWithException(IllegalStateException("create: $e")) }
                override fun onSetSuccess() {}
                override fun onSetFailure(e: String?) {}
            }
            if (offer) live().createOffer(o, MediaConstraints()) else live().createAnswer(o, MediaConstraints())
        }.also { live() }

        private suspend fun awaitSet(remote: Boolean, d: SessionDescription): Unit = suspendCancellableCoroutine<Unit> { k ->
            val o = object : SdpObserver {
                override fun onCreateSuccess(d: SessionDescription) {}
                override fun onCreateFailure(e: String?) {}
                override fun onSetSuccess() { if (k.isActive) k.resume(Unit) }
                override fun onSetFailure(e: String?) { if (k.isActive) k.resumeWithException(IllegalStateException("set ${if (remote) "remote" else "local"}: $e")) }
            }
            if (remote) live().setRemoteDescription(o, d) else live().setLocalDescription(o, d)
        }.also { live() }

        open fun close() {
            if (closed) return
            closed = true
            if (conns[connectionId] === this) conns.remove(connectionId)
            disposeChannels()
            val p = pc; pc = null
            try { p?.close(); p?.dispose() } catch (e: Exception) { Log.w(TAG, "dispose", e) }
            onClose?.invoke()
        }

        protected abstract fun disposeChannels()
    }

    /** PeerJS DataConnection (BinaryPack / JSON / raw serializations). */
    inner class DataConn(peer: String, connectionId: String, val serialization: String, val reliable: Boolean) :
        Conn(peer, connectionId, PeerJsProtocol.DATA) {
        private var dc: DataChannel? = null
        private val decoder = DataCodec.Decoder(serialization)
        private var chunkId = 1
        var open = false; private set
        var onOpen: (() -> Unit)? = null
        var onData: ((Any?) -> Unit)? = null

        override fun onRemoteDataChannel(dc: DataChannel) { if (this.dc == null) attach(dc) else dc.dispose() }

        fun attach(channel: DataChannel) {
            dc = channel
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previous: Long) {}
                override fun onStateChange() {
                    val st = try { channel.state() } catch (_: Exception) { return }
                    exec.execute {
                        if (closed || dc !== channel) return@execute
                        when (st) {
                            DataChannel.State.OPEN -> if (!open) { open = true; onOpen?.invoke() }
                            DataChannel.State.CLOSED -> close()
                            else -> {}
                        }
                    }
                }
                init {
                    // libwebrtc doesn't replay state to a late observer: a remote channel is often OPEN already
                    exec.execute {
                        if (closed || dc !== channel) return@execute
                        when (try { channel.state() } catch (_: Exception) { null }) {
                            DataChannel.State.OPEN -> if (!open) { open = true; onOpen?.invoke() }
                            DataChannel.State.CLOSED -> close()
                            else -> {}
                        }
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining()); buffer.data.get(bytes) // only valid during the callback
                    exec.execute {
                        if (closed) return@execute
                        val msg = try { decoder.decode(bytes) } catch (e: Throwable) { Log.w(TAG, "bad data message: ${e.message}"); return@execute }  // Throwable: a hostile length must not take the app down (OOM)
                        when (msg) {
                            null -> {} // incomplete chunk
                            DataCodec.CloseRequest -> close()
                            else -> onData?.invoke(msg)
                        }
                    }
                }
            })
        }

        fun send(msg: Any?): Boolean {
            val ch = dc
            if (!open || closed || ch == null) return false
            return try {
                DataCodec.encode(serialization, msg) { chunkId++ }.all { ch.send(DataChannel.Buffer(ByteBuffer.wrap(it), true)) }
            } catch (e: Exception) { Log.w(TAG, "send failed: ${e.message}"); false }
        }

        override fun disposeChannels() {
            open = false
            dc?.let { try { it.unregisterObserver(); it.close(); it.dispose() } catch (_: Exception) {} }
            dc = null
        }
    }

    /** PeerJS MediaConnection carrying one audio track. */
    inner class MediaConn(peer: String, connectionId: String) : Conn(peer, connectionId, PeerJsProtocol.MEDIA) {
        private var signal: DataChannel? = null
        var open = false
        var remoteTrack: AudioTrack? = null; private set
        var onTrack: ((AudioTrack) -> Unit)? = null

        override fun onRemoteDataChannel(dc: DataChannel) { if (signal == null) attachSignalChannel(dc) else dc.dispose() }

        fun attachSignalChannel(ch: DataChannel) {
            signal = ch
            ch.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previous: Long) {}
                override fun onMessage(buffer: DataChannel.Buffer) {}
                override fun onStateChange() {
                    val st = try { ch.state() } catch (_: Exception) { return }
                    if (st == DataChannel.State.CLOSED) exec.execute { if (!closed && signal === ch) { Log.i(TAG, "$connectionId closed by remote"); close() } }
                }
            })
            exec.execute { if (!closed && signal === ch && (try { ch.state() } catch (_: Exception) { null }) == DataChannel.State.CLOSED) close() }
        }

        /** `call.answer()` — receive only. */
        fun answerCall() { open = true; answer() }

        override fun onRemoteTrack(track: MediaStreamTrack) {
            if (track is AudioTrack && remoteTrack == null) { remoteTrack = track; track.setEnabled(true); onTrack?.invoke(track) }
        }

        override fun disposeChannels() {
            open = false
            signal?.let { try { it.unregisterObserver(); it.close(); it.dispose() } catch (_: Exception) {} }
            signal = null
            remoteTrack = null // owned by the receiver; freed with the PeerConnection
        }
    }

    companion object {
        private const val TAG = "PartyPeer"
        const val STREAM_ID = "dropline-mix"
        /** Same STUN servers as web/party.js PEER_OPTS. */
        val ICE_URLS = listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302", "stun:global.stun.twilio.com:3478")

        fun rtcConfig() = PeerConnection.RTCConfiguration(ICE_URLS.map { PeerConnection.IceServer.builder(it).createIceServer() }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY // survive Wi-Fi <-> mobile switches
        }
    }
}
