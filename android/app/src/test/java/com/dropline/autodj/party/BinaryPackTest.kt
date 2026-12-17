package com.dropline.autodj.party

import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BinaryPackTest {

    @Test fun packMatchesPeerJsByteForByte() {
        for (c in Golden.packs) {
            val value = JsonBridge.parse(c.json)
            val mine = Golden.hex(BinaryPack.pack(value))
            if (mine == c.hex) continue
            // Only allowed difference: JS pack_double FLOORS the mantissa (e.g. 0.1 -> ...9999 instead of
            // IEEE ...999a). We send exact IEEE doubles; both decode to (nearly) the same value.
            assertEquals("pack ${c.json}", c.hex.length, mine.length)
            val diffs = c.hex.indices.filter { c.hex[it] != mine[it] }
            assertTrue("pack ${c.json}: $mine vs ${c.hex}", diffs.all { i -> c.hex.lastIndexOf("cb", i).let { it >= 0 && i - it in 2..17 } })
            assertTrue("pack ${c.json}", approx(BinaryPack.unpack(Golden.bytes(mine)), BinaryPack.unpack(Golden.bytes(c.hex))))
        }
    }

    private fun approx(a: Any?, b: Any?): Boolean = when {
        a is Double && b is Double -> Math.abs(a - b) <= 4 * Math.ulp(Math.max(Math.abs(a), Math.abs(b)))
        a is Map<*, *> && b is Map<*, *> -> a.keys == b.keys && a.keys.all { approx(a[it], b[it]) }
        a is List<*> && b is List<*> -> a.size == b.size && a.indices.all { approx(a[it], b[it]) }
        a is ByteArray && b is ByteArray -> a.contentEquals(b)
        else -> a == b
    }

    @Test fun doublesAreExactIeee() {
        for (d in listOf(0.1, 126.03, -2.5, 0.125, 1e-7, 123456.789)) assertEquals(d, BinaryPack.unpack(BinaryPack.pack(d)) as Double, 0.0)
    }

    @Test fun unpackReadsPeerJsBytes() {
        for (c in Golden.packs) {
            val v = BinaryPack.unpack(Golden.bytes(c.hex))
            assertTrue("unpack ${c.json} -> $v", approx(JsonBridge.parse(c.json), v))
        }
    }

    @Test fun helloFromWebListener() {
        val m = BinaryPack.unpack(Golden.bytes("81b474797065b568656c6c6f")) as Map<*, *>
        assertEquals("hello", m["type"])
        assertNull(m["canRelay"])
    }

    @Test fun integersAndFloats() {
        val m = linkedMapOf<String, Any?>("i" to 7, "l" to 300L, "d" to 126.5, "whole" to 128.0, "f" to 1.5f, "neg" to -40, "bin" to byteArrayOf(1, 2, 3), "nil" to null)
        val back = BinaryPack.unpack(BinaryPack.pack(m)) as Map<*, *>
        assertEquals(7L, back["i"]); assertEquals(300L, back["l"]); assertEquals(126.5, back["d"])
        assertEquals(128L, back["whole"])           // JS packs whole numbers as integers
        assertEquals(1.5, back["f"]); assertEquals(-40L, back["neg"])
        assertArrayEquals(byteArrayOf(1, 2, 3), back["bin"] as ByteArray)
        assertTrue(back.containsKey("nil")); assertNull(back["nil"])
    }

    @Test fun longStringsAndArrays() {
        val s = "é".repeat(40_000)                     // > 65535 bytes -> string32
        val list = (0 until 20).toList()               // > 15 items -> array16
        val back = BinaryPack.unpack(BinaryPack.pack(mapOf("s" to s, "a" to list))) as Map<*, *>
        assertEquals(s, back["s"])
        assertEquals(list.map { it.toLong() }, back["a"])
    }

    @Test fun binaryCodecChunksBigMessagesLikePeerJs() {
        val big = linkedMapOf("type" to "meta", "title" to "x".repeat(40_000))
        var id = 5
        val frames = DataCodec.encode(DataCodec.BINARY, big) { id++ }
        assertEquals(3, frames.size)
        frames.forEach { assertTrue(it.size <= DataCodec.CHUNK_MTU + 64) }
        val first = BinaryPack.unpack(frames[0]) as Map<*, *>
        assertEquals(5L, first["__peerData"]); assertEquals(0L, first["n"]); assertEquals(3L, first["total"])
        val dec = DataCodec.Decoder(DataCodec.BINARY)
        assertNull(dec.decode(frames[0])); assertNull(dec.decode(frames[2]))
        assertEquals(big, dec.decode(frames[1]))
    }

    @Test fun closeRequestAndJsonCodec() {
        val close = Golden.packs.first { it.json.contains("__peerData") }
        assertSame(DataCodec.CloseRequest, DataCodec.Decoder(DataCodec.BINARY).decode(Golden.bytes(close.hex)))
        val msg = linkedMapOf("type" to "meta", "bpm" to 126.03, "ytId" to null, "listeners" to 3)
        val frame = DataCodec.encode(DataCodec.JSON, msg).single()
        assertEquals("""{"type":"meta","bpm":126.03,"ytId":null,"listeners":3}""", frame.decodeToString())
        val back = DataCodec.Decoder(DataCodec.JSON).decode(frame) as Map<*, *>
        assertEquals(126.03, back["bpm"]); assertEquals(3L, back["listeners"])
        assertSame(DataCodec.CloseRequest, DataCodec.Decoder(DataCodec.JSON).decode("""{"__peerData":{"type":"close"}}""".encodeToByteArray()))
    }

    // ------------------------------------------------------------ hostile input (a stranger's data channel)
    @Test fun hostileArrayAndMapLengthsAreRejectedWithoutAllocating() {
        for (hex in listOf("dd7fffffff", "ddffffffff", "df7fffffff", "dfffffffff", "dcffff", "deffff", "91dd7fffffff", "db7fffffff", "d97fffffff")) {
            try { BinaryPack.unpack(Golden.bytes(hex)); org.junit.Assert.fail("accepted $hex") } catch (_: BinaryPack.Failure) { /* expected */ }
        }
    }

    @Test fun hostileLengthWithEnoughBytesStillWorks() {
        // a 3-element array16 declared honestly is fine
        assertEquals(listOf(1L, 2L, 3L), BinaryPack.unpack(Golden.bytes("dc0003010203")))
    }

    @Test fun deepNestingIsRejected() {
        val deep = ByteArray(5_000) { 0x91.toByte() } + byteArrayOf(0xc0.toByte())     // [[[[...[null]...]]]]
        try { BinaryPack.unpack(deep); org.junit.Assert.fail("accepted 5000 levels") } catch (_: BinaryPack.Failure) { /* expected, and no StackOverflowError */ }
        val deepMap = ByteArray(5_000) { i -> if (i % 2 == 0) 0x81.toByte() else 0xc0.toByte() }   // {null: {null: ...
        try { BinaryPack.unpack(deepMap); org.junit.Assert.fail("accepted deep maps") } catch (_: BinaryPack.Failure) { }
    }

    @Test fun reasonableNestingStillUnpacks() {
        val nested = ByteArray(20) { 0x91.toByte() } + byteArrayOf(0xc0.toByte())
        var v = BinaryPack.unpack(nested)
        var levels = 0
        while (v is List<*>) { v = v.single(); levels++ }
        assertEquals(20, levels); assertNull(v)
    }
}
