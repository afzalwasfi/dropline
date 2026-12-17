package com.dropline.autodj.party

import com.dropline.autodj.state.ChatLine
import com.dropline.autodj.state.PartyMeta
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PartyProtocolTest {

    // ------------------------------------------------------------ codes
    @Test fun normCodeMatchesWeb() {
        for ((input, expected) in Golden.norm) assertEquals("normCode($input)", expected, PartyCodes.normCode(input))
    }

    @Test fun makeCode() {
        val c = PartyCodes.makeCode { n -> ByteArray(n) { i -> (i * 37 + 250).toByte() } }
        assertEquals(6, c.length)
        // same mapping as the JS: ALPH[v % ALPH.length] for unsigned bytes
        val expected = (0 until 6).joinToString("") { i -> PartyCodes.ALPHABET[((i * 37 + 250) and 0xff) % 31].toString() }
        assertEquals(expected, c)
        repeat(200) { val r = PartyCodes.makeCode(); assertTrue(r.all { it in PartyCodes.ALPHABET }); assertEquals(6, r.length) }
    }

    @Test fun codesFromLinksAndIds() {
        assertEquals("ABC234", PartyCodes.codeFromInput("https://afzalwasfi.github.io/dropline/listen.html#abc234"))
        assertEquals("ABC234", PartyCodes.codeFromInput("listen.html?code=abc-234"))
        assertEquals("ABC234", PartyCodes.codeFromInput(" abc 234 "))
        assertEquals("", PartyCodes.codeFromInput("https://afzalwasfi.github.io/dropline/listen.html"))
        assertEquals("dropline-live-ABC234", PartyCodes.peerId("ABC234"))
        assertEquals("https://afzalwasfi.github.io/dropline/listen.html#ABC234", PartyCodes.shareUrl("ABC234"))
        assertTrue(PeerJsProtocol.validId(PartyCodes.peerId("ABC234")))
        assertTrue(PartyCodes.randomToken().matches(Regex("[0-9a-z]{11}")))
    }

    // ------------------------------------------------------------ SDP
    @Test fun hiFiMatchesWeb() {
        for ((i, c) in Golden.sdps.withIndex()) assertEquals("sdp case $i", c.output, HiFi.apply(c.input))
    }

    @Test fun hiFiIsIdempotentAndUsesOpusPayloadType() {
        val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 109 0\r\na=rtpmap:109 OPUS/48000/2\r\na=fmtp:109 minptime=10\r\na=fmtp:63 109/109\r\n"
        val once = HiFi.apply(sdp)
        assertTrue(once.contains("a=fmtp:109 minptime=10;stereo=1;sprop-stereo=1;maxaveragebitrate=256000;useinbandfec=1;cbr=0\r\n"))
        assertTrue(once.contains("a=fmtp:63 109/109"))
        assertEquals(once, HiFi.apply(once))
    }

    // ------------------------------------------------------------ PeerJS signalling
    @Test fun urls() {
        assertEquals("wss://0.peerjs.com:443/peerjs?key=peerjs&id=dropline-live-ABC234&token=tok123&version=1.5.4",
            PeerJsProtocol.socketUrl("dropline-live-ABC234", "tok123"))
        assertTrue(PeerJsProtocol.idUrl(1700000000000, 0.25).startsWith("https://0.peerjs.com:443/peerjs/id?ts=17000000000000.25&version=1.5.4"))
        assertEquals("""{"type":"HEARTBEAT"}""", PeerJsProtocol.heartbeat())
    }

    @Test fun parsesServerMessages() {
        assertEquals("OPEN", PeerJsProtocol.parse("""{"type":"OPEN"}""")!!.type)
        val taken = PeerJsProtocol.parse("""{"type":"ID-TAKEN","payload":{"msg":"ID is taken"}}""")!!
        assertEquals("ID is taken", taken.errorMsg)
        val exp = PeerJsProtocol.parse("""{"type":"EXPIRE","src":"dropline-live-XYZ234","dst":"me"}""")!!
        assertEquals("dropline-live-XYZ234", exp.src)
        assertNull(PeerJsProtocol.parse("not json"))
        assertNull(PeerJsProtocol.parse("""{"payload":{}}"""))
        // an OFFER exactly as the browser sends it (relayed by the server with src/dst)
        val offer = PeerJsProtocol.parse("""{"type":"OFFER","src":"abc","dst":"dropline-live-ABC234","payload":{"sdp":{"type":"offer","sdp":"v=0\r\n"},"type":"data","connectionId":"dc_xyz","label":"dc_xyz","reliable":true,"serialization":"binary"}}""")!!
        assertEquals("dc_xyz", offer.connectionId); assertEquals("data", offer.connectionType)
        assertEquals(PeerJsProtocol.Sdp("offer", "v=0\r\n"), PeerJsProtocol.sdpOf(offer.payload))
        val cand = PeerJsProtocol.parse("""{"type":"CANDIDATE","src":"abc","payload":{"candidate":{"candidate":"candidate:1 1 udp 2122260223 192.168.1.2 50000 typ host","sdpMid":"0","sdpMLineIndex":0,"usernameFragment":"u"},"type":"media","connectionId":"mc_1"}}""")!!
        assertEquals(PeerJsProtocol.Candidate("candidate:1 1 udp 2122260223 192.168.1.2 50000 typ host", "0", 0), PeerJsProtocol.candidateOf(cand.payload))
        val empty = PeerJsProtocol.parse("""{"type":"CANDIDATE","payload":{"candidate":{"candidate":"","sdpMid":"0","sdpMLineIndex":0},"type":"media","connectionId":"mc_1"}}""")!!
        assertNull(PeerJsProtocol.candidateOf(empty.payload))
    }

    @Test fun buildsClientMessagesInPeerJsShape() {
        val sdp = PeerJsProtocol.Sdp("offer", "v=0\r\na=x\r\n")
        val media = Json.parseToJsonElement(PeerJsProtocol.mediaOffer("peer1", sdp, "mc_abc")) as JsonObject
        assertEquals(setOf("type", "payload", "dst"), media.keys)
        assertEquals("OFFER", media["type"]!!.jsonPrimitive.content); assertEquals("peer1", media["dst"]!!.jsonPrimitive.content)
        val mp = media["payload"] as JsonObject
        assertEquals(setOf("sdp", "type", "connectionId"), mp.keys)
        assertEquals("media", mp["type"]!!.jsonPrimitive.content)
        assertEquals(sdp, PeerJsProtocol.sdpOf(mp))

        val data = Json.parseToJsonElement(PeerJsProtocol.dataOffer("dropline-live-ABC234", sdp, "dc_q", "dc_q", true, "binary")) as JsonObject
        val dp = data["payload"] as JsonObject
        assertEquals(setOf("sdp", "type", "connectionId", "label", "reliable", "serialization"), dp.keys)
        assertEquals("true", dp["reliable"]!!.jsonPrimitive.content); assertEquals("binary", dp["serialization"]!!.jsonPrimitive.content)

        val ans = Json.parseToJsonElement(PeerJsProtocol.answer("p", PeerJsProtocol.Sdp("answer", "v=0"), "data", "dc_q")) as JsonObject
        assertEquals("ANSWER", ans["type"]!!.jsonPrimitive.content)
        assertEquals("answer", ((ans["payload"] as JsonObject)["sdp"] as JsonObject)["type"]!!.jsonPrimitive.content)

        val c = Json.parseToJsonElement(PeerJsProtocol.candidate("p", PeerJsProtocol.Candidate("candidate:9", "0", 0), "media", "mc_1")) as JsonObject
        val cp = c["payload"] as JsonObject
        assertEquals("CANDIDATE", c["type"]!!.jsonPrimitive.content)
        assertEquals(setOf("candidate", "sdpMid", "sdpMLineIndex"), (cp["candidate"] as JsonObject).keys)
        assertEquals(PeerJsProtocol.Candidate("candidate:9", "0", 0), PeerJsProtocol.candidateOf(cp))
    }

    // ------------------------------------------------------------ party messages
    @Test fun metaRoundTripAndHello() {
        val m = PartyMeta(title = "Levels", channel = "Avicii", ytId = "_ovdm2yX4MA", bpm = 126.034, key = "8A", keyName = "A minor", next = "Summer", mix = "Beatmatched 8-bar blend")
        val fields = PartyMessages.metaFields(m)
        assertEquals(listOf("title", "channel", "ytId", "bpm", "key", "keyName", "next", "mix"), fields.keys.toList())
        assertEquals(126.0, fields["bpm"])
        val wire = BinaryPack.unpack(BinaryPack.pack(LinkedHashMap<String, Any?>().apply { put("type", "meta"); putAll(fields); put("listeners", 4) })) as Map<*, *>
        assertEquals(m.copy(bpm = 126.0), PartyMessages.metaOf(wire))
        assertEquals("Levels — Avicii · 126.0 BPM · 8A · Up next: Summer", PartyMessages.describe(m.copy(bpm = 126.0)))
        val hello = Golden.packs.first { it.json == """{"type":"hello","canRelay":false}""" }
        assertEquals(hello.hex, Golden.hex(BinaryPack.pack(PartyMessages.hello(canRelay = false))))
        assertFalse(PartyMessages.metaOf(mapOf("type" to "meta")).title.isBlank())
    }

    // ------------------------------------------------------------ chat + requests (docs/listen-together-chat.md)
    @Test fun helloWithNameKeepsTheOldBytesWhenNameless() {
        val old = Golden.packs.first { it.json == """{"type":"hello","canRelay":false}""" }
        assertEquals(old.hex, Golden.hex(BinaryPack.pack(PartyMessages.hello(false, null))))
        assertEquals(old.hex, Golden.hex(BinaryPack.pack(PartyMessages.hello(false, "  "))))
        assertEquals(listOf("type", "canRelay", "name"), PartyMessages.hello(false, "Sam").keys.toList())
    }

    @Test fun chatMessagesSurviveBinaryPack() {
        val line = ChatLine("id1", "Sam", "héllo 😀", 1_700_000_000_123L, host = false, system = false)
        val wire = BinaryPack.unpack(BinaryPack.pack(PartyChat.chatMessage(line))) as Map<*, *>
        assertEquals(line, PartyMessages.chatOf(wire))
        val hist = BinaryPack.unpack(BinaryPack.pack(mapOf("type" to "chathist", "msgs" to listOf(PartyChat.chatMessage(line), PartyChat.chatMessage(line.copy(id = "id2")))))) as Map<*, *>
        assertEquals(2, (hist["msgs"] as List<*>).size)
        for (m in listOf(PartyMessages.request("Levels"), PartyMessages.chat("hi"), PartyMessages.rename("Kim"))) {
            assertEquals(m, (BinaryPack.unpack(BinaryPack.pack(m)) as Map<*, *>).toMap())
        }
    }

    @Test fun chatOfDistrustsTheWire() {
        assertNull(PartyMessages.chatOf(mapOf("type" to "chat", "name" to "x")))                       // no text
        assertNull(PartyMessages.chatOf(mapOf("text" to 5)))
        val l = PartyMessages.chatOf(mapOf("name" to "<b>Eve</b>\u202E", "text" to "x".repeat(900), "id" to 17, "ts" to 5.0, "host" to true))!!
        assertEquals("bEve/b", l.name); assertEquals(300, l.text.length); assertEquals("17", l.id); assertTrue(l.host)
        val sys = PartyMessages.chatOf(mapOf("name" to "ignored", "text" to "Sam joined", "sys" to true, "host" to true, "id" to "s1"))!!
        assertTrue(sys.system); assertFalse(sys.host); assertEquals("", sys.name)
    }

    @Test fun hostFlagsAreAdvertisedInMeta() {
        val f = PartyMessages.hostFlags(requests = false, hostName = "Maya")
        assertEquals(mapOf("chat" to true, "requests" to false, "hostName" to "Maya"), f)
        val meta = LinkedHashMap(PartyMessages.metaFields(PartyMeta(title = "Levels"))).apply { putAll(f) }
        val wire = BinaryPack.unpack(BinaryPack.pack(LinkedHashMap<String, Any?>().apply { put("type", "meta"); putAll(meta); put("listeners", 2) })) as Map<*, *>
        assertEquals(true, wire["chat"]); assertEquals(false, wire["requests"]); assertEquals("Maya", wire["hostName"])
        assertEquals("Levels", PartyMessages.metaOf(wire).title)          // an old listener still reads the meta
    }
}
