package com.dropline.autodj.data

import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.LogLine
import com.dropline.autodj.youtube.YtItem
import com.dropline.core.engine.Candidate
import com.dropline.core.engine.Planner
import com.dropline.core.engine.Settings
import com.dropline.core.model.Analysis
import com.dropline.core.model.Track
import kotlin.random.Random

enum class Kind { YT, FILE }

/** One entry of the set (web/app.js `items[]` element). Mutated only under the controller's lock. */
class Item(
    val uid: Long,
    val kind: Kind,
    var title: String,
    var channel: String,
    var ytId: String? = null,
    var uri: String? = null,
    var size: Long? = null,
    var duration: Double? = null,
    var status: ItemStatus = ItemStatus.QUEUED,
) {
    var analysis: Analysis? = null
    var played = false
    var playedAt = 0L
    var pinned = false
    /** A Listen Together song request: pinned (kept when other songs are pinned by hand) and loaded first. */
    var requested = false
    var requestedBy: String? = null
    var fails = 0
    var retryAt = 0L
    var error: String? = null
    var progress: Float? = null
    /** "Pick another next": don't follow the track with this uid by this item (web `avoidAfter`). */
    var avoidAfter: Long? = null

    /** Analysis cache key (web: `yt:<id>` / `file:<name>:<size>:<mtime>`). */
    val cacheKey: String?
        get() = when (kind) {
            Kind.YT -> ytId?.let { "yt:$it" }
            Kind.FILE -> uri?.let { "file:$it:${size ?: -1}" }
        }

    fun toTrack() = Track(uid = uid, title = cleanTitle(title), artist = channel, ytId = ytId, uri = uri, durationSec = duration ?: analysis?.duration)
}

/**
 * The set + its log: everything web/app.js does to `items` (adding, the download/analysis
 * pipeline's bookkeeping, the engine hooks' pickNext / shouldReplan, engine events).
 * Pure Kotlin, NOT thread-safe: the controller calls it under one lock. Never calls the engine.
 */
class QueueModel(
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
) {
    val items = mutableListOf<Item>()
    private var uidSeq = 1L
    val log = ArrayDeque<LogLine>()          // newest first

    /** Speculative next pick made right after a track starts (web `prefetch`): (afterUid, pickUid). */
    var prefetch: Pair<Long, Long>? = null
    /** How often pickNext returned the prefetched pick (diagnostics / tests). */
    var prefetchHits = 0
    /** Outgoing track uid for which shouldReplan already fired (JS `plan.outgoing.replanned`). */
    private var replannedFor: Long? = null
    /** Songs that were ready when the current mix was planned. With shuffle only songs that become ready later can re-plan it. */
    private var readyAtPlan: Set<Long> = emptySet()

    fun find(uid: Long) = items.firstOrNull { it.uid == uid }

    fun log(text: String, isError: Boolean = false) {
        log.addFirst(LogLine(clock(), text, isError))
        while (log.size > MAX_LOG) log.removeLast()
    }

    // ------------------------------------------------------------ adding music
    fun addYt(id: String, title: String, channel: String, duration: Double?): Item =
        Item(uidSeq++, Kind.YT, title, channel, ytId = id, duration = duration).also { items += it }

    fun addFile(uri: String, title: String, size: Long?): Item =
        Item(uidSeq++, Kind.FILE, title, "Local file", uri = uri, size = size).also { items += it }

    fun addPlaceholder(query: String): Item =
        Item(uidSeq++, Kind.YT, if (query.length > 60) query.take(57) + "…" else query, "Resolving…", status = ItemStatus.RESOLVING)
            .also { items += it }

    /** Replace a RESOLVING placeholder by the resolved videos (same position; already-queued unplayed ids skipped). */
    fun resolved(ph: Item, results: List<YtItem>): Int {
        val idx = items.indexOf(ph)
        if (idx < 0) return 0   // removed meanwhile
        items.removeAt(idx)
        val fresh = mutableListOf<Item>()
        for (e in results) {
            if (items.any { it.kind == Kind.YT && it.ytId == e.id && !it.played } || fresh.any { it.ytId == e.id }) continue
            fresh += Item(uidSeq++, Kind.YT, e.title, e.channel, ytId = e.id, duration = e.duration)
        }
        items.addAll(idx, fresh)
        return fresh.size
    }

    /** Song requests still waiting to play (queued, loading or ready). */
    fun pendingRequests(): Int = items.count { it.requested && !it.played && it.status != ItemStatus.ERROR && it.status != ItemStatus.PLAYING }

    /**
     * A Listen Together song request: queue [e] right behind the earlier requests (arrival order), ahead of the rest of
     * the set, pinned so it is the next song as soon as it is ready. A song that is already in the set (not played yet) is
     * moved up instead of being added twice. Null if it is on a deck right now.
     */
    fun addRequested(e: YtItem, by: String): Item? {
        val existing = items.firstOrNull { it.kind == Kind.YT && it.ytId == e.id && !it.played }
        if (existing != null && (existing.status == ItemStatus.PLAYING || existing.status == ItemStatus.NEXT && existing.requested)) return null
        val it = existing ?: Item(uidSeq++, Kind.YT, e.title, e.channel, ytId = e.id, duration = e.duration)
        if (existing != null) items.remove(existing)
        if (it.status == ItemStatus.ERROR) it.status = ItemStatus.QUEUED // a request is a fresh try for a song that failed before
        it.requested = true; it.pinned = true; it.requestedBy = by
        val lastReq = items.indexOfLast { o -> o.requested && !o.played }
        val at = if (lastReq >= 0) lastReq + 1
        else items.indexOfFirst { o -> !o.played && o.status != ItemStatus.PLAYING && o.status != ItemStatus.NEXT }.let { i -> if (i < 0) items.size else i }
        items.add(at, it)
        return it
    }

    /**
     * Should the planned mix into [plannedUid] be re-planned now that the requested song [uid] is ready? Yes unless that
     * song is already planned, or an earlier request is.
     */
    fun requestShouldReplan(uid: Long, plannedUid: Long): Boolean {
        if (uid == plannedUid) return false
        val mine = items.indexOfFirst { it.uid == uid }
        val planned = items.indexOfFirst { it.uid == plannedUid }
        if (mine < 0 || items[mine].status != ItemStatus.READY) return false
        return !(planned in 0 until mine && items[planned].requested)
    }

    fun resolveFailed(ph: Item, message: String) {
        ph.status = ItemStatus.ERROR; ph.error = message; ph.channel = "Could not load"
    }

    // ------------------------------------------------------------ download + analysis pipeline
    /**
     * web pump(): next item to prepare (a queued one whose retry time has come): the first, or with
     * [shuffle] a random one, so a long playlist isn't only ready from the top down.
     */
    fun nextToProcess(shuffle: Boolean = false): Item? {
        val now = clock()
        val queued = items.filter { it.status == ItemStatus.QUEUED && it.retryAt <= now }
        queued.firstOrNull { it.requested }?.let { return it }   // song requests jump the line
        return if (shuffle) queued.randomOrNull(random) else queued.firstOrNull()
    }

    fun ready(it: Item, a: Analysis) {
        it.analysis = a; it.progress = null; it.error = null
        if (it.status != ItemStatus.ERROR) it.status = ItemStatus.READY
        if (it.duration == null) it.duration = a.duration
    }

    /** web processItem catch: retry with backoff 5 s * 2^fails up to 3 tries. Returns the retry delay (ms) or null. */
    fun processFailed(it: Item, message: String, retryable: Boolean = true): Long? {
        it.fails++; it.error = message; it.progress = null
        return if (retryable && it.fails < 3) {
            val d = 5000L * (1L shl it.fails)
            it.status = ItemStatus.QUEUED; it.retryAt = clock() + d
            d
        } else {
            it.status = ItemStatus.ERROR
            log("Skipped “${cleanTitle(it.title)}”: ${message.take(140)}", isError = true)
            null
        }
    }

    // ------------------------------------------------------------ engine hooks
    private fun candidates(curUid: Long?, now: Long?) =
        items.mapIndexedNotNull { index, item ->
            val a = item.analysis
            if (a != null && item.status == ItemStatus.READY && !item.played && item.uid != curUid &&
                (now == null || (item.retryAt <= now && !(curUid != null && item.avoidAfter == curUid)))) Candidate(item, a, index, item.pinned) else null
        }

    /**
     * web hooks.pickNext: the prefetched pick made when [curUid] started, if still valid (ready, unplayed,
     * not in a retry window, not re-rolled away from, no other item pinned); else [choose].
     */
    fun pickNext(curUid: Long?, curAnalysis: Analysis?, settings: Settings, replay: Boolean): Item? {
        val pf = prefetch
        if (pf != null && pf.first == (curUid ?: BEFORE_START)) {
            prefetch = null
            val it = find(pf.second)
            if (it != null && it.analysis != null && it.status == ItemStatus.READY && !it.played && it.uid != curUid &&
                it.retryAt <= clock() && !(curUid != null && it.avoidAfter == curUid) && items.none { o -> o.pinned && o !== it }) { prefetchHits++; return it }
        }
        return choose(curUid, curAnalysis, settings, replay)
    }

    /** web hooks.choose: candidates + the "never stop" replay that only holds back the last-played track. */
    fun choose(curUid: Long?, curAnalysis: Analysis?, settings: Settings, replay: Boolean): Item? {
        val now = clock()
        var cands = candidates(curUid, now)
        if (cands.isEmpty() && replay) {
            val playable = items.filter { it.analysis != null && it.status != ItemStatus.ERROR && it.uid != curUid }
            if (playable.isNotEmpty()) {
                // only avoid an instant repeat of the last track
                val recent = playable.filter { it.played }.sortedByDescending { it.playedAt }.take(if (playable.size >= 4) 1 else 0)
                for (i in playable) if (i !in recent) {
                    i.played = false
                    if (i.status == ItemStatus.PLAYED) i.status = ItemStatus.READY
                }
                cands = candidates(curUid, null)
                if (cands.isNotEmpty()) log("Queue finished — starting a fresh pass through your set")
            }
        }
        return Planner.chooseNext(curAnalysis, cands, settings, random)?.item
    }

    /** web hooks.shouldReplan: a clearly better (+0.12) candidate became ready before the planned mix. */
    fun shouldReplan(outUid: Long, outA: Analysis, inUid: Long, settings: Settings): Boolean {
        val incoming = find(inUid)
        val st = Planner.resolve(settings)
        if (!settings.smart || st.auto || (st.custom?.wild ?: 0.0) > 0 || incoming == null || incoming.pinned || replannedFor == outUid) return false // Auto picks at random: nothing to improve
        val inA = incoming.analysis ?: return false
        fun sc(i: Item, a: Analysis) = Planner.mixScore(outA, a, settings).total - items.indexOf(i) * (if (settings.shuffle) 0.0 else 0.004)
        val planned = sc(incoming, inA)
        var best = Double.NEGATIVE_INFINITY
        for (i in items) {
            val a = i.analysis ?: continue
            if (i.status != ItemStatus.READY || i.played || i.uid == outUid || i.uid == inUid) continue
            if (settings.shuffle && i.uid in readyAtPlan) continue // shuffle passed it over on purpose
            best = maxOf(best, sc(i, a))
        }
        if (best > planned + 0.12) { replannedFor = outUid; return true }
        return false
    }

    // ------------------------------------------------------------ engine events (web hooks.onEvent)
    fun onTrackStart(uid: Long, prevUid: Long?, planLabel: String?) {
        replannedFor = null
        find(uid)?.let { it.status = ItemStatus.PLAYING; it.pinned = false; it.requested = false }
        if (prevUid != null) markPlayed(prevUid)
        val t = find(uid)?.title
        if (t != null) log("▶ ${cleanTitle(t)}" + (planLabel?.let { " · $it" } ?: ""))
    }

    fun markPlayed(uid: Long) {
        find(uid)?.let { it.status = ItemStatus.PLAYED; it.played = true; it.playedAt = clock() }
    }

    fun onPlanned(outTitle: String, inUid: Long, label: String, keys: String, bpms: String) {
        readyAtPlan = items.filter { it.status == ItemStatus.READY && it.analysis != null }.mapTo(HashSet()) { it.uid }
        log("Planned: ${cleanTitle(outTitle)} → ${find(inUid)?.title?.let(::cleanTitle) ?: "?"}\n$label · $keys · $bpms")
        find(inUid)?.let { if (it.status == ItemStatus.READY || it.status == ItemStatus.PLAYED) it.status = ItemStatus.NEXT }
    }

    fun onPlanCancelled(inUid: Long) {
        find(inUid)?.let { if (it.status == ItemStatus.NEXT) it.status = ItemStatus.READY }
    }

    /** web 'loaderror': retry the track later (8 s * fails), give up after 3. */
    fun onLoadError(uid: Long, message: String) {
        val it = find(uid) ?: return
        it.fails++; it.error = message
        if (it.fails < 3) {
            it.status = ItemStatus.READY; it.retryAt = clock() + 8000L * it.fails
            log("Couldn’t load “${cleanTitle(it.title)}” — will retry", isError = true)
        } else {
            it.status = ItemStatus.ERROR
            log("Couldn’t play “${cleanTitle(it.title)}” — skipped", isError = true)
        }
    }

    // ------------------------------------------------------------ queue actions
    fun remove(uid: Long): Boolean = items.removeAll { it.uid == uid }

    /** web pin: one pinned item at most; pinning a played track makes it playable again. Returns true if now pinned. */
    fun togglePin(uid: Long): Boolean {
        val it = find(uid) ?: return false
        val was = it.pinned
        for (i in items) if (i === it || !i.requested) i.pinned = false   // song requests stay pinned
        it.pinned = !was
        if (!it.pinned) it.requested = false
        if (it.pinned && it.played) { it.played = false; if (it.status == ItemStatus.PLAYED) it.status = ItemStatus.READY }
        return it.pinned
    }

    fun clearPlayed(onDeck: Set<Long>): Int {
        val before = items.size
        items.removeAll { (it.played || it.status == ItemStatus.ERROR) && it.uid !in onDeck }
        return before - items.size
    }

    companion object {
        /** [prefetch] "after" key for the first track, decoded while waiting for Start. */
        const val BEFORE_START = Long.MIN_VALUE
        const val MAX_ACTIVE = 2
        const val MAX_LOG = 200
    }
}

private val MATH_BLOCKS = intArrayOf(0x1D400, 'A'.code, 0x1D41A, 'a'.code, 0x1D434, 'A'.code, 0x1D44E, 'a'.code, 0x1D468, 'A'.code,
    0x1D482, 'a'.code, 0x1D5A0, 'A'.code, 0x1D5BA, 'a'.code, 0x1D5D4, 'A'.code, 0x1D5EE, 'a'.code)
private val PIPE_TAIL = Regex("\\s*[|｜].*$")
private val PAREN_TAGS = Regex("\\((official|full|lyric|lyrical|audio|video)[^)]*\\)", RegexOption.IGNORE_CASE)
private val BRACKET_TAGS = Regex("\\[(official|full|lyric|audio|video)[^\\]]*]", RegexOption.IGNORE_CASE)
private val MULTI_SPACE = Regex("\\s{2,}")

/** web/app.js cleanTitle: plain-ASCII fancy unicode letters, drop "| channel" tails and (Official Video) tags. */
fun cleanTitle(t: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < t.length) {
        val cp = t.codePointAt(i)
        var mapped = -1
        if (cp in 0x1D400..0x1D7FF) {
            var k = 0
            while (k < MATH_BLOCKS.size) {
                val base = MATH_BLOCKS[k]
                if (cp >= base && cp < base + 26) { mapped = MATH_BLOCKS[k + 1] + cp - base; break }
                k += 2
            }
        }
        sb.appendCodePoint(if (mapped >= 0) mapped else cp)
        i += Character.charCount(cp)
    }
    val s = sb.toString().replace(PIPE_TAIL, "").replace(PAREN_TAGS, "").replace(BRACKET_TAGS, "").replace(MULTI_SPACE, " ").trim()
    return s.ifEmpty { t }
}
