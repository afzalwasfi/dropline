package com.dropline.autodj.party

import com.dropline.autodj.state.PartyMeta

/**
 * Listen Together data messages (same shapes as web/party.js):
 *  listener -> host:  hello {canRelay?} · playing · feedfail {child} · children {n}
 *  host -> listener:  assign {parent, code} · feed {child} · meta {title, channel, ytId, bpm, key, keyName, next, mix, listeners}
 *                     · count {listeners} · end
 */
object PartyMessages {
    fun hello(canRelay: Boolean): Map<String, Any?> = linkedMapOf("type" to "hello", "canRelay" to canRelay)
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
