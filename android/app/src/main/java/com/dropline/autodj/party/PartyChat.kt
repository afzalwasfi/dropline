package com.dropline.autodj.party

import com.dropline.autodj.state.ChatLine
import com.dropline.autodj.state.RequestHandler
import com.dropline.autodj.state.RequestResult
import kotlin.random.Random

/**
 * Listen Together chat + song requests: the pure, unit-tested rules of docs/listen-together-chat.md.
 * Nothing in here touches Android, WebRTC or threads.
 */
object PartyChat {
    const val MAX_NAME = 20
    const val MAX_TEXT = 300
    const val MIN_QUERY = 2
    const val MAX_QUERY = 120
    const val MAX_PENDING = 15          // song requests waiting in total
    const val HISTORY_SENT = 50         // lines replayed to a new listener
    const val KEEP = 100                // lines kept in memory / shown
    const val CHAT_GAP_MS = 700L        // 1 line per 700 ms per listener ...
    const val CHAT_BURST = 3            // ... with a short burst of 3
    const val REQUEST_GAP_MS = 8000L    // 1 song request per 8 s per listener

    /** Controls and invisibles (C0/C1, soft hyphen, zero-width, bidi marks, BOM) that could disguise a name or a line. Same set as web/chat.js CTRL. */
    private fun ctrlOrInvisible(c: Char) =
        c <= '\u001f' || c in '\u007f'..'\u009f' || c == '\u00ad' ||
            c in '\u200b'..'\u200f' || c in '\u202a'..'\u202e' || c in '\u2060'..'\u2064' || c in '\u2066'..'\u2069' || c == '\ufeff'

    /** JS `\s`: Java's isWhitespace leaves out the non-breaking spaces. */
    private fun jsSpace(c: Char) = c.isWhitespace() || c == '\u00a0' || c == '\u2007' || c == '\u202f'

    /** Cut to at most [max] UTF-16 units (like JS `.slice`) without splitting a surrogate pair. */
    fun truncate(s: String, max: Int): String {
        if (s.length <= max) return s
        var end = max
        if (end > 0 && Character.isHighSurrogate(s[end - 1])) end--
        return s.substring(0, end)
    }

    /** web/chat.js: controls -> space, `<>` optionally dropped, whitespace runs -> one space, trimmed. Only the first [look] units are read. */
    private fun squash(raw: String, look: Int, dropAngle: Boolean): String {
        val sb = StringBuilder(minOf(raw.length, look))
        var space = false
        for (idx in 0 until minOf(raw.length, look)) {
            val c = raw[idx]
            if (dropAngle && (c == '<' || c == '>')) continue
            if (ctrlOrInvisible(c) || jsSpace(c)) { space = sb.isNotEmpty(); continue }
            if (space) { sb.append(' '); space = false }
            sb.append(c)
        }
        return sb.toString()
    }

    /** Controls / invisibles become a space, whitespace collapsed, trimmed, at most [MAX_TEXT]. May be empty. */
    fun cleanText(raw: String?): String {
        if (raw == null) return ""
        return truncate(squash(raw, 1200, false), MAX_TEXT).trimEnd()
    }

    /** Names: like [cleanText] plus `<>` removed, 1..[MAX_NAME] characters. May be empty. */
    fun cleanName(raw: String?): String {
        if (raw == null) return ""
        return truncate(squash(raw, 400, true), MAX_NAME).trimEnd()
    }

    fun guestName(random: Random = Random.Default) = "Guest-" + (1000 + random.nextInt(9000))

    /** Unique display names. Not thread-safe. */
    class Names(private val random: Random = Random.Default) {
        private val byId = LinkedHashMap<String, String>()
        fun nameOf(id: String): String? = byId[id]

        /** Accept [wished] for [id]: sanitised, `Guest-NNNN` if empty, ` 2`, ` 3`… added if it equals [hostName] or another name. */
        fun assign(id: String, wished: String?, hostName: String): String {
            var base = cleanName(wished)
            if (base.isEmpty()) base = guestName(random)
            val taken = HashSet<String>()
            taken += hostName.lowercase()
            for ((k, v) in byId) if (k != id) taken += v.lowercase()
            var name = base
            var i = 2
            while (name.lowercase() in taken) {
                val suffix = " $i"
                name = truncate(base, MAX_NAME - suffix.length).trimEnd() + suffix
                i++
            }
            byId[id] = name
            return name
        }

        fun remove(id: String) { byId.remove(id) }
        fun clear() = byId.clear()
    }

    /** Token bucket: [burst] events at once, then one more every [gapMs]. */
    class RateLimiter(private val gapMs: Long, private val burst: Int) {
        private var tokens = burst.toDouble()
        private var last = Long.MIN_VALUE
        fun tryAcquire(nowMs: Long): Boolean {
            if (last != Long.MIN_VALUE) tokens = minOf(burst.toDouble(), tokens + (nowMs - last).coerceAtLeast(0) / gapMs.toDouble())
            last = nowMs
            if (tokens >= 1.0) { tokens -= 1.0; return true }
            return false
        }
    }

    /** [query] is the cleaned song name when valid, else [error] says why not (shown to the requester). */
    data class QueryCheck(val query: String?, val error: String?)

    /** web/chat.js LINKISH; the scheme part also allows digits and `+.-` (so `ytsearch5://x` is a link too). */
    private val LINKISH = Regex("(https?://|www\\.|\\byoutu(\\.be|be\\.com)\\b|\\.(com|net|org|io|be|tv|me|ly|to)/|[a-z][a-z0-9+.\\-]*://|\\blist=)", RegexOption.IGNORE_CASE)

    /** Requests are searched by NAME only: links and playlists are refused, 2..[MAX_QUERY] characters. */
    fun checkQuery(raw: String?): QueryCheck {
        val q = cleanText(raw)
        return when {
            q.length < MIN_QUERY -> QueryCheck(null, "Type a song name.")
            q.length > MAX_QUERY -> QueryCheck(null, "That's too long — keep it under $MAX_QUERY characters.")
            // Beyond the web rule: the yt-dlp bridge (server.py `resolve`) treats ANY query containing "youtu" as a URL
            // instead of a search, so such a request could point the downloader at an address a stranger chose.
            LINKISH.containsMatchIn(q) || q.contains("youtu", ignoreCase = true) -> QueryCheck(null, "Type the song name, not a link.")
            else -> QueryCheck(q, null)
        }
    }

    // ---- wire messages -----------------------------------------------------------------------
    /** Web listeners do `+m.id` and compare ids: put a number on the wire whenever the id is one. */
    fun wireId(id: String): Any = id.toLongOrNull() ?: id

    fun chatMessage(l: ChatLine): Map<String, Any?> = linkedMapOf(
        "type" to "chat", "id" to wireId(l.id), "name" to l.name, "text" to l.text, "ts" to l.timeMs, "host" to l.host, "sys" to l.system,
    )
}

/**
 * The host's chat room: member names, the chat history, rate limits and the validation of song requests.
 * Pure logic, all I/O through [Out]. Not thread-safe: call from one thread (the party thread).
 */
class HostChatRoom(
    private val out: Out,
    private val clock: () -> Long = System::currentTimeMillis,
    random: Random = Random.Default,
) {
    interface Out {
        /** Send to one listener over its data connection (if open). */
        fun send(id: String, msg: Map<String, Any?>)
        /** History / members changed. */
        fun changed() {}
    }

    private class Member(var name: String)

    /** Per-peer rate limiters. They outlive [leave] / a re-hello, so dropping and reconnecting does not refill the buckets. */
    private class Limits {
        val chat = PartyChat.RateLimiter(PartyChat.CHAT_GAP_MS, PartyChat.CHAT_BURST)
        val request = PartyChat.RateLimiter(PartyChat.REQUEST_GAP_MS, 1)
    }

    private val limits = LinkedHashMap<String, Limits>()
    private fun limitsOf(id: String): Limits = limits.getOrPut(id) {
        while (limits.size >= MAX_LIMITERS) limits.remove(limits.keys.first())   // oldest peer first
        Limits()
    }

    // join / leave notices: at most one per name and kind every NOTICE_GAP_MS
    private val noticeAt = HashMap<String, Long>()
    private fun noticeAllowed(kind: String, name: String): Boolean {
        val now = clock()
        if (noticeAt.size > MAX_LIMITERS) { noticeAt.values.removeAll { now - it >= NOTICE_GAP_MS }; if (noticeAt.size > MAX_LIMITERS) noticeAt.clear() }
        val key = kind + name.lowercase()
        val last = noticeAt[key]
        if (last != null && now - last in 0 until NOTICE_GAP_MS) return false
        noticeAt[key] = now
        return true
    }

    private val members = LinkedHashMap<String, Member>()
    private val names = PartyChat.Names(random)
    private val history = ArrayDeque<ChatLine>()
    private var seq = 0L
    private var inFlight = 0

    private companion object {
        const val MAX_LIMITERS = 200
        const val NOTICE_GAP_MS = 10_000L
    }

    var hostName: String = "Host"
    var allowRequests: Boolean = true
    var requestHandler: RequestHandler? = null

    private var snapshot: List<ChatLine> = emptyList()
    /** The history as an immutable list (replaced on every change, so UI state can compare it cheaply). */
    val lines: List<ChatLine> get() = snapshot
    val memberCount: Int get() = members.size
    fun nameOf(id: String): String? = members[id]?.name
    /** The `requests` flag advertised in `meta`. */
    val requestsOpen: Boolean get() = allowRequests && requestHandler != null

    // ---- membership ---------------------------------------------------------------------------
    /** `hello` (idempotent: a listener says hello again after a re-parent). */
    fun join(id: String, wished: String?) {
        val existing = members[id]
        if (existing != null) { welcome(id, existing.name); return }
        val name = names.assign(id, wished, hostName)
        members[id] = Member(name)
        welcome(id, name)
        out.send(id, linkedMapOf("type" to "chathist", "msgs" to history.toList().takeLast(PartyChat.HISTORY_SENT).map(PartyChat::chatMessage)))
        if (noticeAllowed("+", name)) system("$name joined")
    }

    /** The host's own (re)name: sanitised, and ` 2`, ` 3`… added if a listener already has it. Empty / blank input changes nothing. */
    fun renameHost(wished: String?) {
        val base = PartyChat.cleanName(wished)
        if (base.isEmpty()) return
        val taken = members.values.mapTo(HashSet()) { it.name.lowercase() }
        var name = base
        var i = 2
        while (name.lowercase() in taken) {
            val suffix = " $i"
            name = PartyChat.truncate(base, PartyChat.MAX_NAME - suffix.length).trimEnd() + suffix
            i++
        }
        hostName = name
    }

    fun leave(id: String) {
        val m = members.remove(id) ?: return
        names.remove(id)
        if (noticeAllowed("-", m.name)) system("${m.name} left")
    }

    fun rename(id: String, wished: String?) {
        val m = members[id] ?: return
        if (!limitsOf(id).chat.tryAcquire(clock())) return                           // a rename is as noisy as a chat line (web host does the same)
        if (PartyChat.cleanName(wished).isEmpty()) { welcome(id, m.name); return }   // an empty name is not a rename
        val old = m.name
        val fresh = names.assign(id, wished, hostName)
        if (fresh == old) { welcome(id, fresh); return }
        m.name = fresh
        welcome(id, fresh)
        system("$old is now $fresh")
    }

    private fun welcome(id: String, name: String) = out.send(id, linkedMapOf("type" to "welcome", "name" to name))

    // ---- messages -----------------------------------------------------------------------------
    /** Handle one message from listener [id]. Anything unknown, malformed or from a stranger is ignored. */
    fun onMessage(id: String, msg: Map<String, Any?>) {
        when (msg["type"]) {
            "hello" -> join(id, msg["name"] as? String)
            "rename" -> rename(id, msg["name"] as? String)
            "chat" -> chat(id, msg["text"] as? String)
            "request" -> request(id, msg["q"] as? String)
        }
    }

    private fun chat(id: String, raw: String?) {
        val m = members[id] ?: return
        if (!limitsOf(id).chat.tryAcquire(clock())) return
        val text = PartyChat.cleanText(raw)
        if (text.isEmpty()) return
        add(ChatLine(nextId(), m.name, text, clock()))
    }

    fun hostSay(text: String) {
        val t = PartyChat.cleanText(text)
        if (t.isNotEmpty()) add(ChatLine(nextId(), hostName, t, clock(), host = true))
    }

    fun system(text: String) = add(ChatLine(nextId(), "", PartyChat.cleanText(text), clock(), system = true))

    private fun add(l: ChatLine) {
        history.addLast(l)
        while (history.size > PartyChat.KEEP) history.removeFirst()
        snapshot = history.toList()
        val msg = PartyChat.chatMessage(l)
        for (id in members.keys.toList()) out.send(id, msg)
        out.changed()
    }

    /** Numeric and increasing, like web/party.js (`++seq`): web listeners compare `+m.id`. Not reset by [clear]. */
    private fun nextId() = (++seq).toString()

    // ---- song requests ------------------------------------------------------------------------
    private fun ack(id: String, ok: Boolean, msg: String) = out.send(id, linkedMapOf("type" to "reqack", "ok" to ok, "msg" to msg))

    private fun request(id: String, raw: String?) {
        val m = members[id] ?: return
        val handler = requestHandler
        if (!allowRequests || handler == null) { ack(id, false, "The host isn't taking song requests right now."); return }   // before the token: a closed door costs nothing
        if (!limitsOf(id).request.tryAcquire(clock())) { ack(id, false, "Slow down — one request every 8 seconds."); return }
        val check = PartyChat.checkQuery(raw)
        val q = check.query
        if (q == null) { ack(id, false, check.error ?: "That doesn't look like a song name."); return }
        if (inFlight >= PartyChat.MAX_PENDING) { ack(id, false, "The request list is full — try again in a bit."); return }
        inFlight++
        var answered = false
        try {
            handler.onRequest(m.name, q) { r ->
                // may be called from any thread: the manager posts it back onto the party thread before it reaches here
                if (answered) return@onRequest
                answered = true
                complete(id, r)
            }
        } catch (e: Exception) {
            if (!answered) { answered = true; complete(id, RequestResult(false, "Couldn't look that up.")) }
        }
    }

    /** A request finished (call on the party thread). */
    fun complete(id: String, r: RequestResult) {
        if (inFlight > 0) inFlight--
        val msg = PartyChat.cleanText(r.message).ifEmpty { if (r.ok) "Queued." else "Couldn't add that." }
        ack(id, r.ok, msg)
        if (r.ok) system("${members[id]?.name ?: "A listener"} requested “${PartyChat.truncate(PartyChat.cleanText(r.title ?: ""), 80)}”")
    }

    /** The host is leaving: forget everybody. */
    fun clear() { members.clear(); names.clear(); limits.clear(); noticeAt.clear(); history.clear(); snapshot = emptyList(); inFlight = 0 }
}
