package com.dropline.autodj.party

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The PeerJS 1.5.4 cloud signalling protocol, exactly as the browser library speaks it
 * (see web/vendor/peerjs.min.js: classes Socket `eN`, Negotiator `e$`, API `eH`, Peer `eZ`).
 *
 *  - ID:      GET https://0.peerjs.com:443/peerjs/id?ts=<ms><rand>&version=1.5.4  -> plain-text id
 *  - Socket:  wss://0.peerjs.com:443/peerjs?key=peerjs&id=<id>&token=<token>&version=1.5.4
 *  - server -> client: {"type":"OPEN"} | {"type":"ID-TAKEN","payload":{"msg":..}} | {"type":"ERROR","payload":{"msg":..}}
 *                      | {"type":"INVALID-KEY",..} | {"type":"EXPIRE","src":<peer>} | {"type":"LEAVE","src":<peer>}
 *                      | OFFER / ANSWER / CANDIDATE relayed from another peer with "src" (and "dst") added
 *  - client -> server: {"type":"HEARTBEAT"} every 5 s, {"type":"OFFER"|"ANSWER"|"CANDIDATE","payload":{..},"dst":<peer>}
 *  - OFFER payload:    {sdp:{type:"offer",sdp}, type:"media"|"data", connectionId, metadata?}
 *                      + for data: {label, reliable, serialization}
 *  - ANSWER payload:   {sdp:{type:"answer",sdp}, type, connectionId}
 *  - CANDIDATE payload:{candidate:{candidate,sdpMid,sdpMLineIndex,usernameFragment?}, type, connectionId}
 *  - connection ids:   "mc_"+token (media) / "dc_"+token (data); a data channel's label = its connectionId.
 *  - The originator of a MEDIA connection also opens a data channel (ordered=false); when it closes
 *    the other side's MediaConnection closes — that is how `call.on('close')` fires in party.js.
 */
object PeerJsProtocol {
    const val HOST = "0.peerjs.com"
    const val PORT = 443
    const val KEY = "peerjs"
    const val VERSION = "1.5.4"
    const val HEARTBEAT_MS = 5000L

    const val OPEN = "OPEN"; const val ERROR = "ERROR"; const val ID_TAKEN = "ID-TAKEN"; const val INVALID_KEY = "INVALID-KEY"
    const val LEAVE = "LEAVE"; const val EXPIRE = "EXPIRE"; const val OFFER = "OFFER"; const val ANSWER = "ANSWER"
    const val CANDIDATE = "CANDIDATE"; const val HEARTBEAT = "HEARTBEAT"

    const val MEDIA = "media"; const val DATA = "data"

    private val json = Json { ignoreUnknownKeys = true }

    fun idUrl(nowMs: Long, rnd: Double): String = "https://$HOST:$PORT/$KEY/id?ts=$nowMs$rnd&version=$VERSION"
    fun socketUrl(id: String, token: String): String =
        "wss://$HOST:$PORT/peerjs?key=$KEY&id=${enc(id)}&token=${enc(token)}&version=$VERSION"
    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    /** PeerJS `util.validateId`. */
    fun validId(id: String) = Regex("^[A-Za-z0-9]+(?:[ _-][A-Za-z0-9]+)*$").matches(id)

    data class ServerMessage(val type: String, val src: String?, val dst: String?, val payload: JsonObject?) {
        val connectionId: String? get() = payload?.str("connectionId")
        val connectionType: String? get() = payload?.str("type")
        val errorMsg: String? get() = payload?.str("msg")
    }

    data class Sdp(val type: String, val sdp: String)
    data class Candidate(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)

    fun parse(text: String): ServerMessage? = try {
        val o = json.parseToJsonElement(text) as? JsonObject
        val type = o?.str("type")
        if (o == null || type == null) null
        else ServerMessage(type, o.str("src"), o.str("dst"), o["payload"] as? JsonObject)
    } catch (_: Exception) { null }

    fun heartbeat(): String = """{"type":"$HEARTBEAT"}"""

    private fun envelope(type: String, payload: JsonObject, dst: String): String =
        buildJsonObject { put("type", type); put("payload", payload); put("dst", dst) }.toString()

    private fun sdpJson(s: Sdp) = buildJsonObject { put("type", s.type); put("sdp", s.sdp) }

    fun mediaOffer(dst: String, sdp: Sdp, connectionId: String): String =
        envelope(OFFER, buildJsonObject { put("sdp", sdpJson(sdp)); put("type", MEDIA); put("connectionId", connectionId) }, dst)

    fun dataOffer(dst: String, sdp: Sdp, connectionId: String, label: String, reliable: Boolean, serialization: String): String =
        envelope(OFFER, buildJsonObject {
            put("sdp", sdpJson(sdp)); put("type", DATA); put("connectionId", connectionId)
            put("label", label); put("reliable", reliable); put("serialization", serialization)
        }, dst)

    fun answer(dst: String, sdp: Sdp, connectionType: String, connectionId: String): String =
        envelope(ANSWER, buildJsonObject { put("sdp", sdpJson(sdp)); put("type", connectionType); put("connectionId", connectionId) }, dst)

    fun candidate(dst: String, c: Candidate, connectionType: String, connectionId: String): String =
        envelope(CANDIDATE, buildJsonObject {
            put("candidate", buildJsonObject {
                put("candidate", c.candidate)
                put("sdpMid", c.sdpMid?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                put("sdpMLineIndex", c.sdpMLineIndex)
            })
            put("type", connectionType); put("connectionId", connectionId)
        }, dst)

    fun sdpOf(payload: JsonObject?): Sdp? {
        val s = payload?.get("sdp") as? JsonObject ?: return null
        val type = s.str("type") ?: return null
        val sdp = s.str("sdp") ?: return null
        return Sdp(type, sdp)
    }

    fun candidateOf(payload: JsonObject?): Candidate? {
        val c = payload?.get("candidate") as? JsonObject ?: return null
        val cand = c.str("candidate") ?: return null
        if (cand.isEmpty()) return null
        return Candidate(cand, c.str("sdpMid"), (c["sdpMLineIndex"] as? JsonPrimitive)?.intOrNull ?: 0)
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.contentOrNull }
    @Suppress("unused") private fun JsonElement.s() = jsonPrimitive.contentOrNull
}
