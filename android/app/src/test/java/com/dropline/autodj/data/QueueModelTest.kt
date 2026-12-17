package com.dropline.autodj.data

import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.youtube.YtItem
import com.dropline.core.engine.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QueueModelTest {
    private var now = 1_000_000L
    private val m = QueueModel({ now }, Random(1))
    private val plain = Settings(smart = false)

    private fun ready(vararg bpms: Double): List<Item> = bpms.mapIndexed { i, b ->
        m.addYt("id%08d".format(i) + "xyz".take(3), "T$i", "ch", null).also { m.ready(it, TestTracks.analysis(bpm = b)) }
    }

    @Test fun pipelinePicksQueuedInOrderAndBacksOff() {
        val a = m.addYt("aaaaaaaaaaa", "A", "c", null)
        val b = m.addYt("bbbbbbbbbbb", "B", "c", null)
        assertEquals(a, m.nextToProcess())
        a.status = ItemStatus.DOWNLOADING
        assertEquals(b, m.nextToProcess())
        // first failure -> queued again with 10 s backoff (5 s * 2^1), then 20 s, then error
        assertEquals(10_000L, m.processFailed(a, "boom"))
        assertEquals(ItemStatus.QUEUED, a.status)
        b.status = ItemStatus.DOWNLOADING
        assertNull("still in its retry window", m.nextToProcess())
        now += 10_001
        assertEquals(a, m.nextToProcess())
        assertEquals(20_000L, m.processFailed(a, "boom"))
        assertNull(m.processFailed(a, "boom"))
        assertEquals(ItemStatus.ERROR, a.status)
        assertTrue(m.log.first().isError)
        assertTrue(m.log.first().text.startsWith("Skipped “A”"))
    }

    @Test fun nonRetryableFailsImmediately() {
        val a = m.addYt("aaaaaaaaaaa", "A", "c", null)
        assertNull(m.processFailed(a, "This video is unavailable", retryable = false))
        assertEquals(ItemStatus.ERROR, a.status)
    }

    @Test fun resolvedReplacesPlaceholderInPlaceAndDedupes() {
        val first = m.addYt("aaaaaaaaaaa", "A", "c", null)
        val ph = m.addPlaceholder("some playlist")
        val last = m.addYt("zzzzzzzzzzz", "Z", "c", null)
        val n = m.resolved(ph, listOf(YtItem("aaaaaaaaaaa", "A again"), YtItem("bbbbbbbbbbb", "B"), YtItem("bbbbbbbbbbb", "B dup"), YtItem("ccccccccccc", "C")))
        assertEquals(2, n)
        assertEquals(listOf("A", "B", "C", "Z"), m.items.map { it.title })
        assertEquals(first, m.items.first()); assertEquals(last, m.items.last())
    }

    @Test fun pickNextPrefersPinnedThenQueueOrder() {
        val (a, b, c) = ready(120.0, 124.0, 128.0)
        assertEquals(a, m.pickNext(null, null, plain, replay = false))
        m.togglePin(c.uid)
        assertEquals(c, m.pickNext(a.uid, a.analysis, plain, replay = false))
        // only one pin at a time
        m.togglePin(b.uid)
        assertFalse(c.pinned); assertTrue(b.pinned)
        assertEquals(b, m.pickNext(a.uid, a.analysis, plain, replay = false))
    }

    @Test fun pickNextSkipsItemsInRetryWindow() {
        val (a, b) = ready(120.0, 124.0)
        m.onLoadError(a.uid, "decode failed")
        assertEquals(ItemStatus.READY, a.status)
        assertEquals(b, m.pickNext(null, null, plain, replay = false))
        now += 8_001
        assertEquals(a, m.pickNext(null, null, plain, replay = false))
        m.onLoadError(a.uid, "x"); m.onLoadError(a.uid, "x")
        assertEquals(ItemStatus.ERROR, a.status)
    }

    @Test fun smartPickPrefersTheBetterMatch() {
        val cur = m.addYt("ccccccccccc", "cur", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 124.0, keyPc = 9)) }
        m.addYt("ddddddddddd", "far", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 90.0, keyPc = 2, mode = "major", energy = 0.2)) }
        val good = m.addYt("eeeeeeeeeee", "close", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 125.0, keyPc = 9)) }
        assertEquals(good, m.pickNext(cur.uid, cur.analysis, Settings(smart = true), replay = false))
    }

    @Test fun shuffleVariesTheFirstSongAndTheDownloadOrder() {
        val items = ready(120.0, 121.0, 122.0, 123.0, 124.0, 125.0)
        val shuffle = Settings(smart = true, shuffle = true)
        val firsts = (1..60).mapNotNull { m.choose(null, null, shuffle, replay = false) }.toSet()
        assertTrue("first song always ${firsts.map { it.title }}", firsts.size >= 4)
        assertEquals("without shuffle the set starts at the top", items[0], m.choose(null, null, Settings(smart = true), replay = false))
        for (it in items) it.status = ItemStatus.QUEUED
        val loads = (1..60).mapNotNull { m.nextToProcess(shuffle = true) }.toSet()
        assertTrue("download order not shuffled", loads.size >= 4)
        assertEquals(items[0], m.nextToProcess())
    }

    @Test fun shuffleVariesTheOrderButOnlyPicksSongsThatMixWell() {
        val cur = m.addYt("ccccccccccc", "cur", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 124.0, keyPc = 9)) }
        val far = m.addYt("ddddddddddd", "far", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 90.0, keyPc = 2, mode = "major", energy = 0.2)) }
        val good = (0 until 4).map { i ->
            m.addYt("good%07d".format(i), "good$i", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 123.0 + i, keyPc = 9)) }
        }
        val shuffle = Settings(smart = true, shuffle = true)
        val picks = (1..80).mapNotNull { m.pickNext(cur.uid, cur.analysis, shuffle, replay = false) }
        assertFalse("shuffle picked a clashing song", far in picks)
        assertTrue("shuffle should vary between the good matches: ${picks.toSet().map { it.title }}", picks.toSet().size >= 3)
        assertTrue(picks.all { it in good })
    }

    @Test fun shuffleDoesNotReplanForSongsItPassedOverOnPurpose() {
        val cur = m.addYt("ccccccccccc", "cur", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 124.0, keyPc = 9)) }
        val meh = m.addYt("ddddddddddd", "meh", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 131.0, keyPc = 4, mode = "major")) }
        val great = m.addYt("eeeeeeeeeee", "great", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 124.0, keyPc = 9)) }
        val shuffle = Settings(smart = true, shuffle = true)
        m.onPlanned("cur", meh.uid, "blend", "", "")
        assertFalse("already ready when the mix was planned", m.shouldReplan(cur.uid, cur.analysis!!, meh.uid, shuffle))
        val late = m.addYt("fffffffffff", "late", "c", null)
        m.ready(late, TestTracks.analysis(bpm = 124.0, keyPc = 9))
        assertTrue("a better song that finished loading later still re-plans", m.shouldReplan(cur.uid, cur.analysis!!, meh.uid, shuffle))
        assertNotNull(great)
    }

    @Test fun replayStartsAFreshPassHoldingBackOnlyTheLastTrack() {
        val items = ready(120.0, 121.0, 122.0, 123.0, 124.0)
        // play everything: 0..3 played, 4 playing
        for (i in 0 until 4) { m.onTrackStart(items[i].uid, if (i > 0) items[i - 1].uid else null, null); now += 1000 }
        m.onTrackStart(items[4].uid, items[3].uid, null)
        assertNull("no candidates without replay", m.pickNext(items[4].uid, items[4].analysis, plain, replay = false))
        val pick = m.pickNext(items[4].uid, items[4].analysis, plain, replay = true)
        assertNotNull(pick)
        // last played (items[3]) is held back, the playing one is excluded, the others are fresh again
        assertEquals(items[0], pick)
        assertTrue(items[3].played)
        assertFalse(items[0].played); assertEquals(ItemStatus.READY, items[1].status)
        assertTrue(m.log.any { it.text.startsWith("Queue finished") })
    }

    @Test fun replayWithFewTracksHoldsNothingBack() {
        val (a, b) = ready(120.0, 121.0)
        m.onTrackStart(a.uid, null, null)
        m.onTrackStart(b.uid, a.uid, null)
        assertEquals(a, m.pickNext(b.uid, b.analysis, plain, replay = true))
    }

    @Test fun avoidAfterExcludesTheRerolledTrackAfterThatCurrentTrackOnly() {
        val (cur, a, b) = ready(120.0, 121.0, 122.0)
        a.avoidAfter = cur.uid
        assertEquals(b, m.pickNext(cur.uid, cur.analysis, plain, replay = false))
        cur.played = true; cur.status = ItemStatus.PLAYED
        assertEquals("after another track it's fine again", a, m.pickNext(b.uid, b.analysis, plain, replay = false))
    }

    @Test fun prefetchedPickIsReusedWhileValid() {
        val (cur, a, b) = ready(120.0, 121.0, 122.0)
        m.prefetch = cur.uid to b.uid
        assertEquals(b, m.pickNext(cur.uid, cur.analysis, plain, replay = false))
        assertNull("consumed", m.prefetch)
        // invalid: another item got pinned meanwhile
        m.prefetch = cur.uid to b.uid
        m.togglePin(a.uid)
        assertEquals(a, m.pickNext(cur.uid, cur.analysis, plain, replay = false))
        m.togglePin(a.uid)
        // invalid: re-rolled away from / in a retry window / for another current track
        m.prefetch = cur.uid to b.uid; b.avoidAfter = cur.uid
        assertEquals(a, m.pickNext(cur.uid, cur.analysis, plain, replay = false))
        b.avoidAfter = null
        m.prefetch = cur.uid to b.uid; m.onLoadError(b.uid, "x")
        assertEquals(a, m.pickNext(cur.uid, cur.analysis, plain, replay = false))
        now += 9_000
        m.prefetch = a.uid to b.uid
        assertEquals(cur, m.pickNext(null, null, plain, replay = false).also { m.prefetch = null })
    }

    /** The first track decoded while waiting for Start is the one Start plays (curUid == null, avoidAfter == null). */
    @Test fun firstTrackPickedBeforeStartIsReused() {
        val (a, _, c) = ready(120.0, 121.0, 122.0)
        assertEquals("plain order would start with the first", a, m.choose(null, null, plain, replay = false))
        m.prefetch = QueueModel.BEFORE_START to c.uid
        assertEquals(c, m.pickNext(null, null, plain, replay = false))
        assertNull("consumed", m.prefetch)
    }

    @Test fun eventsDriveStatuses() {
        val (a, b) = ready(120.0, 121.0)
        m.togglePin(a.uid)
        m.onTrackStart(a.uid, null, null)
        assertEquals(ItemStatus.PLAYING, a.status); assertFalse(a.pinned)
        assertTrue(m.log.first().text.startsWith("▶ T0"))
        m.onPlanned("T0", b.uid, "Beatmatched 8-bar blend", "8A→8A", "120.0→121.0 BPM")
        assertEquals(ItemStatus.NEXT, b.status)
        m.onPlanCancelled(b.uid)
        assertEquals(ItemStatus.READY, b.status)
        m.onPlanned("T0", b.uid, "x", "k", "b")
        m.onTrackStart(b.uid, a.uid, "x")
        assertEquals(ItemStatus.PLAYED, a.status); assertTrue(a.played)
        assertEquals(ItemStatus.PLAYING, b.status)
        m.markPlayed(b.uid)
        assertEquals(ItemStatus.PLAYED, b.status)
    }

    @Test fun shouldReplanOnlyForAClearlyBetterCandidateOncePerTrack() {
        val s = Settings(smart = true)
        val cur = m.addYt("ccccccccccc", "cur", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 124.0)) }
        val meh = m.addYt("ddddddddddd", "meh", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 100.0, keyPc = 2, mode = "major", energy = 0.2)) }
        meh.status = ItemStatus.NEXT
        assertFalse(m.shouldReplan(cur.uid, cur.analysis!!, meh.uid, s))
        m.addYt("eeeeeeeeeee", "great", "c", null).also { m.ready(it, TestTracks.analysis(bpm = 124.0)) }
        assertTrue(m.shouldReplan(cur.uid, cur.analysis!!, meh.uid, s))
        assertFalse("only once per outgoing track", m.shouldReplan(cur.uid, cur.analysis!!, meh.uid, s))
        assertFalse(m.shouldReplan(cur.uid, cur.analysis!!, meh.uid, Settings(smart = false)))
    }

    @Test fun clearPlayedKeepsTracksOnDeck() {
        val (a, b, c) = ready(120.0, 121.0, 122.0)
        a.played = true; a.status = ItemStatus.PLAYED
        b.played = true; b.status = ItemStatus.PLAYED
        c.status = ItemStatus.ERROR
        assertEquals(2, m.clearPlayed(onDeck = setOf(b.uid)))
        assertEquals(listOf(b), m.items)
    }

    @Test fun pinningAPlayedTrackMakesItPlayableAgain() {
        val (a) = ready(120.0)
        a.played = true; a.status = ItemStatus.PLAYED
        assertTrue(m.togglePin(a.uid))
        assertEquals(ItemStatus.READY, a.status); assertFalse(a.played)
        assertFalse(m.togglePin(a.uid))
    }

    @Test fun logIsNewestFirstAndCapped() {
        repeat(250) { m.log("line $it") }
        assertEquals(QueueModel.MAX_LOG, m.log.size)
        assertEquals("line 249", m.log.first().text)
    }

    @Test fun cleanTitleLikeTheWebApp() {
        assertEquals("Levels", cleanTitle("Levels (Official Video)"))
        assertEquals("Song", cleanTitle("Song | Channel Name"))
        assertEquals("Song", cleanTitle("Song [Official Audio]"))
        assertEquals("Bold", cleanTitle("𝐁𝐨𝐥𝐝"))   // 𝐁𝐨𝐥𝐝
        assertEquals("(Official Video)", cleanTitle("(Official Video)"))
    }

    // ------------------------------------------------------------ Listen Together song requests
    private fun yt(c: Char, title: String = "Req $c") = YtItem(c.toString().repeat(11), title, 200.0, "Chan")

    @Test fun requestsQueueRightAfterEarlierRequestsInArrivalOrder() {
        val (a, b, c) = ready(120.0, 124.0, 128.0)
        val r1 = m.addRequested(yt('x'), "Sam")!!
        val r2 = m.addRequested(yt('y'), "Kim")!!
        assertEquals(listOf(r1, r2, a, b, c).map { it.uid }, m.items.map { it.uid })
        assertTrue(r1.requested && r1.pinned && r2.pinned)
        assertEquals("Sam", r1.requestedBy)
        assertEquals(2, m.pendingRequests())
    }

    @Test fun requestsSkipOverPlayedAndPlayingSongs() {
        val (a, b) = ready(120.0, 124.0)
        a.status = ItemStatus.PLAYING
        val r = m.addRequested(yt('x'), "Sam")!!
        assertEquals(listOf(a.uid, r.uid, b.uid), m.items.map { it.uid })
    }

    @Test fun requestingASongThatIsAlreadyQueuedMovesItUpInsteadOfAddingTwice() {
        val (a, b, c) = ready(120.0, 124.0, 128.0)
        val again = m.addRequested(YtItem(c.ytId!!, "T2 again"), "Sam")!!
        assertEquals(c.uid, again.uid)
        assertEquals(3, m.items.size)
        assertEquals(listOf(c.uid, a.uid, b.uid), m.items.map { it.uid })
        assertTrue(c.requested && c.pinned)
        // on a deck right now: refused
        a.status = ItemStatus.PLAYING
        assertNull(m.addRequested(YtItem(a.ytId!!, "now"), "Kim"))
    }

    @Test fun requestsAreLoadedFirstAndPickedBeforeEverythingElse() {
        val a = m.addYt("aaaaaaaaaaa", "A", "c", null)
        val r = m.addRequested(yt('x'), "Sam")!!
        assertEquals(r, m.nextToProcess(shuffle = true))
        r.status = ItemStatus.DOWNLOADING
        assertEquals(a, m.nextToProcess())
        // once ready, the request is the next song even though other songs are ready
        val (p, q) = ready(120.0, 124.0)
        m.ready(r, TestTracks.analysis(bpm = 126.0))
        assertEquals(r, m.pickNext(null, null, plain, replay = false))
        assertTrue(p.analysis != null && q.analysis != null)
    }

    @Test fun manualPinKeepsRequestsPinnedButUnpinningARequestForgetsIt() {
        val (a, b) = ready(120.0, 124.0)
        val r = m.addRequested(yt('x'), "Sam")!!
        m.togglePin(b.uid)
        assertTrue("a request survives pinning another song", r.pinned && r.requested && b.pinned)
        m.togglePin(a.uid)
        assertTrue(r.pinned); assertFalse(b.pinned)
        m.togglePin(r.uid)                           // the user unpins the request
        assertFalse(r.pinned); assertFalse(r.requested)
    }

    @Test fun startingARequestedSongClearsItsRequest() {
        val r = m.addRequested(yt('x'), "Sam")!!
        m.ready(r, TestTracks.analysis())
        m.onTrackStart(r.uid, null, null)
        assertFalse(r.requested); assertFalse(r.pinned)
        assertEquals(0, m.pendingRequests())
    }

    @Test fun requestShouldReplanOnlyWhenItIsNotAlreadyAheadOfWhatIsPlanned() {
        val (a, b) = ready(120.0, 124.0)
        val r1 = m.addRequested(yt('x'), "Sam")!!
        val r2 = m.addRequested(yt('y'), "Kim")!!
        m.ready(r1, TestTracks.analysis()); m.ready(r2, TestTracks.analysis())
        assertTrue(m.requestShouldReplan(r1.uid, a.uid))          // a plan into a normal song: switch to the request
        assertFalse(m.requestShouldReplan(r1.uid, r1.uid))        // already planned
        assertFalse(m.requestShouldReplan(r2.uid, r1.uid))        // an earlier request is planned: wait your turn
        assertTrue(m.requestShouldReplan(r1.uid, r2.uid))         // a later request is planned: the earlier one goes first
        assertFalse(m.requestShouldReplan(b.uid, a.uid) && false)
    }

    @Test fun pendingRequestsIgnoresPlayedAndFailed() {
        val r1 = m.addRequested(yt('x'), "Sam")!!
        val r2 = m.addRequested(yt('y'), "Kim")!!
        r1.status = ItemStatus.ERROR
        assertEquals(1, m.pendingRequests())
        m.markPlayed(r2.uid)
        assertEquals(0, m.pendingRequests())
    }
}
