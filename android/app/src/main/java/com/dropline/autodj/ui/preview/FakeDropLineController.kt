package com.dropline.autodj.ui.preview

import com.dropline.autodj.state.AppState
import com.dropline.autodj.state.ChatLine
import com.dropline.autodj.state.DropLineController
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.LogLine
import com.dropline.autodj.state.PartyUi
import com.dropline.autodj.state.QueueItem
import com.dropline.autodj.state.TransitionUi
import com.dropline.core.engine.CustomVibe
import com.dropline.core.engine.DeckSnapshot
import com.dropline.core.engine.EngineSnapshot
import com.dropline.core.engine.PlanInfo
import com.dropline.core.engine.Settings
import com.dropline.core.engine.SkipResult
import com.dropline.core.engine.Style
import com.dropline.core.model.MixTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A simulated DropLine for Compose previews, Paparazzi screenshot tests and as the clearly-labelled
 * fallback when the real controller (DropLineApp.controller) is not available.
 *
 * Six analysed songs are mixed in a loop: every [SLOT] seconds of play time the next one drops in.
 * Each slot: 0..10 s previous mix still SWAPPED (outgoing deck fading), 10..32 s WAITING,
 * 32..40 s BLENDING, then the bass swap starts the next slot.
 *
 * @param clock seconds, monotonic. Freeze it with [poseAt] for deterministic screenshots.
 * @param scope when given, [state] is refreshed 5x per second (live previews / fallback).
 */
class FakeDropLineController(
    scenario: Scenario = Scenario.LIVE,
    private val clock: () -> Double = { System.nanoTime() / 1e9 },
    scope: CoroutineScope? = null,
) : DropLineController {

    enum class Scenario { EMPTY, READY, LIVE }

    private companion object {
        const val SLOT = 40.0
        const val MIXABLE = 6
    }

    private var scenario = scenario
    private val tracks: List<MixTrack> = FakeSongs.mapIndexed { i, s -> fakeMixTrack(s, (i + 1).toLong()) }
    private var settings = Settings(shuffle = true)
    private var replay = true
    private var volume = 0.85f
    private var running = scenario == Scenario.LIVE
    private var started = scenario == Scenario.LIVE
    private var base = 12.0 + SLOT * 2                     // play-time at the last resume
    private var resumedAt = clock()
    private var frozen: Double? = null
    private val removed = HashSet<Long>()
    private val pinned = HashSet<Long>()
    private var extra = ArrayList<QueueItem>()
    private var nextUid = 100L
    private var party = PartyUi()
    private var userName = "Guest-4821"
    private var allowRequests = true
    private val log = ArrayList<LogLine>()

    private val _state = MutableStateFlow(AppState())
    override val state: StateFlow<AppState> = _state

    init {
        val t0 = System.currentTimeMillis()
        log += LogLine(t0 - 4_000, "Planned: Summer → Levels · Beatmatched 8-bar blend + bass swap")
        log += LogLine(t0 - 61_000, "▶ Animals")
        log += LogLine(t0 - 64_000, "Couldn’t load “One More Time” — Video unavailable", isError = true)
        log += LogLine(t0 - 120_000, "DJ started")
        log += LogLine(t0 - 150_000, "Added 8 tracks from YouTube")
        refresh()
        scope?.launch {
            while (isActive) { refresh(); delay(200) }
        }
    }

    /** Freeze the simulation at play-time [t] seconds (or one of the named moments below). */
    fun poseAt(t: Double): FakeDropLineController { frozen = t; refresh(); return this }
    fun poseWaiting() = poseAt(SLOT * 2 + 18.0)
    fun poseBlending() = poseAt(SLOT * 2 + 35.5)
    fun poseSwapped() = poseAt(SLOT * 3 + 4.0)
    fun poseParty(hosting: Boolean, listeners: Int = 3, chat: Boolean = false): FakeDropLineController {
        val lines = if (chat) FakeChat else emptyList()
        party = if (hosting) PartyUi(hosting = true, code = "K7Q2XD", shareUrl = com.dropline.autodj.party.PartyCodes.shareUrl("K7Q2XD"), listeners = listeners, status = "Live · $listeners listening",
            userName = userName, chat = lines, chatAvailable = true, requestsAvailable = allowRequests)
        else PartyUi(joining = true, code = "K7Q2XD", status = "Listening to K7Q2XD · in sync",
            userName = userName, chat = lines, chatAvailable = chat, requestsAvailable = chat, hostName = if (chat) "Maya" else null,
            requestStatus = if (chat) "Queued “Levels” — it plays next." else null)
        refresh(); return this
    }

    private fun playTime(): Double = frozen ?: if (running) base + (clock() - resumedAt) else base

    // ------------------------------------------------------------------ simulation

    private fun mod(a: Int, n: Int) = ((a % n) + n) % n
    private fun trackOf(slot: Int) = tracks[mod(slot, MIXABLE)]
    private fun entry(mt: MixTrack) = mt.a.barTimes[mt.a.hookBar]

    private fun keyScore(a: String, b: String): Double {
        val na = a.dropLast(1).toInt(); val nb = b.dropLast(1).toInt()
        val d = min(mod(na - nb, 12), mod(nb - na, 12))
        return when {
            a == b -> 1.0
            d == 0 -> 0.85
            d == 1 && a.last() == b.last() -> 0.9
            d == 1 -> 0.55
            d == 2 -> 0.5
            else -> 0.2
        }
    }

    private fun planFor(slot: Int, slotStart: Double): PlanInfo {
        val out = trackOf(slot); val inc = trackOf(slot + 1)
        val ratio = out.a.bpm / inc.a.bpm
        val blend = abs(ratio - 1) < 0.07
        val ks = keyScore(out.a.key.camelot, inc.a.key.camelot)
        val label = when {
            !blend -> "Echo-out → drop on the hook"
            ks < 0.5 -> "Drum-only blend (key clash avoided)"
            else -> "Beatmatched 8-bar blend + bass swap"
        }
        return PlanInfo(
            kind = if (blend) "blend" else "cut", variant = if (blend) (if (ks < 0.5) "drums" else "blend") else "echo",
            label = label, outgoing = out, incoming = inc, outDeck = mod(slot, 2), inDeck = mod(slot + 1, 2),
            bars = if (blend) 8 else 0, exitBar = out.a.hookBar + 20, entryBar = inc.a.hookBar, keyScore = ks,
            rateOut = 1.0, rateIn = if (blend) ratio else 1.0,
            tStart = slotStart + 32, tSwap = slotStart + SLOT, tEnd = slotStart + SLOT + 10, tFree = slotStart + SLOT + 12,
            swapped = false,
        )
    }

    private fun simulate(t: Double): Triple<EngineSnapshot, TransitionUi?, Int> {
        val slot = floor(t / SLOT).toInt()
        val slotStart = slot * SLOT
        val u = t - slotStart
        val cur = trackOf(slot)
        val curDeck = mod(slot, 2)
        val decks = arrayOfNulls<DeckSnapshot>(2)
        val prevPlan = planFor(slot - 1, slotStart - SLOT)
        val nextPlan = planFor(slot, slotStart)
        val plan: PlanInfo
        val tUi: TransitionUi
        val curRate = if (u < 10) prevPlan.rateIn + (1 - prevPlan.rateIn) * (u / 10) else 1.0
        decks[curDeck] = DeckSnapshot(curDeck, cur, entry(cur) + u, curRate, 1f, 1f, 1f, 0f, 0f, 1f, "LIVE")
        if (u < 10) {
            plan = prevPlan.copy(swapped = true)
            val out = prevPlan.outgoing
            val fade = (1 - u / 10).toFloat()
            decks[1 - curDeck] = DeckSnapshot(1 - curDeck, out, entry(out) + SLOT + u, 1.0, 0f, fade, fade, 0.6f * (1 - fade), if (plan.kind == "cut") 0.8f * fade else 0f, fade, "MIXING OUT")
            tUi = TransitionUi(plan.label, "Now: ${cur.track.title} · ${keysText(plan)}", TransitionUi.Phase.SWAPPED, null, ((8 + u) / 18).toFloat())
        } else {
            plan = nextPlan
            val inc = plan.incoming
            val blending = u >= 32
            val inPos = entry(inc) - (SLOT - u) / plan.rateIn
            val g = if (blending) ((u - 32) / 8).toFloat() else 0f
            decks[1 - curDeck] = DeckSnapshot(1 - curDeck, inc, max(0.0, inPos), plan.rateIn, 0f, g, g, 0f, 0f, g, if (blending) "MIXING IN" else "CUED")
            tUi = if (blending) TransitionUi(plan.label, "${if (plan.kind == "blend") "Bass swap" else "Drop"} in ${"%.1f".format(SLOT - u)} s · ${keysText(plan)}", TransitionUi.Phase.BLENDING, null, ((u - 32) / 18).toFloat())
            else TransitionUi(plan.label, "Next: ${inc.track.title} · ${keysText(plan)} · ${bpmText(plan)}", TransitionUi.Phase.WAITING, 32 - u, 0f)
        }
        val snap = EngineSnapshot(
            now = t, running = running, current = cur, plan = plan,
            decks = decks.map { it!! }, masterBpm = cur.a.bpm * curRate, busy = false,
        )
        return Triple(snap, tUi, slot)
    }

    private fun keysText(p: PlanInfo): String {
        val a = p.outgoing.a.key.camelot; val b = p.incoming.a.key.camelot
        val tag = if (p.keyScore >= 0.8) "✓ harmonic" else if (p.keyScore >= 0.5) "~ compatible" else "⚠ clash"
        return "$a → $b $tag"
    }
    private fun bpmText(p: PlanInfo) =
        if (p.kind == "blend") "${"%.1f".format(p.outgoing.a.bpm)} BPM locked" else "${p.outgoing.a.bpm.roundToInt()} → ${p.incoming.a.bpm.roundToInt()} BPM"

    private fun queueItem(i: Int, status: ItemStatus, curTrack: MixTrack?, progress: Float? = null, error: String? = null): QueueItem {
        val mt = tracks[i]; val s = FakeSongs[i]
        val analysed = status !in setOf(ItemStatus.RESOLVING, ItemStatus.QUEUED, ItemStatus.DOWNLOADING, ItemStatus.DECODING, ItemStatus.ANALYZING, ItemStatus.ERROR)
        val match = if (analysed && curTrack != null && curTrack !== mt && status != ItemStatus.PLAYED && settings.smart) {
            val tempo = 1 - min(1.0, abs(mt.a.bpm / curTrack.a.bpm - 1) * 6)
            val key = keyScore(curTrack.a.key.camelot, mt.a.key.camelot)
            ((0.5 * tempo + 0.35 * key + 0.15 * mt.a.energy) * 100).roundToInt()
        } else null
        return QueueItem(
            uid = mt.track.uid, title = s.title, artist = s.artist,
            thumbnailUrl = s.ytId?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }, durationSec = s.duration,
            status = status, progress = progress,
            bpm = if (analysed) s.bpm else null, camelot = if (analysed) s.camelot else null, keyName = if (analysed) s.keyName else null,
            energy = if (analysed) s.energy else null, matchPct = match, pinned = mt.track.uid in pinned, error = error,
        )
    }

    private fun refresh() {
        val t = playTime()
        if (scenario == Scenario.EMPTY) {
            _state.value = AppState(settings = settings, replay = replay, log = log.take(1).map { it.copy(text = "Welcome to DropLine") }, party = party, statusText = "Add music, then press Start")
            return
        }
        val live = started
        val sim = if (live) simulate(t) else null
        val curSlot = sim?.third ?: 0
        val c = mod(curSlot, MIXABLE)
        val cur = sim?.first?.current
        val phaseNext = sim?.second?.phase != TransitionUi.Phase.SWAPPED
        val items = ArrayList<QueueItem>()
        for (i in 0 until MIXABLE) {
            val st = when {
                !live -> ItemStatus.READY
                i == c -> ItemStatus.PLAYING
                i == mod(c + 1, MIXABLE) && phaseNext -> ItemStatus.NEXT
                i < c -> ItemStatus.PLAYED
                else -> ItemStatus.READY
            }
            items += queueItem(i, st, cur)
        }
        val dl = ((t * 0.013) % 1.0).toFloat().coerceIn(0.05f, 0.98f)
        items += queueItem(6, ItemStatus.DOWNLOADING, cur, progress = if (frozen != null) 0.62f else dl)
        items += queueItem(7, ItemStatus.ERROR, cur, error = "Video unavailable")
        items += queueItem(8, ItemStatus.ANALYZING, cur)
        items += extra
        val queue = items.filter { it.uid !in removed }
            .sortedWith(compareBy<QueueItem> { if (it.pinned && it.status == ItemStatus.READY) 0 else 1 }) // pinned first among ready
        val sorted = run {
            // keep played/playing/next at the top in set order, pinned right after the live one
            val head = queue.filter { it.status == ItemStatus.PLAYED || it.status == ItemStatus.PLAYING || it.status == ItemStatus.NEXT }
            val pins = queue.filter { it.pinned && it !in head }
            head + pins + queue.filter { it !in head && it !in pins }
        }
        val now = sorted.firstOrNull { it.status == ItemStatus.PLAYING }
        val next = sorted.firstOrNull { it.status == ItemStatus.NEXT }
        val ready = sorted.count { it.status == ItemStatus.READY || it.status == ItemStatus.NEXT }
        val status = when {
            !live -> "$ready tracks ready · preparing 2 more — press Start"
            !running -> "Paused"
            else -> "Now playing: ${now?.title}"
        }
        _state.value = AppState(
            queue = sorted, settings = settings, replay = replay,
            engine = sim?.first, nowPlaying = now, upNext = next, transition = sim?.second,
            statusText = status, log = log.toList(), party = party,
        )
    }

    // ------------------------------------------------------------------ DropLineController

    override fun engineSnapshot(): EngineSnapshot? = if (started && scenario != Scenario.EMPTY) simulate(playTime()).first else null

    private val bands = FloatArray(64)
    override fun spectrum(): FloatArray? {
        if (!started || scenario == Scenario.EMPTY) return null
        val t = playTime()
        val bpm = trackOf(floor(t / SLOT).toInt()).a.bpm
        val beatPh = (t * bpm / 60.0).let { it - floor(it) }
        val kick = exp(-beatPh * 7.0)
        val frame = floor(t * 24).toInt()
        for (b in 0 until 64) {
            val x = b / 63.0
            val shape = (1 - x).pow(0.55) * 0.75 + 0.12
            val h = ((frame * 73856093) xor (b * 19349663)).let { (it ushr 8 and 0xFFFF) / 65535.0 }
            val wobble = 0.5 + 0.5 * sin(t * 3.1 + b * 0.45)
            val v = shape * (0.55 + 0.25 * h + 0.2 * wobble) + (if (x < 0.22) 0.35 * kick * (1 - x * 3) else 0.08 * kick)
            bands[b] = (if (running) v else v * 0.15).toFloat().coerceIn(0f, 1f)
        }
        return bands
    }

    override fun playPause() {
        if (scenario == Scenario.EMPTY) return
        if (!started) { started = true; running = true; resumedAt = clock(); base = 0.0; scenario = Scenario.LIVE; refresh(); return }
        if (running) { base = playTime(); running = false } else { resumedAt = clock(); running = true }
        refresh()
    }

    override fun skip(): SkipResult {
        if (!started) return SkipResult.IDLE
        val t = playTime(); val u = t - floor(t / SLOT) * SLOT
        return when {
            u >= 32 -> SkipResult.MIXING
            u < 10 -> SkipResult.QUEUED
            else -> { if (frozen == null) { base = floor(t / SLOT) * SLOT + 31.5; resumedAt = clock() }; refresh(); SkipResult.SKIPPING }
        }
    }

    override fun mixNow(): Boolean {
        if (!started) return false
        val t = playTime(); val u = t - floor(t / SLOT) * SLOT
        if (u >= 32 || u < 10) return false
        if (frozen == null) { base = floor(t / SLOT) * SLOT + 30.0; resumedAt = clock() }
        refresh(); return true
    }

    override fun setVolume(v: Float) { volume = v }

    override fun addText(text: String) {
        for (line in text.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            extra += QueueItem(nextUid++, if (line.length > 60) line.take(57) + "…" else line, "Resolving…", null, null,
                ItemStatus.RESOLVING, null, null, null, null, null, null, false, null)
        }
        if (scenario == Scenario.EMPTY) scenario = Scenario.READY
        log.add(0, LogLine(System.currentTimeMillis(), "Added ${text.lines().count { it.isNotBlank() }} from text"))
        refresh()
    }

    override fun addLocalFiles(uris: List<String>) {
        for (u in uris) extra += QueueItem(nextUid++, u.substringAfterLast('/'), "On this phone", null, null,
            ItemStatus.ANALYZING, null, null, null, null, null, null, false, null)
        if (scenario == Scenario.EMPTY) scenario = Scenario.READY
        refresh()
    }

    override fun remove(uid: Long) { removed += uid; extra.removeAll { it.uid == uid }; refresh() }
    override fun togglePin(uid: Long) { if (!pinned.remove(uid)) pinned += uid; refresh() }
    override fun clearPlayed() {
        _state.value.queue.filter { it.status == ItemStatus.PLAYED || it.status == ItemStatus.ERROR }.forEach { removed += it.uid }
        refresh()
    }
    override fun pickAnotherNext() { log.add(0, LogLine(System.currentTimeMillis(), "Picked another next track")); refresh() }
    override fun setStyle(style: Style) { settings = settings.withStyle(style); refresh() }
    override fun setCustom(vibe: CustomVibe) { settings = settings.copy(custom = vibe.clean()); refresh() }
    override fun setOption(smart: Boolean?, harmonic: Boolean?, fx: Boolean?, replay: Boolean?, shuffle: Boolean?) {
        settings = settings.copy(
            smart = smart ?: settings.smart, shuffle = shuffle ?: settings.shuffle, harmonic = harmonic ?: settings.harmonic, fx = fx ?: settings.fx,
        )
        if (replay != null) this.replay = replay
        refresh()
    }
    override fun startParty() { poseParty(true, 0); if (frozen == null) refresh() }
    override fun stopParty() { party = PartyUi(); refresh() }
    override fun joinParty(code: String) { party = PartyUi(joining = true, code = code.uppercase(), status = "Connecting to ${code.uppercase()}…"); refresh() }
    override fun leaveParty() { party = PartyUi(); refresh() }
    override fun setUserName(name: String) { userName = name; party = party.copy(userName = name); refresh() }
    override fun sendChat(text: String) {
        val t = text.trim(); if (t.isEmpty()) return
        party = party.copy(chat = (party.chat + ChatLine("l${party.chat.size}", userName, t, System.currentTimeMillis(), host = party.hosting)).takeLast(100)); refresh()
    }
    override fun sendRequest(query: String) { party = party.copy(requestStatus = "Queued “${query.trim().take(40)}” — it plays next.", requestOk = true); refresh() }
    override fun setAllowRequests(allow: Boolean) { allowRequests = allow; party = party.copy(requestsAvailable = allow && party.hosting); refresh() }
}

private val FakeChat = listOf(
    ChatLine("1", "", "Maya joined", 1_000, system = true),
    ChatLine("2", "Maya", "this mix is unreal 🔥", 2_000, host = true),
    ChatLine("3", "Guest-4821", "the drop into Levels!!", 3_000),
    ChatLine("4", "Sam", "can we get some Daft Punk next?", 4_000),
    ChatLine("5", "", "Sam requested “One More Time”", 5_000, system = true),
)
