package com.dropline.autodj.youtube

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class YouTubeTest {
    private class FakeBridge(val resolveReply: String = "", val downloadReply: String = "") : YouTubeBridge {
        val cancelled = mutableListOf<String>()
        var block: CountDownLatch? = null
        override fun resolveJson(query: String) = resolveReply
        override fun downloadJson(id: String, destDir: String, progress: ProgressSink): String {
            progress.onProgress(0.5); progress.onProgress(1.0)
            block?.await(5, TimeUnit.SECONDS)
            return downloadReply
        }
        override fun cancel(id: String) { cancelled += id; block?.countDown() }
    }

    @Test fun parsesResolveItemsAndDropsBadIds() {
        val json = """{"ok":true,"items":[{"id":"dQw4w9WgXcQ","title":"Never","duration":213.0,"channel":"Rick"},
            {"id":"bad","title":"x","duration":null,"channel":""},{"id":"dQw4w9WgXcQ","title":"dup","duration":1,"channel":""},
            {"id":"aaaaaaaaaaa","title":"No duration","duration":null,"channel":"C","extra":1}]}"""
        val r = YouTube.parseResolve(json)
        assertEquals(listOf("dQw4w9WgXcQ", "aaaaaaaaaaa"), r.map { it.id })
        assertEquals(213.0, r[0].duration!!, 0.0)
        assertEquals(null, r[1].duration)
    }

    @Test fun mapsErrorsToFriendlyExceptions() {
        try {
            YouTube.parseResolve("""{"ok":false,"error":"YouTube is asking to confirm you're not a bot","kind":"bot"}""")
            fail()
        } catch (e: YouTubeException) {
            assertEquals("bot", e.kind); assertTrue(e.retryable)
            assertTrue(e.message!!.contains("not a bot"))
        }
        try {
            YouTube.parseDownload("""{"ok":false,"error":"This video is unavailable","kind":"unavailable"}""")
            fail()
        } catch (e: YouTubeException) { assertFalse(e.retryable) }
        try { YouTube.parseResolve("garbage"); fail() } catch (e: YouTubeException) { assertEquals("Unexpected reply from the YouTube helper", e.message) }
    }

    @Test fun downloadReportsProgressAndPath() = runBlocking {
        val yt = YouTube(FakeBridge(downloadReply = """{"ok":true,"path":"/x/dQw4w9WgXcQ.m4a","ext":"m4a","acodec":"mp4a.40.2"}"""))
        val seen = mutableListOf<Float>()
        val f = yt.download("dQw4w9WgXcQ", File(System.getProperty("java.io.tmpdir"), "dl-test")) { seen += it }
        assertEquals("dQw4w9WgXcQ.m4a", f.name)
        assertEquals(listOf(0.5f, 1f), seen)
        assertEquals(listOf(YtItem("aaaaaaaaaaa", "t")), YouTube(FakeBridge(resolveReply = """{"ok":true,"items":[{"id":"aaaaaaaaaaa","title":"t"}]}""")).resolve("q"))
    }

    @Test fun cancellingTheCoroutineCancelsTheDownload() = runBlocking {
        val bridge = FakeBridge(downloadReply = """{"ok":false,"error":"cancelled","kind":"cancelled"}""").apply { block = CountDownLatch(1) }
        val yt = YouTube(bridge)
        val started = CompletableDeferred<Unit>()
        val job = async(Dispatchers.Default) { yt.download("dQw4w9WgXcQ", File(System.getProperty("java.io.tmpdir"), "dl-test")) { started.complete(Unit) } }
        withTimeout(5000) { started.await() }
        job.cancel()
        withTimeout(5000) { while (bridge.cancelled.isEmpty()) kotlinx.coroutines.delay(10) }
        assertEquals(listOf("dQw4w9WgXcQ"), bridge.cancelled)
    }
}
