package com.dropline.core.engine

import com.dropline.core.model.MixTrack
import com.dropline.core.model.Pcm
import com.dropline.core.model.Track
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertTrue

/** The real threaded setup: own control thread, IO loads, audio thread calling render(). */
class ThreadingSmokeTest {
    @Test
    fun controlThreadEventsAndSoftLoadTimeout() {
        val (a1, p1) = EngineFixtures.synthTrack(126.0, 6, seed = 1, hookBar = 0) // ~14 s: load limit = max(4, left - 4) s
        val (a2, p2) = EngineFixtures.synthTrack(127.0, 40, seed = 2)
        val m1 = MixTrack(Track(1, "one"), a1); val m2 = MixTrack(Track(2, "two"), a2)
        val events = java.util.concurrent.CopyOnWriteArrayList<Pair<String, EngineEvent>>()
        val hooks = object : EngineHooks {
            override fun pickNext(current: MixTrack?): MixTrack = if (current == null) m1 else m2
            override suspend fun loadBuffer(track: Track): Pcm {
                if (track.uid == 2L) Thread.sleep(20_000) // a blocking decode that never finishes in time
                return if (track.uid == 1L) p1 else p2
            }
            override fun onEvent(event: EngineEvent) { events.add(Thread.currentThread().name to event) }
        }
        val engine = DropLineEngine(44100, hooks)
        val stop = AtomicBoolean(false)
        val audio = Thread {
            // paced at real time (like an audio device), so track one doesn't play out before the slow load times out
            val buf = FloatArray(1024)
            val w0 = System.nanoTime(); var frames = 0L
            while (!stop.get()) {
                engine.render(buf, 512); frames += 512
                val ahead = frames * 1000 / 44100 - (System.nanoTime() - w0) / 1_000_000
                if (ahead > 0) Thread.sleep(ahead)
            }
        }
        audio.start()
        engine.start(); engine.start() // idempotent
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 16000 && events.none { it.second is EngineEvent.LoadSlow }) Thread.sleep(50)
        val snap = engine.snapshot()
        val spec = engine.spectrum()
        stop.set(true); audio.join()
        engine.release()
        println("events: ${events.map { it.first + ":" + it.second::class.simpleName }}  now=${"%.1f".format(snap.now)} decks=${snap.decks.map { it.role }} spectrumMax=${spec.max()}")
        assertTrue(events.any { it.second is EngineEvent.TrackStart }, "no TrackStart")
        assertTrue(events.any { it.second is EngineEvent.Loading })
        assertTrue(events.any { it.second is EngineEvent.LoadSlow }, "blocking load was not timed out")
        assertTrue(events.all { it.first.startsWith("DropLine-engine") }, "events not on the control thread")
        assertTrue(snap.decks.any { it.role == "LIVE" })
        assertTrue(spec.max() > 0f)
    }
}
