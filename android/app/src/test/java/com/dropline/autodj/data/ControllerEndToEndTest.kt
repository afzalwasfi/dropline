package com.dropline.autodj.data

import kotlin.random.Random
import com.dropline.autodj.state.AppState
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.PartyApi
import com.dropline.autodj.state.PartyMeta
import com.dropline.autodj.state.PartyUi
import com.dropline.autodj.state.TransitionUi
import com.dropline.autodj.youtube.YouTubeException
import com.dropline.autodj.youtube.YtItem
import com.dropline.core.engine.CustomVibe
import com.dropline.core.engine.DropLineEngine
import com.dropline.core.engine.EngineHooks
import com.dropline.core.engine.MixEngine
import com.dropline.core.engine.SkipResult
import com.dropline.core.engine.Style
import com.dropline.core.model.Analysis
import com.dropline.core.model.Pcm
import com.dropline.core.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Headless run of the whole platform layer on the PC: controller + queue pipeline + the real
 * DropLineEngine, with fake YouTube / decoder / store / audio host. Audio is "played" by pulling
 * engine.render() in a loop and ticking the engine's control logic, like the audio thread would.
 */
class ControllerEndToEndTest {
    private val sr = 22050
    private val ids = (1..5).map { "vid${it}aaaaaaa".take(11) }
    private val bpms = listOf(124.0, 125.0, 123.0, 126.0, 124.5)

    private val pcmLoads = ConcurrentHashMap<Long, AtomicInteger>()
    private val analyses = ConcurrentHashMap<String, Analysis>()
    @Volatile private var pcmDelayMs = 30L
    private val pcmInFlight = AtomicInteger()
    private val pcmMaxInFlight = AtomicInteger()

    private inner class FakeSource : TrackSource {
        override suspend fun resolve(query: String): List<YtItem> {
            delay(20)
            if (query == "missing") throw YouTubeException("This video is unavailable", "unavailable")
            return ids.mapIndexed { i, id -> YtItem(id, "Song $i (Official Video)", 200.0, "Artist $i") }
        }
        override suspend fun prepare(req: PrepareRequest, onStage: (ItemStatus, Float?) -> Unit): Analysis {
            onStage(ItemStatus.DOWNLOADING, 0.5f); delay(10)
            onStage(ItemStatus.ANALYZING, null)
            val i = ids.indexOf(req.ytId)
            return analyses.getOrPut(req.ytId!!) { TestTracks.analysis(bpm = bpms[i], bars = 72, keyPc = (9 + i * 7) % 12, hookBar = 16) }
        }
        override suspend fun loadPcm(track: Track, sampleRate: Int): Pcm {
            pcmLoads.getOrPut(track.uid) { AtomicInteger() }.incrementAndGet()
            pcmMaxInFlight.accumulateAndGet(pcmInFlight.incrementAndGet(), ::maxOf)
            try { delay(pcmDelayMs) } finally { pcmInFlight.decrementAndGet() }
            return TestTracks.pcm(sampleRate, analyses[track.ytId!!]!!.duration, 80.0 + track.uid * 10)
        }
        override suspend fun describeLocal(uri: String) = LocalFileInfo(uri, "local.mp3", 10L, "audio/mpeg")
    }

    private class MemStore : Store {
        var settings: SavedSettings? = null
        var queue: List<SavedItem> = emptyList()
        override fun loadSettings() = settings
        override fun saveSettings(s: SavedSettings) { settings = s }
        override fun loadQueue() = queue
        override fun saveQueue(items: List<SavedItem>) { queue = items }
    }

    private inner class FakeHost : EngineHost {
        var engine: DropLineEngine? = null
        val transport = CopyOnWriteArrayList<Boolean>()
        override fun createEngine(hooks: EngineHooks): MixEngine = DropLineEngine(sr, hooks, autoTick = false).also { engine = it }
        override fun onTransport(playing: Boolean, listener: TransportListener) { transport += playing }
        override fun release() {}
    }

    private class FakeParty : PartyApi {
        override val state: StateFlow<PartyUi> = MutableStateFlow(PartyUi(hosting = true, code = "ABC123", listeners = 1))
        val metas = CopyOnWriteArrayList<PartyMeta>()
        @Volatile var handler: com.dropline.autodj.state.RequestHandler? = null
        val names = CopyOnWriteArrayList<String>()
        override fun setRequestHandler(handler: com.dropline.autodj.state.RequestHandler?) { this.handler = handler }
        override fun setUserName(name: String) { names += name }
        override fun startHost() {}
        override fun stopHost() {}
        override fun join(code: String) {}
        override fun leave() {}
        override fun setMeta(meta: PartyMeta) { metas += meta }
        override fun release() {}
    }

    private val store = MemStore()
    private val host = FakeHost()
    private val party = FakeParty()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val c = DropLineControllerImpl(FakeSource(), store, host, { _, _ -> party }, scope, prefetchDelayMs = 0, random = Random(7))

    @After fun tearDown() { c.release() }

    private fun waitFor(ms: Long = 5000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private fun state(): AppState { c.publishNow(); return c.state.value }

    /** Render [seconds] of audio, ticking the engine every ~46 ms and letting loads/events settle. */
    private fun play(seconds: Double, onStep: (AppState) -> Unit = {}) {
        val e = host.engine!!
        val buf = FloatArray(1024 * 2)
        val blocks = (seconds * sr / 1024).toInt()
        for (b in 0 until blocks) {
            e.render(buf, 1024)
            for (x in buf) assertTrue("audio must be finite", x.isFinite() && x in -1.01f..1.01f)
            e.tick()
            waitFor(5000, "engine load") { !e.snapshot().busy }
            if (b % 20 == 0) { Thread.sleep(2); onStep(state()) }
        }
    }

    @Test fun fullSetPlaysMixesAndReplays() {
        c.addText("my playlist\nmissing")
        waitFor(what = "5 ready tracks") { state().queue.count { it.status == ItemStatus.READY } == 5 }
        val s0 = state()
        assertEquals(6, s0.queue.size)
        assertEquals(ItemStatus.ERROR, s0.queue.last().status)
        assertTrue(s0.log.any { it.isError && it.text.contains("This video is unavailable") })
        assertTrue(s0.log.any { it.text == "Added 5 tracks from YouTube" })
        assertEquals("Song 0", s0.queue.first().title)
        assertEquals("5 tracks ready — press Start", s0.statusText)
        waitFor(what = "queue persisted") { store.queue.size == 5 }

        c.playPause()
        assertEquals(listOf(true), host.transport)
        c.startParty()   // (fake) Listen Together host: meta must be pushed on every track start
        val phases = HashSet<TransitionUi.Phase>()
        var sawCountdown = false
        val starts = mutableListOf<Long>()
        play(330.0) { st ->
            st.transition?.let { phases += it.phase; if (it.phase == TransitionUi.Phase.WAITING && (it.secondsToStart ?: 0.0) > 0) sawCountdown = true }
            val np = st.nowPlaying
            if (np != null && starts.lastOrNull() != np.uid) starts += np.uid
            if (np != null) {
                assertEquals(ItemStatus.PLAYING, np.status)
                assertTrue(st.statusText, st.statusText.startsWith("Now playing: Song"))
                // match % shown for the other unplayed tracks, never for the playing one
                assertEquals(null, np.matchPct)
            }
            assertTrue("at most one NEXT", st.queue.count { it.status == ItemStatus.NEXT } <= 1)
        }
        val st = state()
        val log = st.log.map { it.text }
        assertTrue(log.toString(), log.count { it.startsWith("▶ Song") } >= 6)
        assertTrue(log.any { it.startsWith("Planned: Song") })
        assertTrue("never-stop replay", log.any { it.startsWith("Queue finished") })
        assertTrue("phases seen: $phases", phases.containsAll(listOf(TransitionUi.Phase.WAITING, TransitionUi.Phase.BLENDING)))
        assertTrue(sawCountdown)
        assertTrue("no instant repeat: $starts", starts.zipWithNext().all { (a, b) -> a != b })
        assertTrue("party meta pushed on track start", party.metas.any { it.title.startsWith("Song") && it.bpm != null })
        // prefetch: the next pick is made + decoded right after each track start and reused by pickNext
        val hits = c.withModel { it.prefetchHits }
        assertTrue("prefetch hits $hits for ${starts.size} starts", hits >= starts.size - 3)
        // each track's PCM is decoded once per play, not again when the mix is planned
        assertTrue("pcm loads $pcmLoads vs starts ${starts.size}", pcmLoads.values.sumOf { it.get() } <= starts.size + 2)
        assertTrue(log.first().length < 400 && st.log.size <= QueueModel.MAX_LOG)

        // pause / resume / skip / pick another
        c.playPause()
        assertEquals("Paused", state().statusText)
        c.playPause()
        play(2.0)
        val before = state().nowPlaying!!.uid
        val r = c.skip()
        assertTrue(r.toString(), r != SkipResult.IDLE)
        play(25.0)
        assertTrue("skip moved on", state().nowPlaying!!.uid != before)
    }

    private class ListenerParty : PartyApi {
        override val state = MutableStateFlow(PartyUi())
        val volumes = CopyOnWriteArrayList<Float>()
        var left = 0
        override fun startHost() {}
        override fun stopHost() {}
        override fun join(code: String) { state.value = PartyUi(joining = true, code = code, status = "Live") }
        override fun leave() { left++; state.value = PartyUi() }
        override fun setMeta(meta: PartyMeta) {}
        override fun setListenVolume(v: Float) { volumes += v }
        override fun release() {}
    }

    /**
     * Shuffle on, engine picks its next track before the prefetch fires (the usual order on a phone:
     * the audio thread ticks every few ms, the prefetch waits 300 ms). The prefetch must not roll a
     * second, different random pick and decode it alongside the engine's own load.
     */
    @Test fun shuffledPrefetchNeverDecodesASecondTrackAlongsideTheEnginesPick() {
        val h = FakeHost()
        pcmDelayMs = 250   // a decode is slower than the prefetch delay, like on a phone
        val lc = DropLineControllerImpl(FakeSource(), MemStore(), h, { _, _ -> party }, scope, prefetchDelayMs = 60, random = Random(11))
        try {
            lc.publishNow()
            assertTrue("shuffle is the default", lc.state.value.settings.shuffle)
            lc.setOption(smart = false)   // every track is a candidate, so two picks really differ
            lc.addText("x")
            waitFor(what = "ready") { lc.publishNow(); lc.state.value.queue.count { it.status == ItemStatus.READY } == 5 }
            lc.playPause()
            val e = h.engine!!
            val buf = FloatArray(1024 * 2)
            val starts = mutableListOf<Long>()
            for (b in 0 until (300.0 * sr / 1024).toInt()) {
                e.render(buf, 1024)
                e.tick()
                waitFor(5000, "engine load") { !e.snapshot().busy }
                e.snapshot().current?.track?.uid?.let { if (starts.lastOrNull() != it) starts += it }
                if (b % 10 == 0) Thread.sleep(3)   // give the (delayed) prefetch real time to fire
            }
            assertTrue("several tracks played: $starts", starts.size >= 4)
            // the prefetch reuses the engine's pick instead of decoding a second track at the same time
            assertEquals("decodes running at once (loads $pcmLoads)", 1, pcmMaxInFlight.get())
        } finally { lc.release() }
    }

    /** A phone call while listening mutes the party stream and keeps the session; it never starts the local mix. */
    @Test fun interruptionWhileListeningKeepsThePartyAndDoesNotStartTheMix() {
        val lp = ListenerParty()
        val h = FakeHost()
        val lc = DropLineControllerImpl(FakeSource(), MemStore(), h, { _, _ -> lp }, scope, prefetchDelayMs = 0, random = Random(7))
        try {
            lc.joinParty("ABC123")
            waitFor(what = "listening + foreground") { lc.isListening() && h.transport.lastOrNull() == true }
            lc.setInterrupted(true)
            assertTrue("stream muted during the call", lp.volumes.last() == 0f)
            lc.setInterrupted(false)
            assertTrue("stream back after the call", lp.volumes.last() > 0f)
            assertTrue("still in the party", lc.isListening() && lp.left == 0)
            assertTrue("local mix never created", h.engine == null)
            lc.setDucked(true)
            assertTrue("ducked stream", lp.volumes.last() in 0.01f..0.3f)
            lc.setDucked(false)
            lc.setPlaying(false)                       // notification pause / headphones out = leave
            assertTrue("left on explicit pause", lp.left == 1)
            waitFor(what = "locks released") { h.transport.lastOrNull() == false }
            assertTrue("local mix still not created", h.engine == null)
        } finally { lc.release() }
    }

    @Test fun pickAnotherNextRerollsThePlannedTrack() {
        c.addText("x")
        waitFor(what = "ready") { state().queue.count { it.status == ItemStatus.READY } == 5 }
        c.playPause()
        play(3.0)
        // wait until a plan exists with time to spare
        var guard = 0
        while (state().engine?.plan == null && guard++ < 200) play(0.5)
        val plan = state().engine!!.plan!!
        val planned = plan.incoming.track.uid
        c.pickAnotherNext()
        play(1.0)
        val now = state()
        assertTrue(now.log.first().text, now.log.any { it.text.startsWith("Picking a different song than") })
        val newPlan = now.engine?.plan
        if (newPlan != null) assertTrue("re-rolled away from $planned", newPlan.incoming.track.uid != planned)
    }

    @Test fun restoresSettingsAndQueue() {
        c.setStyle(com.dropline.core.engine.Style.CLUB)
        c.setOption(replay = false, fx = false)
        c.setVolume(0.5f)
        c.addText("x")
        waitFor(what = "persisted") { store.queue.size == 5 && store.settings?.volume == 0.5f && store.settings?.replay == false }
        val c2 = DropLineControllerImpl(FakeSource(), store, FakeHost(), { _, _ -> FakeParty() }, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        try {
            c2.publishNow()
            val s = c2.state.value
            assertEquals(com.dropline.core.engine.Style.CLUB, s.settings.style)
            assertEquals(false, s.settings.fx)
            assertEquals(false, s.replay)
            assertEquals(5, s.queue.size)
            assertTrue(s.log.any { it.text == "Restored 5 tracks from last session" })
        } finally { c2.release() }
    }

    // ------------------------------------------------------------ Custom vibe
    @Test fun customSettingsAreSavedAndRestored() {
        c.setStyle(Style.CLUB)
        c.setStyle(Style.CUSTOM)
        assertEquals("starts from the vibe that was on", CustomVibe.PRESETS[Style.CLUB], state().settings.custom)
        val mine = CustomVibe(minSec = 60, maxSec = 95, blend = 12, vary = true, flow = "down", wEcho = 40)
        c.setCustom(mine.copy(vocal = 90))                          // out of range: repaired
        waitFor(what = "persisted") { store.settings?.custom == mine.copy(vocal = 40) }
        val c2 = DropLineControllerImpl(FakeSource(), store, FakeHost(), { _, _ -> FakeParty() }, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        try {
            c2.publishNow()
            assertEquals(Style.CUSTOM, c2.state.value.settings.style)
            assertEquals(mine.copy(vocal = 40), c2.state.value.settings.custom)
        } finally { c2.release() }
    }

    @Test fun settingsSavedByAnOlderVersionStillLoad() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val s = json.decodeFromString(SavedSettings.serializer(), """{"style":"energy","fx":false}""")
        assertEquals("energy", s.style); assertEquals(null, s.custom)
        assertEquals(CustomVibe(blend = 16), json.decodeFromString(CustomVibe.serializer(), """{"blend":16,"somethingNew":1}"""))
    }

    @Test fun changingACustomSettingWhilePlayingReplansWithTheSameNextSong() {
        c.setStyle(Style.CUSTOM)
        c.addText("x")
        waitFor(what = "ready") { state().queue.count { it.status == ItemStatus.READY } == 5 }
        c.playPause()
        play(3.0)
        var guard = 0
        while (state().engine?.plan == null && guard++ < 200) play(0.5)
        val old = state().engine!!.plan!!
        assertTrue("planned ahead", !old.swapped)
        for (b in listOf(12, 8, 4)) c.setCustom(c.state.value.settings.custom!!.copy(blend = b, wBlend = 0, wFilter = 100))
        Thread.sleep(700)                                            // the re-plan waits for the last change
        guard = 0
        while (state().engine?.plan == null && guard++ < 50) play(0.2)
        val new = state().engine!!.plan!!
        assertEquals("the song lined up stays next", old.incoming.track.uid, new.incoming.track.uid)
        assertEquals("the new settings are used: ${new.label}", "cut", new.kind)
    }

    // ------------------------------------------------------------ Listen Together song requests
    @Test fun listenerRequestBecomesTheQueuedNextSong() {
        c.startParty()
        waitFor(what = "request handler") { party.handler != null }
        assertTrue("a Guest-NNNN name is passed to the party", party.names.single().matches(Regex("Guest-\\d{4}")))
        val replies = java.util.concurrent.LinkedBlockingQueue<com.dropline.autodj.state.RequestResult>()
        party.handler!!.onRequest("Sam", "song zero") { replies.add(it) }
        val r = replies.poll(5, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("no answer to the request")
        assertTrue(r.message, r.ok)
        assertEquals("Song 0", r.title)                               // search result, tidied like every title
        c.withModel { m ->
            val it = m.items.single()
            assertTrue(it.requested && it.pinned); assertEquals("Sam", it.requestedBy); assertEquals(ids[0], it.ytId)
        }
        waitFor(what = "request downloaded + analysed") { state().queue.single().status.let { it == ItemStatus.READY || it == ItemStatus.NEXT || it == ItemStatus.PLAYING } }
        // asking for the same song again does not add it twice
        party.handler!!.onRequest("Kim", "song zero") { replies.add(it) }
        assertTrue(replies.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!.ok)
        assertEquals(1, c.withModel { it.items.size })
    }

    @Test fun failedSearchIsAnsweredNotQueued() {
        c.startParty()
        waitFor(what = "request handler") { party.handler != null }
        val replies = java.util.concurrent.LinkedBlockingQueue<com.dropline.autodj.state.RequestResult>()
        party.handler!!.onRequest("Sam", "missing") { replies.add(it) }
        val r = replies.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
        assertTrue(!r.ok && r.message.isNotBlank())
        assertEquals(0, c.withModel { it.items.size })
    }
}
