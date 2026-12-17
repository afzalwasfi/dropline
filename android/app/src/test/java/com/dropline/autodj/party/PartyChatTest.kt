package com.dropline.autodj.party

import com.dropline.autodj.state.RequestHandler
import com.dropline.autodj.state.RequestResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PartyChatTest {
    // ------------------------------------------------------------ sanitising
    @Test fun nameIsCleaned() {
        assertEquals("Maya", PartyChat.cleanName("  Maya  "))
        assertEquals("a b c", PartyChat.cleanName("a \t\n  b   c"))
        assertEquals("scriptalert(1)/scrip", PartyChat.cleanName("<script>alert(1)</script>"))
        assertFalse(PartyChat.cleanName("<b>x</b>").contains('<'))
        assertEquals("", PartyChat.cleanName("\u0000\u0007 ​"))
        assertEquals("", PartyChat.cleanName(null))
        assertEquals(20, PartyChat.cleanName("x".repeat(100)).length)
        assertEquals("a b", PartyChat.cleanName("a\u202Eb"))        // bidi override becomes a space (web/chat.js CTRL)
        assertEquals("Bo b", PartyChat.cleanName("Bo\u200Bb"))
        assertEquals("a b", PartyChat.cleanName("a<\u00AD>b"))       // controls first, then <> are removed: "a b"
        assertEquals("ab", PartyChat.cleanName("a<>b"))
    }

    @Test fun nameTruncationKeepsSurrogatePairs() {
        val n = PartyChat.cleanName("a".repeat(19) + "😀")             // the emoji would straddle the limit
        assertEquals("a".repeat(19), n)
    }

    @Test fun textIsCleaned() {
        assertEquals("hi there", PartyChat.cleanText("  hi\nthere\u0000  ").replace("  ", " "))
        assertEquals("a b", PartyChat.cleanText("a\tb"))
        assertEquals("", PartyChat.cleanText("\n\n  \u0001"))
        assertEquals(300, PartyChat.cleanText("y".repeat(5000)).length)
        assertEquals("<b>hi</b>", PartyChat.cleanText("<b>hi</b>"))     // text is escaped by the UI, not stripped
    }

    @Test fun textCleaningMatchesTheWeb() {
        assertEquals("Bo b", PartyChat.cleanText("Bo\u200Bb"))
        assertEquals("a b c", PartyChat.cleanText("a    b \n\t c"))
        assertEquals("a b", PartyChat.cleanText("a\u00A0\u00A0b"))            // non-breaking spaces are whitespace in JS too
        for (c in listOf('\u0001', '\u007F', '\u0085', '\u00AD', '\u200F', '\u202A', '\u2060', '\u2064', '\u2066', '\u2069', '\uFEFF'))
            assertEquals("x y", PartyChat.cleanText("x${c}y"))
        assertEquals("", PartyChat.cleanText("\u200B\u200B  \uFEFF"))
        // cut at 300 without splitting a pair, then trimmed
        assertEquals("a".repeat(299), PartyChat.cleanText("a".repeat(299) + "\uD83D\uDE00"))
        assertEquals("a".repeat(299), PartyChat.cleanText("a".repeat(299) + " b"))
    }

    // ------------------------------------------------------------ names
    @Test fun namesAreUnique() {
        val n = PartyChat.Names(Random(1))
        assertEquals("Sam", n.assign("a", "Sam", "Host"))
        assertEquals("sam 2", n.assign("b", "sam", "Host"))              // case-insensitive (keeps the casing typed)
        assertEquals("Sam 3", n.assign("c", "Sam", "Host"))
        assertEquals("Host 2", n.assign("d", "Host", "Host"))            // can't pose as the host
        assertEquals("Sam", n.assign("a", "Sam", "Host"))                // re-assigning my own name keeps it
        n.remove("a")
        assertEquals("Sam", n.assign("e", "Sam", "Host"))
    }

    @Test fun emptyNameBecomesGuest() {
        val n = PartyChat.Names(Random(2))
        val g = n.assign("a", "  <> ", "Host")
        assertTrue(g, Regex("Guest-\\d{4}").matches(g))
    }

    @Test fun suffixStaysWithinTwentyCharacters() {
        val n = PartyChat.Names(Random(3))
        val long = "z".repeat(20)
        assertEquals(long, n.assign("a", long, "Host"))
        val second = n.assign("b", long, "Host")
        assertEquals(20, second.length)
        assertTrue(second.endsWith(" 2"))
    }

    // ------------------------------------------------------------ rate limiting
    @Test fun chatBurstThenOnePerGap() {
        val r = PartyChat.RateLimiter(PartyChat.CHAT_GAP_MS, PartyChat.CHAT_BURST)
        assertTrue(r.tryAcquire(0)); assertTrue(r.tryAcquire(1)); assertTrue(r.tryAcquire(2))
        assertFalse(r.tryAcquire(3))
        assertFalse(r.tryAcquire(300))
        assertTrue(r.tryAcquire(710))
        assertFalse(r.tryAcquire(711))
        // a long pause refills only up to the burst
        assertTrue(r.tryAcquire(60_000)); assertTrue(r.tryAcquire(60_001)); assertTrue(r.tryAcquire(60_002))
        assertFalse(r.tryAcquire(60_003))
    }

    @Test fun requestsOnceEightSeconds() {
        val r = PartyChat.RateLimiter(PartyChat.REQUEST_GAP_MS, 1)
        assertTrue(r.tryAcquire(1_000))
        assertFalse(r.tryAcquire(5_000))
        assertFalse(r.tryAcquire(8_999))
        assertTrue(r.tryAcquire(9_000))
    }

    // ------------------------------------------------------------ request validation
    @Test fun requestsAreSongNamesOnly() {
        assertEquals("Levels Avicii", PartyChat.checkQuery("  Levels   Avicii ").query)
        for (bad in listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ", "http://x.y/z", "www.example.com/song", "youtu.be/abc", "youtube playlist",
            "file:///etc/passwd", "ftp://host/x", "ytsearch5://x", "see https://x")) {
            val c = PartyChat.checkQuery(bad)
            assertNull(bad, c.query); assertNotNull(bad, c.error)
        }
        // parity with web/chat.js LINKISH
        for (bad in listOf("evil.com/watch?v=x", "foo.to/bar", "go to site.io/x", "list=PL123", "x://y", "YOUTU.BE/abc", "youtube.com", "WWW.x.y"))
            assertNull(bad, PartyChat.checkQuery(bad).query)
        for (good in listOf("Profile: Drake", "file: the song", "Daft Punk - One More Time", "AC/DC Thunderstruck", "Mr. Brightside", "Is this love: Bob Marley", "ftp: the musical"))
            assertEquals(good, good, PartyChat.checkQuery(good).query)
        assertNull(PartyChat.checkQuery("a").query)
        assertNull(PartyChat.checkQuery("   ").query)
        assertNull(PartyChat.checkQuery(null).query)
        assertNull(PartyChat.checkQuery("x".repeat(PartyChat.MAX_QUERY + 1)).query)
        assertNotNull(PartyChat.checkQuery("x".repeat(PartyChat.MAX_QUERY)).query)
        assertEquals("a b", PartyChat.checkQuery("a\u0000b").query)
    }

    // ------------------------------------------------------------ the host's room
    private class Rig(handler: RequestHandler? = null) {
        var now = 1_000_000L
        val sent = ArrayList<Pair<String, Map<String, Any?>>>()
        val room = HostChatRoom(object : HostChatRoom.Out {
            override fun send(id: String, msg: Map<String, Any?>) { sent += id to msg }
        }, { now }, Random(5)).also { it.requestHandler = handler }
        fun to(id: String, type: String) = sent.filter { it.first == id && it.second["type"] == type }.map { it.second }
        fun clear() = sent.clear()
    }

    @Test fun helloWelcomesAndReplaysHistory() {
        val r = Rig()
        r.room.hostSay("welcome!")
        r.room.onMessage("p1", mapOf("type" to "hello", "canRelay" to false, "name" to "Sam"))
        assertEquals("Sam", r.to("p1", "welcome").single()["name"])
        val hist = r.to("p1", "chathist").single()["msgs"] as List<*>
        assertEquals(1, hist.size)
        assertEquals("welcome!", (hist[0] as Map<*, *>)["text"])
        assertEquals(true, (hist[0] as Map<*, *>)["host"])
        // the join notice reaches the new listener too
        assertTrue(r.to("p1", "chat").any { it["sys"] == true && it["text"] == "Sam joined" })
        // hello is idempotent: no second announcement
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Other"))
        assertEquals("Sam", r.to("p1", "welcome").single()["name"])
        assertTrue(r.to("p1", "chat").isEmpty())
    }

    @Test fun chatIsBroadcastWithTheHostsName() {
        val r = Rig()
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.onMessage("p2", mapOf("type" to "hello", "name" to "Kim"))
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "chat", "text" to "  hello\nall  ", "name" to "Kim"))   // a claimed name is ignored
        for (id in listOf("p1", "p2")) {
            val m = r.to(id, "chat").single()
            assertEquals("Sam", m["name"]); assertEquals("hello all", m["text"]); assertEquals(false, m["host"]); assertEquals(false, m["sys"])
            assertNotNull(m["id"]); assertEquals(r.now, m["ts"])
        }
        assertEquals(1, r.room.lines.count { !it.system })
    }

    @Test fun strangersAndGarbageAreIgnored() {
        val r = Rig()
        r.room.onMessage("ghost", mapOf("type" to "chat", "text" to "hi"))          // never said hello
        r.room.onMessage("ghost", mapOf("type" to "request", "q" to "song"))
        r.room.onMessage("p1", mapOf("type" to "hello"))
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "chat", "text" to 42))               // wrong type
        r.room.onMessage("p1", mapOf("type" to "chat"))
        r.room.onMessage("p1", mapOf("type" to "chat", "text" to "   "))
        r.room.onMessage("p1", mapOf("type" to 7))
        r.room.onMessage("p1", mapOf("type" to "rename", "name" to null))
        assertTrue(r.sent.none { it.second["type"] == "chat" })
        assertTrue(r.room.lines.none { !it.system })
    }

    @Test fun chatIsRateLimitedPerListener() {
        val r = Rig()
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.onMessage("p2", mapOf("type" to "hello", "name" to "Kim"))
        for (i in 1..10) r.room.onMessage("p1", mapOf("type" to "chat", "text" to "spam $i"))
        assertEquals(PartyChat.CHAT_BURST, r.room.lines.count { it.name == "Sam" && !it.system })
        r.room.onMessage("p2", mapOf("type" to "chat", "text" to "me too"))          // someone else is not affected
        assertEquals(1, r.room.lines.count { it.name == "Kim" && !it.system })
        r.now += 800
        r.room.onMessage("p1", mapOf("type" to "chat", "text" to "later"))
        assertEquals(PartyChat.CHAT_BURST + 1, r.room.lines.count { it.name == "Sam" && !it.system })
    }

    @Test fun historyIsCappedAndOnlyTheLastFiftyAreSent() {
        val r = Rig()
        for (i in 1..130) r.room.hostSay("line $i")
        assertEquals(PartyChat.KEEP, r.room.lines.size)
        r.room.onMessage("p1", mapOf("type" to "hello"))
        assertEquals(PartyChat.HISTORY_SENT, (r.to("p1", "chathist").single()["msgs"] as List<*>).size)
        assertEquals("line 130", r.room.lines.last { !it.system }.text)
    }

    @Test fun renameAndLeaveAreAnnounced() {
        val r = Rig()
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.onMessage("p2", mapOf("type" to "hello", "name" to "Kim"))
        r.room.onMessage("p2", mapOf("type" to "rename", "name" to "Sam"))           // taken
        assertEquals("Sam 2", r.to("p2", "welcome").last()["name"])
        r.room.leave("p1")
        assertTrue(r.room.lines.any { it.system && it.text == "Sam left" })
        assertNull(r.room.nameOf("p1"))
        r.room.onMessage("p3", mapOf("type" to "hello", "name" to "Sam"))            // the name is free again
        assertEquals("Sam", r.room.nameOf("p3"))
    }

    // ------------------------------------------------------------ limiters survive a reconnect, rename, wire ids, notices
    @Test fun reconnectDoesNotRefillTheChatLimiter() {
        val r = Rig()
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        for (i in 1..PartyChat.CHAT_BURST) r.room.onMessage("p1", mapOf("type" to "chat", "text" to "spam $i"))
        r.room.leave("p1")
        r.now += 50
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))        // dropped and came back with the same peer id
        r.room.onMessage("p1", mapOf("type" to "chat", "text" to "more spam"))
        assertEquals(PartyChat.CHAT_BURST, r.room.lines.count { it.name == "Sam" && !it.system })
        r.now += 800
        r.room.onMessage("p1", mapOf("type" to "chat", "text" to "ok now"))
        assertEquals(PartyChat.CHAT_BURST + 1, r.room.lines.count { it.name == "Sam" && !it.system })
    }

    @Test fun reconnectDoesNotRefillTheRequestLimiter() {
        var calls = 0
        val r = Rig(RequestHandler { _, _, reply -> calls++; reply(RequestResult(true, "ok", "T")) })
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "song one"))
        r.room.leave("p1")
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "song two"))
        assertEquals(1, calls)
    }

    @Test fun limiterTableIsCappedAndEvictsTheOldest() {
        val r = Rig()
        r.room.onMessage("p0", mapOf("type" to "hello", "name" to "First"))
        for (i in 1..PartyChat.CHAT_BURST) r.room.onMessage("p0", mapOf("type" to "chat", "text" to "x$i"))
        for (i in 1..205) {
            r.room.onMessage("q$i", mapOf("type" to "hello", "name" to "Peer$i"))
            r.room.onMessage("q$i", mapOf("type" to "chat", "text" to "hi"))
        }
        // p0's limiter was evicted (oldest) -> it starts over; a limiter that was never evicted would refuse this
        r.room.onMessage("p0", mapOf("type" to "chat", "text" to "fresh bucket"))
        assertTrue(r.room.lines.any { it.text == "fresh bucket" })
    }

    @Test fun renameIsRateLimitedLikeChat() {
        val r = Rig()
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.clear()
        for (i in 1..PartyChat.CHAT_BURST) r.room.onMessage("p1", mapOf("type" to "rename", "name" to "Name$i"))
        assertEquals(PartyChat.CHAT_BURST, r.to("p1", "welcome").size)
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "rename", "name" to "TooFast"))
        assertTrue(r.sent.isEmpty())                                              // dropped silently
        assertEquals("Name${PartyChat.CHAT_BURST}", r.room.nameOf("p1"))
        r.now += 800
        r.room.onMessage("p1", mapOf("type" to "rename", "name" to "Later"))
        assertEquals("Later", r.room.nameOf("p1"))
    }

    @Test fun chatIdsOnTheWireAreNumericAndIncreasing() {
        val r = Rig()
        r.room.hostSay("one")
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.onMessage("p1", mapOf("type" to "chat", "text" to "two"))
        val ids = r.to("p1", "chat").map { it["id"] }
        assertTrue(ids.isNotEmpty())
        for (id in ids) assertTrue("id $id", id is Long)
        assertEquals(ids.map { it as Long }.sorted(), ids.map { it as Long })
        assertEquals(ids.toSet().size, ids.size)
        val hist = (r.to("p1", "chathist").single()["msgs"] as List<*>).map { (it as Map<*, *>)["id"] }
        assertTrue(hist.all { it is Long })
        // the Android listener reads them back and de-duplicates by that id
        val line = PartyMessages.chatOf(r.to("p1", "chat").last())!!
        assertEquals((ids.last() as Long).toString(), line.id)
    }

    @Test fun joinAndLeaveNoticesAreThrottledPerName() {
        val r = Rig()
        for (i in 1..5) { r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam")); r.room.leave("p1"); r.now += 100 }
        assertEquals(1, r.room.lines.count { it.system && it.text == "Sam joined" })
        assertEquals(1, r.room.lines.count { it.system && it.text == "Sam left" })
        r.now += 11_000
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam")); r.room.leave("p1")
        assertEquals(2, r.room.lines.count { it.system && it.text == "Sam joined" })
        assertEquals(2, r.room.lines.count { it.system && it.text == "Sam left" })
        r.room.onMessage("p2", mapOf("type" to "hello", "name" to "Kim"))             // other names are not affected
        assertEquals(1, r.room.lines.count { it.system && it.text == "Kim joined" })
    }

    @Test fun aClosedDoorDoesNotSpendTheRequestToken() {
        var calls = 0
        val r = Rig(RequestHandler { _, _, reply -> calls++; reply(RequestResult(true, "ok", "T")) })
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.allowRequests = false
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "song one"))
        r.room.allowRequests = true
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "song two"))
        assertEquals(1, calls)
    }

    @Test fun hostRenameNeverDuplicatesAListener() {
        val r = Rig()
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.room.renameHost("sam")
        assertEquals("sam 2", r.room.hostName)
        r.room.renameHost("  <> ")                                                 // empty after cleaning: no change
        assertEquals("sam 2", r.room.hostName)
        r.room.renameHost("DJ")
        assertEquals("DJ", r.room.hostName)
    }

    // ------------------------------------------------------------ song requests in the room
    @Test fun validRequestGoesToTheHandlerAndIsAcked() {
        val got = ArrayList<Pair<String, String>>()
        val r = Rig(RequestHandler { from, q, reply -> got += from to q; reply(RequestResult(true, "Queued “Levels” — it plays next.", "Levels")) })
        r.room.onMessage("p1", mapOf("type" to "hello", "name" to "Sam"))
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "  Levels   Avicii "))
        assertEquals(listOf("Sam" to "Levels Avicii"), got)
        val ack = r.to("p1", "reqack").single()
        assertEquals(true, ack["ok"]); assertEquals("Queued “Levels” — it plays next.", ack["msg"])
        assertTrue(r.room.lines.any { it.system && it.text == "Sam requested “Levels”" })
    }

    @Test fun linksAreRefusedBeforeTheHandler() {
        var calls = 0
        val r = Rig(RequestHandler { _, _, _ -> calls++ })
        r.room.onMessage("p1", mapOf("type" to "hello"))
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "https://youtu.be/dQw4w9WgXcQ"))
        assertEquals(0, calls)
        assertEquals(false, r.to("p1", "reqack").single()["ok"])
    }

    @Test fun requestsRespectTheRateLimitTheToggleAndTheCap() {
        var calls = 0
        val replies = ArrayList<(RequestResult) -> Unit>()
        val r = Rig(RequestHandler { _, _, reply -> calls++; replies += reply })        // never answers by itself
        for (i in 1..20) r.room.onMessage("p$i", mapOf("type" to "hello", "name" to "L$i"))
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "song one"))
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "song two"))            // 8 s limit
        assertEquals(1, calls)
        assertEquals(1, r.to("p1", "reqack").size)                                       // the first is still pending, only the refusal was answered
        assertEquals(false, r.to("p1", "reqack").single()["ok"])
        // the global cap of waiting requests
        for (i in 2..PartyChat.MAX_PENDING) r.room.onMessage("p$i", mapOf("type" to "request", "q" to "song $i"))
        assertEquals(PartyChat.MAX_PENDING, calls)
        r.room.onMessage("p16", mapOf("type" to "request", "q" to "one too many"))
        assertEquals(PartyChat.MAX_PENDING, calls)
        assertEquals(false, r.to("p16", "reqack").single()["ok"])
        // answering frees a slot
        replies[0](RequestResult(true, "ok", "A song"))
        assertEquals(true, r.to("p1", "reqack").last()["ok"])
        r.room.onMessage("p17", mapOf("type" to "request", "q" to "now it fits"))
        assertEquals(PartyChat.MAX_PENDING + 1, calls)
        // toggle off
        r.room.allowRequests = false
        r.room.onMessage("p18", mapOf("type" to "request", "q" to "closed"))
        assertEquals(PartyChat.MAX_PENDING + 1, calls)
        assertEquals(false, r.to("p18", "reqack").single()["ok"])
        assertFalse(r.room.requestsOpen)
    }

    @Test fun handlerThatThrowsGetsAFailureAck() {
        val r = Rig(RequestHandler { _, _, _ -> throw IllegalStateException("boom") })
        r.room.onMessage("p1", mapOf("type" to "hello"))
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "any song"))
        assertEquals(false, r.to("p1", "reqack").single()["ok"])
    }

    @Test fun noHandlerMeansRequestsAreClosed() {
        val r = Rig(null)
        assertFalse(r.room.requestsOpen)
        r.room.onMessage("p1", mapOf("type" to "hello"))
        r.clear()
        r.room.onMessage("p1", mapOf("type" to "request", "q" to "any song"))
        assertEquals(false, r.to("p1", "reqack").single()["ok"])
    }
}
