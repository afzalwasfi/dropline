package com.dropline.autodj.data

import com.dropline.autodj.state.AppState
import com.dropline.autodj.state.DropLineController
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.PartyApi
import com.dropline.autodj.party.PartyChat
import com.dropline.autodj.state.PartyUi
import com.dropline.autodj.state.RequestHandler
import com.dropline.autodj.state.RequestResult
import com.dropline.autodj.youtube.YouTubeException
import com.dropline.core.engine.CustomVibe
import com.dropline.core.engine.EngineEvent
import com.dropline.core.engine.EngineHooks
import com.dropline.core.engine.EngineSnapshot
import com.dropline.core.engine.MixEngine
import com.dropline.core.engine.PlanInfo
import com.dropline.core.engine.Settings
import com.dropline.core.engine.SkipResult
import com.dropline.core.engine.Style
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import com.dropline.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.random.Random

/**
 * The [DropLineController]: queue/library pipeline + engine wiring, a native port of web/app.js.
 *
 * Threading: all queue state lives in [model] and is touched only under [lock]. Engine hooks and
 * events arrive on the engine's control thread (possibly while the engine holds its own lock), so
 * they only take [lock] briefly and never call back into the engine; conversely this class never
 * calls the engine while holding [lock]. State is published asynchronously (conflated).
 */
class DropLineControllerImpl(
    private val source: TrackSource,
    private val store: Store,
    private val host: EngineHost,
    private val partyFactory: PartyFactory,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    random: Random = Random.Default,
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val prefetchDelayMs: Long = 300,
) : DropLineController, TransportListener {

    private val lock = Any()
    private val engineLock = Any()
    private val model = QueueModel(clock, random)
    @Volatile private var settings = Settings(shuffle = SavedSettings().shuffle) // fresh install: app defaults
    @Volatile private var replay = true
    @Volatile private var volume = 0.9f
    @Volatile private var ducked = false
    @Volatile var engine: MixEngine? = null
        private set
    private var active = 0                                   // items being prepared (MAX_ACTIVE 2)
    private val pcm = PcmCache(scope, max = 2)
    @Volatile private var party: PartyApi? = null
    private var lastPartyCode: String? = null
    @Volatile private var wasListening = false
    @Volatile private var interrupted = false
    /** Joined someone else's Listen Together session (local mix paused, WebRTC audio playing). */
    fun isListening(): Boolean = party?.state?.value?.joining == true

    /** My Listen Together name (persisted); a stable Guest-NNNN until the user picks one. */
    @Volatile private var userName: String = runCatching { store.loadUserName() }.getOrNull()?.let(PartyChat::cleanName)?.takeIf { it.isNotEmpty() }
        ?: PartyChat.guestName(random).also { g -> runCatching { store.saveUserName(g) } }
    @Volatile private var allowRequests = true

    private val _state = MutableStateFlow(AppState())
    override val state: StateFlow<AppState> = _state.asStateFlow()
    private val dirty = Channel<Unit>(Channel.CONFLATED)
    private var persistJob: Job? = null

    init {
        runCatching { store.loadSettings() }.getOrNull()?.let { s ->
            settings = Settings(Style.of(s.style), harmonic = s.harmonic, smart = s.smart, fx = s.fx, shuffle = s.shuffle, custom = s.custom?.clean())
            replay = s.replay
            volume = s.volume.coerceIn(0f, 1f)
        }
        val saved = runCatching { store.loadQueue() }.getOrDefault(emptyList())
        synchronized(lock) {
            for (s in saved) when (s.kind) {
                "yt" -> if (s.ytId != null) model.addYt(s.ytId, s.title, s.channel, s.duration)
                "file" -> if (s.uri != null) model.addFile(s.uri, s.title, s.size).also { it.duration = s.duration }
            }
            if (saved.isNotEmpty()) model.log("Restored ${saved.size} track${if (saved.size > 1) "s" else ""} from last session")
        }
        scope.launch { for (x in dirty) { publishNow(); delay(40) } }
        scope.launch {
            var n = 0
            while (isActive) {
                delay(250)
                val e = engine
                if (e != null && e.isRunning) requestPublish()
                if (++n % 40 == 0) pushPartyMeta()   // every 10 s, like the web host
            }
        }
        pump()
        requestPublish()
    }

    // ================================================================ state
    fun requestPublish() { dirty.trySend(Unit) }

    /** Recompute [state] now (engine snapshot taken outside the queue lock). */
    fun publishNow() {
        val e = engine
        val snap = try { e?.snapshot() } catch (t: Throwable) { null }
        val partyUi = (party?.state?.value ?: PartyUi()).let { if (it.userName.isBlank()) it.copy(userName = userName) else it }
        val s = settings
        val st = synchronized(lock) {
            val curUid = snap?.current?.track?.uid
            val q = model.items.map { StateMapper.queueItem(it, snap?.current?.a, curUid, s) }
            val nowPlaying = curUid?.let { u -> q.firstOrNull { it.uid == u } }
            val nextUid = snap?.plan?.takeIf { !it.swapped }?.incoming?.track?.uid
            val upNext = (nextUid?.let { u -> q.firstOrNull { it.uid == u } }) ?: q.firstOrNull { it.status == ItemStatus.NEXT }
            AppState(
                queue = q,
                settings = s,
                replay = replay,
                engine = snap,
                nowPlaying = nowPlaying,
                upNext = upNext,
                transition = StateMapper.transition(snap),
                statusText = StateMapper.statusText(model.items, snap, e != null),
                log = model.log.toList(),
                party = partyUi,
                volume = volume,
                mixDetail = StateMapper.idleDetail(model.items, snap),
            )
        }
        _state.value = st
        warmFirstTrack()
    }

    override fun engineSnapshot(): EngineSnapshot? = engine?.snapshot()
    override fun spectrum(): FloatArray? = engine?.spectrum()

    private fun log(text: String, isError: Boolean = false) {
        synchronized(lock) { model.log(text, isError) }
        requestPublish()
    }

    // ================================================================ adding music
    override fun addText(text: String) {
        val queries = parseQueries(text)
        if (queries.isEmpty()) return
        val phs = synchronized(lock) { queries.map { model.addPlaceholder(it) to it } }
        requestPublish()
        scope.launch {
            val added = phs.map { (ph, q) -> async { resolveOne(ph, q) } }.awaitAll().sum()
            if (added > 0) log("Added $added track${if (added > 1) "s" else ""} from YouTube")
            saveQueueSoon()
        }
    }

    private suspend fun resolveOne(ph: Item, q: String): Int {
        return try {
            val res = source.resolve(q)
            val n = synchronized(lock) {
                if (res.isEmpty()) model.log("Nothing found for “$q”", isError = true)
                model.resolved(ph, res)
            }
            pump()
            requestPublish()
            n
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val msg = friendly(e)
            synchronized(lock) {
                model.resolveFailed(ph, msg)
                model.log("Couldn’t load “$q”: $msg", isError = true)
            }
            requestPublish()
            0
        }
    }

    override fun addLocalFiles(uris: List<String>) {
        if (uris.isEmpty()) return
        scope.launch {
            var n = 0
            for (u in uris) {
                val info = try { source.describeLocal(u) } catch (e: CancellationException) { throw e } catch (e: Throwable) { null }
                if (info == null || !isAudio(info)) continue
                synchronized(lock) { model.addFile(info.uri, fileTitle(info.title), info.size) }
                n++
            }
            if (n > 0) log("Added $n local file${if (n > 1) "s" else ""}")
            else log("Those files don’t look like audio", isError = true)
            pump()
            saveQueueSoon()
        }
    }

    // ================================================================ download + analysis pipeline
    /** web pump(): keep up to MAX_ACTIVE items downloading/analysing. */
    fun pump() {
        val start = mutableListOf<Pair<Item, PrepareRequest>>()
        synchronized(lock) {
            while (active < QueueModel.MAX_ACTIVE) {
                val it = model.nextToProcess(settings.shuffle) ?: break
                active++
                it.status = if (it.kind == Kind.YT) ItemStatus.DOWNLOADING else ItemStatus.DECODING
                it.progress = null
                start += it to PrepareRequest(it.uid, it.kind, it.ytId, it.uri, it.size, it.cacheKey)
            }
        }
        if (start.isNotEmpty()) requestPublish()
        for ((it, req) in start) scope.launch { process(it, req) }
    }

    /** Decode for the engine, with its time in the perf log (adb logcat -s DropLinePerf). */
    private suspend fun timedPcm(track: Track, rate: Int): Pcm {
        val t0 = System.nanoTime()
        return source.loadPcm(track, rate).also { perf("decoded “${track.title.take(40)}” in ${(System.nanoTime() - t0) / 1_000_000} ms") }
    }

    private fun perf(msg: String) { runCatching { android.util.Log.i("DropLinePerf", msg) } }

    private suspend fun process(it: Item, req: PrepareRequest) {
        try {
            val t0 = System.nanoTime()
            val a = source.prepare(req) { st, p ->
                synchronized(lock) { if (it.status != ItemStatus.ERROR) { it.status = st; it.progress = p } }
                requestPublish()
            }
            perf("prepared “${it.title.take(40)}” in ${(System.nanoTime() - t0) / 1_000_000} ms (${"%.1f".format(Locale.US, a.bpm)} BPM ${a.key.camelot})")
            synchronized(lock) { model.ready(it, a) }
            if (it.requested) replanForRequest(it.uid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val retryable = (e as? YouTubeException)?.retryable ?: !((e as? com.dropline.autodj.decode.DecodeException)?.permanent ?: false)
            val delayMs = synchronized(lock) { model.processFailed(it, friendly(e), retryable) }
            if (delayMs != null) scope.launch { delay(delayMs + 50); pump() }
        } finally {
            synchronized(lock) { active-- }
            requestPublish()
            pump()
        }
    }

    /** A requested song finished loading: if the mix already planned doesn't go into it (or an earlier request), plan again. */
    private fun replanForRequest(uid: Long) {
        val e = engine ?: return
        val p = e.snapshot().plan?.takeIf { !it.swapped } ?: return
        val again = synchronized(lock) { model.requestShouldReplan(uid, p.incoming.track.uid) }
        if (again) e.replan()   // too late (mix already started) is fine: the request is simply the song after that
    }

    // ================================================================ engine hooks
    private val hooks = object : EngineHooks {
        override fun pickNext(current: MixTrack?): MixTrack? {
            val r = synchronized(lock) {
                val it = model.pickNext(current?.track?.uid, current?.a, settings, replay) ?: return@synchronized null
                enginePickAfter = current?.track?.uid
                MixTrack(it.toTrack(), it.analysis!!)
            }
            requestPublish()
            return r
        }

        override suspend fun loadBuffer(track: Track): Pcm {
            val rate = engine?.sampleRate ?: error("engine not running")
            return pcm.get(track.uid) { timedPcm(track, rate) }
        }

        override fun shouldReplan(plan: PlanInfo): Boolean = synchronized(lock) {
            model.shouldReplan(plan.outgoing.track.uid, plan.outgoing.a, plan.incoming.track.uid, settings)
        }

        override fun onEvent(event: EngineEvent) = handleEvent(event)
    }

    /** web hooks.onEvent: engine events -> queue statuses + log. */
    fun handleEvent(event: EngineEvent) {
        var meta = false
        when (event) {
            is EngineEvent.TrackStart -> {
                synchronized(lock) { model.onTrackStart(event.track.track.uid, event.prev?.track?.uid, event.plan?.label) }
                meta = true
                schedulePrefetch(event.track)
            }
            is EngineEvent.Planned -> {
                val p = event.plan
                val A = p.outgoing.a; val B = p.incoming.a
                val keys = "${A.key.camelot}→${B.key.camelot}"
                val bpms = String.format(Locale.US, "%.1f→%.1f BPM", A.bpm, B.bpm)
                synchronized(lock) { model.onPlanned(p.outgoing.track.title, p.incoming.track.uid, p.label, keys, bpms) }
                meta = true
            }
            is EngineEvent.PlanCancelled -> {
                synchronized(lock) { model.onPlanCancelled(event.plan.incoming.track.uid) }
                meta = true
            }
            is EngineEvent.TrackEnd -> synchronized(lock) { model.markPlayed(event.track.track.uid) }
            is EngineEvent.LoadSlow -> log("“${event.track.track.title}” is taking long to download — trying again shortly")
            is EngineEvent.LoadError -> {
                pcm.evict(event.track.track.uid)
                synchronized(lock) { model.onLoadError(event.track.track.uid, friendly(event.error)) }
            }
            EngineEvent.BetterCandidate -> log("A better-matching track just finished analysing — re-planning the mix")
            is EngineEvent.Loading, EngineEvent.StateChanged -> {}
        }
        requestPublish()
        if (meta) scope.launch { pushPartyMeta() }
    }

    /**
     * web prefetch: ~300 ms after a track starts, pick the likely next track and decode it into the
     * PCM cache, so the next mix — or a Skip — never waits for decoding. pickNext then reuses that
     * pick while it is still valid.
     * Deviation from web/app.js (which bails out while `engine.plan` is set): after a mixed
     * transition the engine keeps the swapped plan until the outgoing tail is free (tFree), so that
     * check would only ever let the very first track prefetch. Here a swapped plan doesn't block it.
     */
    private fun schedulePrefetch(started: MixTrack) {
        scope.launch {
            delay(prefetchDelayMs)
            val e = engine ?: return@launch
            val snap = e.snapshot()
            val p = snap.plan
            if (snap.current?.track?.uid != started.track.uid || (p != null && !p.swapped)) return@launch
            val pick = synchronized(lock) {
                // the engine already picked (and is loading) the track after this one: that load is the prefetch.
                // Choosing again would, with shuffle, roll a different track and decode two at once.
                if (enginePickAfter == started.track.uid) return@synchronized null
                val it = model.choose(started.track.uid, started.a, settings, replay) ?: return@synchronized null
                model.prefetch = started.track.uid to it.uid
                it.toTrack()
            } ?: return@launch
            requestPublish()
            try { pcm.get(pick.uid) { timedPcm(pick, e.sampleRate) } } catch (c: CancellationException) { throw c } catch (_: Throwable) {}
        }
    }

    /** Uid of the track the engine last picked a successor for (null = the first track). Guarded by [lock]. */
    private var enginePickAfter: Long? = null

    @Volatile private var warming = false

    /**
     * Before Start: pick the first track and decode it into the PCM cache as soon as one is ready, so
     * pressing Start plays straight away instead of waiting for a whole-file decode (seconds on a phone).
     */
    private fun warmFirstTrack() {
        if (engine != null || warming) return
        val rate = host.outputRate ?: return
        val pick = synchronized(lock) {
            val pf = model.prefetch
            if (pf != null && pf.first == QueueModel.BEFORE_START && model.find(pf.second)?.status == ItemStatus.READY) return
            val it = model.choose(null, null, settings, replay) ?: return
            model.prefetch = QueueModel.BEFORE_START to it.uid
            it.toTrack()
        }
        warming = true
        scope.launch {
            try { pcm.get(pick.uid) { timedPcm(pick, rate) } }
            catch (c: CancellationException) { throw c } catch (_: Throwable) {}
            finally { warming = false }
        }
    }

    // ================================================================ transport
    override fun playPause() {
        val e = engine
        if (e == null) startEngine() else setPlaying(!e.isRunning)
    }

    private fun startEngine() {
        synchronized(engineLock) {
            if (engine != null) return
            val e = host.createEngine(hooks)
            e.settings = settings
            e.setVolume(effectiveVolume())
            engine = e
            e.start()
        }
        log("DJ started")
        host.onTransport(true, this)
        requestPublish()
    }

    /** Also used by the media session / audio focus / headset (TransportListener). */
    override fun setPlaying(play: Boolean) {
        // while listening to a party, "pause" (notification, headphones out, another app took over) leaves it
        if (isListening()) { if (!play) leaveParty(); return }
        interrupted = false
        val e = engine
        if (e == null) { if (play) startEngine(); return }
        if (play && !e.isRunning) { e.resume(); host.onTransport(true, this) }
        else if (!play && e.isRunning) { e.pause(); host.onTransport(false, this) }
        requestPublish()
    }

    override fun setDucked(ducked: Boolean) {
        this.ducked = ducked
        engine?.setVolume(effectiveVolume())
        applyListenVolume()
    }

    /** A call or the voice assistant: mute a party stream (and keep the session), or pause the local mix. */
    override fun setInterrupted(interrupted: Boolean) {
        if (isListening()) { this.interrupted = interrupted; applyListenVolume(); return }
        this.interrupted = false
        setPlaying(!interrupted)
    }

    private fun applyListenVolume() {
        val p = party ?: return
        runCatching { p.setListenVolume(if (interrupted) 0f else effectiveVolume()) }
    }

    private fun effectiveVolume() = volume * (if (ducked) 0.25f else 1f)

    override fun skip(): SkipResult {
        val e = engine ?: return SkipResult.IDLE
        val cur = e.snapshot().current ?: return SkipResult.IDLE
        val hasNext = synchronized(lock) {
            model.items.any { it.uid != cur.track.uid && it.analysis != null && it.status != ItemStatus.ERROR && (!it.played || replay) }
        }
        if (!hasNext) { log("Nothing else is ready yet — add more music or wait for downloads"); return SkipResult.IDLE }
        val r = e.skip()
        when (r) {
            SkipResult.SKIPPING -> log("Skipping — dropping into the next song…")
            SkipResult.FINISHING -> log("Skipping — finishing the mix early…")
            SkipResult.QUEUED -> log("Skipping this one as soon as the current mix ends")
            SkipResult.MIXING -> log("A drop is happening right now")
            SkipResult.IDLE -> {}
        }
        return r
    }

    override fun mixNow(): Boolean {
        val e = engine ?: return false
        if (e.snapshot().current == null) return false
        val ok = e.mixNow()
        log(if (ok) "Mixing into the next track at the next phrase…" else "A transition is already in progress")
        return ok
    }

    override fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        engine?.setVolume(effectiveVolume())
        applyListenVolume()
        saveSettings()
    }

    // ================================================================ queue actions
    override fun remove(uid: Long) {
        val e = engine
        if (e != null) {
            val snap = e.snapshot()
            if (snap.decks.any { it.track?.track?.uid == uid }) {
                val p = snap.plan
                var freed = false
                if (p != null && !p.swapped && p.incoming.track.uid == uid) {
                    e.replan()
                    freed = e.snapshot().decks.none { it.track?.track?.uid == uid }
                }
                if (!freed) { log("That track is on a deck right now"); return }
            }
        }
        synchronized(lock) { model.remove(uid) }
        pcm.evict(uid)
        saveQueueSoon()
        requestPublish()
    }

    override fun togglePin(uid: Long) {
        val pinned = synchronized(lock) { model.togglePin(uid) }
        if (pinned) {
            val e = engine
            val p = e?.snapshot()?.plan
            if (e != null && p != null && !p.swapped && p.incoming.track.uid != uid) e.replan()
        }
        requestPublish()
    }

    override fun clearPlayed() {
        val onDeck = engine?.snapshot()?.decks?.mapNotNull { it.track?.track?.uid }?.toSet() ?: emptySet()
        synchronized(lock) { model.clearPlayed(onDeck) }
        saveQueueSoon()
        requestPublish()
    }

    override fun pickAnotherNext() {
        val e = engine ?: return
        val p = e.snapshot().plan
        if (p == null || p.swapped) { log("Nothing planned yet — the next track is picked automatically"); return }
        val uid = p.incoming.track.uid
        val curUid = p.outgoing.track.uid
        // set avoidAfter before cancelling: the engine may build the new plan right after the cancel
        val prev = synchronized(lock) { model.find(uid)?.let { val old = it.avoidAfter; it.avoidAfter = curUid; old } }
        e.replan()
        val still = e.snapshot().plan?.takeIf { !it.swapped }
        if (still != null && still.incoming.track.uid == uid && still.tStart == p.tStart) {
            synchronized(lock) { model.find(uid)?.avoidAfter = prev }
            log("Too late — this mix has already started")
        } else {
            log("Picking a different song than “${p.incoming.track.title}”…")
        }
    }

    // ================================================================ settings
    override fun setStyle(style: Style) {
        settings = settings.withStyle(style)
        engine?.let { it.settings = settings; it.replan() }
        saveSettings()
        requestPublish()
    }

    override fun setCustom(vibe: CustomVibe) {
        val old = settings
        val c = vibe.clean()
        if (c == old.custom) return
        settings = old.copy(custom = c)
        engine?.settings = settings
        saveSettings()
        requestPublish()
        if (settings.style != Style.CUSTOM) return
        if (old.custom?.samePicks(c) != true) customNewSong = true
        customJob?.cancel()
        customJob = scope.launch { delay(CUSTOM_REPLAN_MS); replanCustom() }
    }

    private var customJob: Job? = null
    /** An energy, surprise or tempo setting changed: the next song may change too. */
    @Volatile private var customNewSong = false

    /** Re-plan the coming mix with the new Custom settings. Unless the picking rules changed, the song already lined up stays next. */
    private fun replanCustom() {
        val newSong = customNewSong
        customNewSong = false
        val e = engine ?: return
        val p = e.snapshot().plan?.takeIf { !it.swapped } ?: return
        // set before cancelling: the engine may pick again right after the cancel. (If this mix has already started, nothing is
        // cancelled, and the entry is never used: it only counts while the same song is playing.)
        if (!newSong) synchronized(lock) { model.prefetch = p.outgoing.track.uid to p.incoming.track.uid }
        e.replan()
    }

    override fun setOption(smart: Boolean?, harmonic: Boolean?, fx: Boolean?, replay: Boolean?, shuffle: Boolean?) {
        val old = settings
        settings = old.copy(smart = smart ?: old.smart, harmonic = harmonic ?: old.harmonic, fx = fx ?: old.fx, shuffle = shuffle ?: old.shuffle)
        if (replay != null) this.replay = replay
        if (settings != old) engine?.let { it.settings = settings; it.replan() }
        saveSettings()
        requestPublish()
    }

    // ================================================================ Listen Together
    private fun ensureParty(): PartyApi {
        party?.let { return it }
        synchronized(engineLock) {
            party?.let { return it }
            val p = partyFactory.create({ engine }, scope)
            party = p
            p.setUserName(userName)
            p.setAllowRequests(allowRequests)
            p.setRequestHandler(requestHandler)
            scope.launch {
                p.state.collect { ui ->
                    if (ui.hosting && ui.code != null && ui.code != lastPartyCode) {
                        lastPartyCode = ui.code
                        log("👥 Listen Together started — code ${ui.code}")
                        pushPartyMeta()
                    }
                    if (!ui.hosting) lastPartyCode = null
                    if (!wasListening && ui.joining) { interrupted = false; applyListenVolume(); host.onTransport(true, this@DropLineControllerImpl) }
                    if (wasListening && !ui.joining && engine?.isRunning != true) host.onTransport(false, this@DropLineControllerImpl)
                    wasListening = ui.joining
                    requestPublish()
                }
            }
            return p
        }
    }

    override fun startParty() {
        if (engine == null) startEngine()
        ensureParty().startHost()
    }

    override fun stopParty() {
        val p = party ?: return
        if (p.state.value.hosting) log("👥 Listen Together ended")
        p.stopHost()
    }

    override fun joinParty(code: String) {
        engine?.let { if (it.isRunning) it.pause() }   // don't play two mixes at once
        ensureParty().join(code)                      // once joined, the party collector starts the media service + locks
        requestPublish()
    }

    override fun leaveParty() { party?.leave() }

    // ---- chat + song requests
    override fun setUserName(name: String) {
        val n = PartyChat.cleanName(name).ifEmpty { return }
        userName = n
        scope.launch(ioDispatcher) { runCatching { store.saveUserName(n) } }
        party?.setUserName(n)
        requestPublish()
    }

    override fun sendChat(text: String) { party?.sendChat(text) }
    override fun sendRequest(query: String) { party?.sendRequest(query) }
    override fun setAllowRequests(allow: Boolean) {
        allowRequests = allow
        party?.setAllowRequests(allow)
        requestPublish()
    }

    /** Host side of a listener's song request: search by name, queue it as the next song, say so. */
    private val requestHandler = RequestHandler { from, query, reply ->
        scope.launch {
            val result = try { withTimeoutOrNull(REQUEST_TIMEOUT_MS) { handleRequest(from, query) } ?: RequestResult(false, "That took too long — try again.") }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) { RequestResult(false, "Couldn't look that up: ${friendly(e).take(80)}") }
            reply(result)
        }
    }

    private suspend fun handleRequest(from: String, query: String): RequestResult {
        val full = RequestResult(false, "The request list is full — try again in a bit.")
        if (synchronized(lock) { model.pendingRequests() } >= PartyChat.MAX_PENDING) return full    // cheap early exit, before searching
        // query is a plain song name (Listen Together refused links); the YouTube helper turns plain text into a one-result search
        val found = source.resolve(query).firstOrNull() ?: return RequestResult(false, "Couldn't find “${query.take(40)}” on YouTube.")
        val item = synchronized(lock) {
            // the check that counts: the same lock as the add, so concurrent requests can't all slip past the cap while resolving
            if (model.pendingRequests() >= PartyChat.MAX_PENDING) return full
            val it = model.addRequested(found, from)
            if (it != null) model.log("👥 $from requested “${cleanTitle(it.title)}”")
            it
        } ?: return RequestResult(false, "“${cleanTitle(found.title).take(60)}” is playing right now.")
        pump()
        saveQueueSoon()
        requestPublish()
        // already analysed (cached / earlier song): plan it in at once; else process() does it when the download ends
        if (item.status == ItemStatus.READY || item.status == ItemStatus.NEXT) replanForRequest(item.uid)
        val shown = cleanTitle(item.title)
        return RequestResult(true, "Queued “${shown.take(60)}” — it plays next.", shown)
    }

    private fun pushPartyMeta() {
        val p = party ?: return
        if (!p.state.value.hosting) return
        val snap = try { engine?.snapshot() } catch (t: Throwable) { null }
        runCatching { p.setMeta(StateMapper.partyMeta(snap)) }
    }

    // ================================================================ persistence
    private fun saveSettings() {
        val s = settings
        val saved = SavedSettings(s.style.id, s.smart, s.harmonic, s.fx, replay, volume, s.shuffle, s.custom)
        scope.launch(ioDispatcher) { runCatching { store.saveSettings(saved) } }
    }

    private fun saveQueueSoon() {
        synchronized(lock) {
            persistJob?.cancel()
            persistJob = scope.launch(ioDispatcher) {
                delay(300)
                val list = synchronized(lock) {
                    model.items.filter { it.status != ItemStatus.ERROR && it.status != ItemStatus.RESOLVING }.mapNotNull { i ->
                        when (i.kind) {
                            Kind.YT -> i.ytId?.let { SavedItem("yt", ytId = it, title = i.title, channel = i.channel, duration = i.duration) }
                            Kind.FILE -> i.uri?.let { SavedItem("file", uri = it, size = i.size, title = i.title, channel = i.channel, duration = i.duration) }
                        }
                    }
                }
                runCatching { store.saveQueue(list) }
            }
        }
    }

    /** For tests / process teardown. */
    fun release() {
        runCatching { party?.release() }
        engine?.release()
        host.release()
        scope.cancel()
    }

    /** Test hook: run [block] on the model under the lock. */
    fun <T> withModel(block: (QueueModel) -> T): T = synchronized(lock) { block(model) }

    companion object {
        /** A listener's song request (search + queue) gets this long before it is answered with a failure. */
        private const val REQUEST_TIMEOUT_MS = 30_000L
        /** Custom vibe: how long after the last change the planned mix is re-planned (a drag is many changes). */
        private const val CUSTOM_REPLAN_MS = 350L
        private val URL_RE = Regex("https?://\\S+")
        private val AUDIO_RE = Regex("\\.(mp3|m4a|aac|wav|flac|ogg|oga|opus|webm|aif|aiff|wma|mp4|3gp|amr|mka)$", RegexOption.IGNORE_CASE)

        /** web addLinks: one query per line; lines containing URLs contribute each URL. */
        fun parseQueries(text: String): List<String> {
            val out = mutableListOf<String>()
            for (line in text.split(Regex("\n+")).map { it.trim() }.filter { it.isNotEmpty() }) {
                val urls = URL_RE.findAll(line).map { it.value }.toList()
                if (urls.isNotEmpty()) out += urls else out += line
            }
            return out
        }

        fun isAudio(info: LocalFileInfo): Boolean {
            val m = info.mime ?: ""
            return m.startsWith("audio/") || m == "application/ogg" || AUDIO_RE.containsMatchIn(info.title)
        }

        fun fileTitle(name: String) = name.replace(Regex("\\.[^.]+$"), "").replace('_', ' ').ifBlank { name }

        fun friendly(e: Throwable): String {
            val m = (e.message ?: e.javaClass.simpleName).replace(Regex("\u001b\\[[0-9;]*m"), "").trim()
            return when {
                e is OutOfMemoryError -> "Not enough memory to load this track"
                m.isEmpty() -> "Unknown error"
                else -> m.take(200)
            }
        }
    }
}
