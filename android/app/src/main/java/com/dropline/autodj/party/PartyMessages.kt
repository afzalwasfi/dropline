package com.dropline.autodj.party

import com.dropline.autodj.state.ChatLine
import com.dropline.autodj.state.PartyMeta

/**
 * Listen Together data messages (same shapes as web/party.js):
 *  listener -> host:  hello {canRelay?, name?} · playing · feedfail {child} · children {n}
 *                     · rename {name} · chat {text} · request {q}
 *  host -> listener:  assign {parent, code} · feed {child} · meta {title, channel, ytId, bpm, key, keyName, next, mix, listeners,
 *                     chat?, requests?, hostName?} · count {listeners} · end
 *                     · welcome {name} · chat {id, name, text, ts, host, sys} · chathist {msgs} · reqack {ok, msg}
 * (chat + requests: docs/listen-together-chat.md)
 */
object PartyMessages {
    fun hello(canRelay: Boolean): Map<String, Any?> = linkedMapOf("type" to "hello", "canRelay" to canRelay)
    /** `hello` that also carries the wished username (left out when blank, so the bytes match the old hello). */
    fun hello(canRelay: Boolean, name: String?): Map<String, Any?> =
        linkedMapOf<String, Any?>("type" to "hello", "canRelay" to canRelay).also { m -> name?.takeIf { it.isNotBlank() }?.let { m["name"] = it } }
    fun rename(name: String): Map<String, Any?> = linkedMapOf("type" to "rename", "name" to name)
    fun chat(text: String): Map<String, Any?> = linkedMapOf("type" to "chat", "text" to text)
    fun request(q: String): Map<String, Any?> = linkedMapOf("type" to "request", "q" to q)

    /** Extra `meta` fields a chat-capable host adds (merged after [metaFields]). */
    fun hostFlags(requests: Boolean, hostName: String): Map<String, Any?> = linkedMapOf("chat" to true, "requests" to requests, "hostName" to hostName)

    /** One `chat` message from the host (also an entry of `chathist`), sanitised again here; null if it has no text. */
    fun chatOf(m: Map<*, *>): ChatLine? {
        val text = PartyChat.cleanText(m["text"] as? String)
        if (text.isEmpty()) return null
        val sys = m["sys"] == true
        val name = if (sys) "" else PartyChat.cleanName(m["name"] as? String)
        val ts = (m["ts"] as? Number)?.toLong() ?: 0L
        val id = (m["id"] as? String)?.take(40) ?: (m["id"] as? Number)?.toString() ?: "$ts:${name.hashCode()}:${text.hashCode()}"
        return ChatLine(id = id, name = name, text = text, timeMs = ts, host = m["host"] == true && !sys, system = sys)
    }
    fun feedfail(child: String): Map<String, Any?> = linkedMapOf("type" to "feedfail", "child" to child)

    /** Same fields the web host sends (app.js partyMeta()). */
    fun metaFields(m: PartyMeta): Map<String, Any?> = linkedMapOf(
        "title" to m.title, "channel" to m.channel, "ytId" to m.ytId,
        "bpm" to m.bpm?.let { Math.round(it * 10) / 10.0 }, "key" to m.key, "keyName" to m.keyName,
        "next" to m.next, "mix" to m.mix,
    )

    fun metaOf(msg: Map<*, *>): PartyMeta = PartyMeta(
        title = (msg["title"] as? String)?.takeIf { it.isNotBlank() } ?: "Live mix",
        channel = msg["channel"] as? String ?: "",
        ytId = msg["ytId"] as? String,
        bpm = (msg["bpm"] as? Number)?.toDouble()?.takeIf { it > 0 },
        key = msg["key"] as? String,
        keyName = msg["keyName"] as? String,
        next = msg["next"] as? String,
        mix = msg["mix"] as? String,
    )

    /** One-line now-playing text for PartyUi.status (the contract has no meta field). */
    fun describe(m: PartyMeta): String = buildString {
        append(m.title)
        if (m.channel.isNotBlank()) append(" — ").append(m.channel)
        m.bpm?.let { append(" · ").append(String.format(java.util.Locale.US, "%.1f", it)).append(" BPM") }
        m.key?.let { append(" · ").append(it) }
        m.next?.let { append(" · Up next: ").append(it) }
    }
}
