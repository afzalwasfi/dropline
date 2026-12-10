package com.dropline.autodj.party

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Golden vectors produced by the real web implementation (peerjs.min.js + party.js) in Chrome. */
object Golden {
    val root: JsonObject by lazy {
        val text = Golden::class.java.getResourceAsStream("/party/golden.json")!!.readBytes().decodeToString()
        Json.parseToJsonElement(text) as JsonObject
    }

    data class PackCase(val json: String, val hex: String)
    data class SdpCase(val input: String, val output: String)

    val packs: List<PackCase> by lazy {
        (root["packs"] as JsonArray).map { val o = it as JsonObject; PackCase(o["json"]!!.jsonPrimitive.content, o["hex"]!!.jsonPrimitive.content) }
    }
    val sdps: List<SdpCase> by lazy {
        (root["sdps"] as JsonArray).map { val o = it as JsonObject; SdpCase(o["in"]!!.jsonPrimitive.content, o["out"]!!.jsonPrimitive.content) }
    }
    val norm: List<Pair<String?, String>> by lazy {
        (root["norm"] as JsonArray).map { val a = it as JsonArray; (if (a[0] is JsonNull) null else a[0].jsonPrimitive.content) to a[1].jsonPrimitive.content }
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    fun bytes(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
