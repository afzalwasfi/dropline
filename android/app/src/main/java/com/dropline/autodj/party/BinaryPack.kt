package com.dropline.autodj.party

import java.io.ByteArrayOutputStream

/**
 * Kotlin port of peerjs-js-binarypack 2.x — the default ("binary") serialization of PeerJS 1.5.4
 * data connections, so native peers can talk to unmodified web peers (deployed listen.html and
 * shipped web hosts). The byte layout is a msgpack variant:
 *
 *  0x00-0x7f fixint · 0xe0-0xff negative fixint · 0xa0-0xaf raw(n) · 0xb0-0xbf string(n)
 *  0x90-0x9f array(n) · 0x80-0x8f map(n) · 0xc0 null · 0xc1/0xd4-0xd7 undefined · 0xc2/0xc3 bool
 *  0xca float32 · 0xcb float64 · 0xcc-0xcf uint8..64 · 0xd0-0xd3 int8..64
 *  0xd8/0xd9 string16/32 · 0xda/0xdb raw16/32 · 0xdc/0xdd array16/32 · 0xde/0xdf map16/32
 *
 * Kotlin values: null, Boolean, numbers (whole numbers are packed as integers, like JS
 * `Math.floor(x) === x`), String, ByteArray (raw), List/Array (array), Map (map, keys as given).
 * Unpacked values: null, Boolean, Long (integers), Double (floats), String, ByteArray, List, LinkedHashMap.
 */
object BinaryPack {

    class Failure(msg: String) : RuntimeException("BinaryPackFailure: $msg")

    private const val MAX_DEPTH = 32

    fun pack(value: Any?): ByteArray = Packer().also { it.pack(value) }.bytes()

    fun unpack(data: ByteArray): Any? = Unpacker(data).unpack()

    // ------------------------------------------------------------------ pack
    private class Packer {
        private val out = ByteArrayOutputStream()
        fun bytes(): ByteArray = out.toByteArray()

        fun pack(v: Any?) {
            when (v) {
                null, Unit -> out.write(0xc0)
                is String -> packString(v)
                is Boolean -> out.write(if (v) 0xc3 else 0xc2)
                is Byte, is Short, is Int, is Long -> packInteger((v as Number).toLong())
                is Float -> packNumber(v.toDouble())
                is Double -> packNumber(v)
                is Number -> packNumber(v.toDouble())
                is ByteArray -> packBin(v)
                is Map<*, *> -> packMap(v)
                is Collection<*> -> packArray(v.toList())
                is Array<*> -> packArray(v.toList())
                is IntArray -> packArray(v.toList())
                is LongArray -> packArray(v.toList())
                is DoubleArray -> packArray(v.toList())
                is FloatArray -> packArray(v.toList())
                is Char -> packString(v.toString())
                is Enum<*> -> packString(v.name)
                else -> throw Failure("Type \"${v::class.java.name}\" not yet supported")
            }
        }

        private fun packNumber(d: Double) {
            // JS: Math.floor(e) === e ? pack_integer(e) : pack_double(e)
            if (d.isFinite() && Math.floor(d) == d && d >= -9.223372036854776E18 && d < 9.223372036854776E18) packInteger(d.toLong())
            else packDouble(d)
        }

        private fun packBin(b: ByteArray) {
            val n = b.size
            when {
                n <= 15 -> out.write(0xa0 + n)
                n <= 0xffff -> { out.write(0xda); u16(n) }
                else -> { out.write(0xdb); u32(n.toLong()) }
            }
            out.write(b)
        }

        private fun packString(s: String) {
            val b = s.encodeToByteArray()
            val n = b.size
            when {
                n <= 15 -> out.write(0xb0 + n)
                n <= 0xffff -> { out.write(0xd8); u16(n) }
                else -> { out.write(0xd9); u32(n.toLong()) }
            }
            out.write(b)
        }

        private fun packArray(list: List<Any?>) {
            val n = list.size
            when {
                n <= 15 -> out.write(0x90 + n)
                n <= 0xffff -> { out.write(0xdc); u16(n) }
                else -> { out.write(0xdd); u32(n.toLong()) }
            }
            for (x in list) pack(x)
        }

        private fun packMap(map: Map<*, *>) {
            val n = map.size
            when {
                n <= 15 -> out.write(0x80 + n)
                n <= 0xffff -> { out.write(0xde); u16(n) }
                else -> { out.write(0xdf); u32(n.toLong()) }
            }
            for ((k, v) in map) { pack(k?.toString()); pack(v) }
        }

        private fun packInteger(e: Long) {
            when {
                e in -32..127 -> out.write((e and 0xff).toInt())
                e in 0..255 -> { out.write(0xcc); out.write(e.toInt()) }
                e in -128..127 -> { out.write(0xd0); out.write((e and 0xff).toInt()) }
                e in 0..65535 -> { out.write(0xcd); u16(e.toInt()) }
                e in -32768..32767 -> { out.write(0xd1); u16((e and 0xffff).toInt()) }
                e in 0..4294967295L -> { out.write(0xce); u32(e) }
                e in -2147483648L..2147483647L -> { out.write(0xd2); u32(e and 0xffffffffL) }
                else -> { out.write(0xd3); u64(e) }
            }
        }

        private fun packDouble(d: Double) {
            // JS computes the IEEE-754 bits by hand; for every finite non-integer value that equals the
            // real big-endian float64 encoding (to within the last mantissa bit, which JS truncates).
            out.write(0xcb)
            u64(java.lang.Double.doubleToRawLongBits(d))
        }

        private fun u16(v: Int) { out.write((v ushr 8) and 0xff); out.write(v and 0xff) }
        private fun u32(v: Long) { for (s in intArrayOf(24, 16, 8, 0)) out.write(((v ushr s) and 0xff).toInt()) }
        private fun u64(v: Long) { for (s in 56 downTo 0 step 8) out.write(((v ushr s) and 0xff).toInt()) }
    }

    // ------------------------------------------------------------------ unpack
    private class Unpacker(private val d: ByteArray) {
        private var i = 0
        private var depth = 0

        /** Arrays / maps nested deeper than this are rejected (a hostile peer must not blow the stack). */
        fun unpack(): Any? {
            if (++depth > MAX_DEPTH) throw Failure("nesting too deep")
            try { return unpackValue() } finally { depth-- }
        }

        private fun unpackValue(): Any? {
            val t = u8()
            if (t < 0x80) return t.toLong()
            if ((t xor 0xe0) < 0x20) return ((t xor 0xe0) - 0x20).toLong()
            var n = t xor 0xa0
            if (n <= 15) return raw(n)
            n = t xor 0xb0
            if (n <= 15) return str(n)
            n = t xor 0x90
            if (n <= 15) return array(n)
            n = t xor 0x80
            if (n <= 15) return map(n)
            return when (t) {
                0xc0 -> null
                0xc1, 0xd4, 0xd5, 0xd6, 0xd7 -> null // undefined
                0xc2 -> false
                0xc3 -> true
                0xca -> java.lang.Float.intBitsToFloat(u32().toInt()).toDouble()
                0xcb -> java.lang.Double.longBitsToDouble(u64())
                0xcc -> u8().toLong()
                0xcd -> u16().toLong()
                0xce -> u32()
                0xcf -> u64() // values >= 2^63 wrap (JS would lose precision instead); not used by DropLine
                0xd0 -> u8().toByte().toLong()
                0xd1 -> u16().toShort().toLong()
                0xd2 -> u32().toInt().toLong()
                0xd3 -> u64()
                0xd8 -> str(u16())
                0xd9 -> str(len32())
                0xda -> raw(u16())
                0xdb -> raw(len32())
                0xdc -> array(u16())
                0xdd -> array(len32())
                0xde -> map(u16())
                0xdf -> map(len32())
                else -> throw Failure("unknown type 0x${t.toString(16)}")
            }
        }

        private fun need(n: Int) { if (n < 0 || n > d.size - i) throw Failure("read index out of range $i $n ${d.size}") }
        private fun u8(): Int { need(1); return d[i++].toInt() and 0xff }
        private fun u16(): Int { need(2); val v = ((d[i].toInt() and 0xff) shl 8) or (d[i + 1].toInt() and 0xff); i += 2; return v }
        private fun u32(): Long { need(4); var v = 0L; repeat(4) { v = (v shl 8) or (d[i++].toLong() and 0xff) }; return v }
        private fun u64(): Long { need(8); var v = 0L; repeat(8) { v = (v shl 8) or (d[i++].toLong() and 0xff) }; return v }
        private fun len32(): Int { val v = u32(); if (v > Int.MAX_VALUE) throw Failure("length too big"); return v.toInt() }
        private fun raw(n: Int): ByteArray { need(n); val r = d.copyOfRange(i, i + n); i += n; return r }
        private fun str(n: Int): String { need(n); val s = d.decodeToString(i, i + n); i += n; return s }
        // n comes from the wire: every element needs at least one byte, so never reserve more than what is left
        private fun cap(n: Int) = minOf(n, d.size - i).coerceAtLeast(0)
        private fun array(n: Int): List<Any?> = ArrayList<Any?>(cap(n)).also { l -> repeat(n) { l.add(unpack()) } }
        private fun map(n: Int): Map<String, Any?> = LinkedHashMap<String, Any?>(cap(n) * 2).also { m ->
            repeat(n) { val k = unpack(); m[k?.toString() ?: "null"] = unpack() }
        }
    }
}
