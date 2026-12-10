package com.dropline.autodj.party

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Plain Kotlin value <-> kotlinx JsonElement (maps keep insertion order). */
object JsonBridge {
    fun toJson(v: Any?): JsonElement = when (v) {
        null, Unit -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Double -> if (v.isFinite() && Math.floor(v) == v && Math.abs(v) < 9.0E15) JsonPrimitive(v.toLong()) else if (v.isFinite()) JsonPrimitive(v) else JsonNull
        is Float -> toJson(v.toDouble())
        is Number -> JsonPrimitive(v.toLong())
        is Map<*, *> -> JsonObject(LinkedHashMap<String, JsonElement>().also { m -> for ((k, x) in v) m[k.toString()] = toJson(x) })
        is Collection<*> -> JsonArray(v.map { toJson(it) })
        is Array<*> -> JsonArray(v.map { toJson(it) })
        is ByteArray -> JsonArray(v.map { JsonPrimitive(it.toInt() and 0xff) }) // like JSON.stringify(Uint8Array) would be useless anyway
        else -> JsonPrimitive(v.toString())
    }

    fun fromJson(e: JsonElement): Any? = when (e) {
        is JsonNull -> null
        is JsonObject -> LinkedHashMap<String, Any?>().also { m -> for ((k, x) in e) m[k] = fromJson(x) }
        is JsonArray -> e.map { fromJson(it) }
        is JsonPrimitive -> when {
            e.isString -> e.content
            e.booleanOrNull != null -> e.booleanOrNull
            e.longOrNull != null -> e.longOrNull
            else -> e.doubleOrNull
        }
    }

    fun stringify(v: Any?): String = toJson(v).toString()
    fun parse(s: String): Any? = fromJson(Json.parseToJsonElement(s))
}

/**
 * Encoding of PeerJS data-connection messages for each serialization PeerJS 1.5.4 knows.
 * The receiver of an OFFER instantiates whatever serializer the offer names, so we accept all of
 * them; DropLine's own connections use "binary" (the web default).
 *
 * Every serializer sends BINARY data-channel frames (the JSON one sends UTF-8 bytes and decodes
 * them with TextDecoder on receipt), so never send text frames.
 */
object DataCodec {
    const val BINARY = "binary"
    const val BINARY_UTF8 = "binary-utf8"
    const val JSON = "json"
    const val RAW = "raw"
    const val CHUNK_MTU = 16300  // util.chunkedMTU

    /** Marker for PeerJS's `{__peerData:{type:'close'}}` (close-after-flush request). */
    object CloseRequest

    fun isKnown(serialization: String?) = serialization in setOf(BINARY, BINARY_UTF8, JSON, RAW, "default")

    /** Frames to send for [msg] (binary serialization chunks messages over [CHUNK_MTU] like PeerJS). */
    fun encode(serialization: String, msg: Any?, chunkId: () -> Int = { 1 }): List<ByteArray> = when (serialization) {
        JSON -> listOf(JsonBridge.stringify(msg).encodeToByteArray())
        RAW -> listOf(if (msg is ByteArray) msg else msg.toString().encodeToByteArray())
        else -> {
            val packed = BinaryPack.pack(msg)
            if (packed.size <= CHUNK_MTU) listOf(packed)
            else {
                val id = chunkId()
                val total = (packed.size + CHUNK_MTU - 1) / CHUNK_MTU
                (0 until total).map { n ->
                    val part = packed.copyOfRange(n * CHUNK_MTU, minOf(packed.size, (n + 1) * CHUNK_MTU))
                    BinaryPack.pack(linkedMapOf("__peerData" to id, "n" to n, "data" to part, "total" to total))
                }
            }
        }
    }

    /** Per-connection decoder (keeps chunk reassembly state). Returns null while a chunked message is incomplete. */
    class Decoder(private val serialization: String) {
        private class Partial(val total: Int) { val parts = HashMap<Int, ByteArray>() }
        private val partial = HashMap<Long, Partial>()

        fun decode(frame: ByteArray): Any? = when (serialization) {
            JSON -> {
                val m = JsonBridge.parse(frame.decodeToString())
                if (isClose(m)) CloseRequest else m
            }
            RAW -> frame
            else -> {
                val m = BinaryPack.unpack(frame)
                val pd = (m as? Map<*, *>)?.get("__peerData")
                when {
                    pd == null -> m
                    isClose(m) -> CloseRequest
                    else -> chunk(m as Map<*, *>, (pd as? Number)?.toLong() ?: 0L)
                }
            }
        }

        private fun chunk(m: Map<*, *>, id: Long): Any? {
            val total = (m["total"] as? Number)?.toInt() ?: return null
            val n = (m["n"] as? Number)?.toInt() ?: return null
            val data = m["data"] as? ByteArray ?: return null
            val p = partial.getOrPut(id) { Partial(total) }
            p.parts[n] = data
            if (p.parts.size < p.total) return null
            partial.remove(id)
            val all = java.io.ByteArrayOutputStream()
            for (k in 0 until p.total) all.write(p.parts[k] ?: return null)
            return decode(all.toByteArray())
        }

        private fun isClose(m: Any?): Boolean {
            val pd = (m as? Map<*, *>)?.get("__peerData") as? Map<*, *> ?: return false
            return pd["type"] == "close"
        }
    }
}
