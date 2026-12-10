package com.dropline.autodj.data

import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.TransitionUi
import com.dropline.core.engine.DeckSnapshot
import com.dropline.core.engine.EngineSnapshot
import com.dropline.core.engine.PlanInfo
import com.dropline.core.engine.Settings
import com.dropline.core.model.MixTrack
import com.dropline.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StateMapperTest {
    private val a = MixTrack(Track(1, "Out Song", "Chan A", ytId = "aaaaaaaaaaa"), TestTracks.analysis(bpm = 124.0, keyPc = 9, mode = "minor"))   // 8A
    private val b = MixTrack(Track(2, "In Song", "Chan B"), TestTracks.analysis(bpm = 126.0, keyPc = 4, mode = "minor"))                     // 9A

    private fun plan(kind: String = "blend", keyScore: Double = 0.9, swapped: Boolean = false) = PlanInfo(
        kind = kind, variant = "blend", label = "Beatmatched 8-bar blend + bass swap", outgoing = a, incoming = b, outDeck = 0, inDeck = 1,
        bars = 8, exitBar = 40, entryBar = 32, keyScore = keyScore, rateOut = 1.008, rateIn = 0.992,
        tStart = 100.0, tSwap = 115.0, tEnd = 120.0, tFree = 121.0, swapped = swapped,
    )

    private fun deck(i: Int, t: MixTrack?, rate: Double = 1.0) = DeckSnapshot(i, t, 10.0, rate, 1f, 1f, 1f, 0f, 0f, 1f, "LIVE")
    private fun snap(now: Double, p: PlanInfo?, running: Boolean = true) =
        EngineSnapshot(now, running, a, p, listOf(deck(0, a, 1.008), deck(1, p?.incoming)), 125.0, false)

    @Test fun waitingPhase() {
        val t = StateMapper.transition(snap(90.0, plan()))!!
        assertEquals("Beatmatched 8-bar blend + bass swap", t.label)
        assertEquals(TransitionUi.Phase.WAITING, t.phase)
        assertEquals("8A → 9A ✓ harmonic · 125.0 BPM locked", t.detail)
        assertEquals(10.0, t.secondsToStart!!, 1e-9)
        assertEquals(0f, t.progress)
    }

    @Test fun blendingPhase() {
        val t = StateMapper.transition(snap(110.0, plan()))!!
        assertEquals(TransitionUi.Phase.BLENDING, t.phase)
        assertEquals("Bass swap in 5.0 s · 8A → 9A ✓ harmonic", t.detail)
        assertEquals(0.5f, t.progress, 1e-6f)
        assertNull(t.secondsToStart)
    }

    @Test fun swappedPhaseAndCutTexts() {
        val t = StateMapper.transition(snap(118.0, plan(swapped = true)))!!
        assertEquals(TransitionUi.Phase.SWAPPED, t.phase)
        assertEquals("Now: In Song · 8A → 9A ✓ harmonic", t.detail)
        assertEquals(0.9f, t.progress, 1e-6f)
        val cut = StateMapper.transition(snap(90.0, plan(kind = "cut", keyScore = 0.3)))!!
        assertEquals("8A → 9A ⚠ clash · 124 → 126 BPM", cut.detail)
        val drop = StateMapper.transition(snap(110.0, plan(kind = "cut", keyScore = 0.6)))!!
        assertTrue(drop.detail, drop.detail.startsWith("Drop in 5.0 s · 8A → 9A ~ compatible"))
        assertNull(StateMapper.transition(snap(10.0, null)))
    }

    @Test fun statusTexts() {
        val m = QueueModel()
        assertEquals("Add music, then press Start", StateMapper.statusText(m.items, null, false))
        val x = m.addYt("aaaaaaaaaaa", "x", "c", null); m.ready(x, TestTracks.analysis())
        val y = m.addYt("bbbbbbbbbbb", "y", "c", null); y.status = ItemStatus.DOWNLOADING
        assertEquals("1 track ready · preparing 1 more — press Start", StateMapper.statusText(m.items, null, false))
        assertEquals("Now playing: Out Song", StateMapper.statusText(m.items, snap(1.0, null), true))
        assertEquals("Paused", StateMapper.statusText(m.items, snap(1.0, null, running = false), true))
    }

    @Test fun matchPercentOnlyForUnplayedOtherTracksWithSmartOn() {
        val m = QueueModel()
        val x = m.addYt("aaaaaaaaaaa", "x", "c", null); m.ready(x, TestTracks.analysis(bpm = 124.0))
        val q = StateMapper.queueItem(x, a.a, 999, Settings(smart = true))
        assertTrue(q.matchPct!! in 80..100)
        assertNull(StateMapper.queueItem(x, a.a, x.uid, Settings(smart = true)).matchPct)
        assertNull(StateMapper.queueItem(x, a.a, 999, Settings(smart = false)).matchPct)
        assertEquals("https://i.ytimg.com/vi/aaaaaaaaaaa/hqdefault.jpg", q.thumbnailUrl)
        assertEquals("8A", q.camelot)
    }

    @Test fun partyMetaUsesTheLiveDeckRate() {
        val meta = StateMapper.partyMeta(snap(90.0, plan()))
        assertEquals("Out Song", meta.title)
        assertEquals(125.0, meta.bpm!!, 1e-9)
        assertEquals("8A", meta.key)
        assertEquals("In Song", meta.next)
        assertEquals("Beatmatched 8-bar blend + bass swap", meta.mix)
        assertEquals("Waiting for the first track…", StateMapper.partyMeta(null).title)
    }

    @Test fun camelotColourMatchesTheWebHsl() {
        // 1A/1B: hsl(140, 85%, 62%) = rgb(75.7, 240.5, 130.7) -> (76, 240, 131) as CSS rounds
        assertEquals(0xFF4CF083, StateMapper.camelotColor(1))
        assertEquals(0xFF444444, StateMapper.camelotColor(null))
    }

    @Test fun parseQueriesLikeAddLinks() {
        assertEquals(
            listOf("daft punk one more time", "https://youtu.be/abc", "https://x.y/z"),
            DropLineControllerImpl.parseQueries("  daft punk one more time \n\nlisten https://youtu.be/abc and https://x.y/z\n"),
        )
        assertEquals("My Song", DropLineControllerImpl.fileTitle("My_Song.mp3"))
    }
}
