package com.dropline.autodj.party

import java.security.SecureRandom
import kotlin.random.Random

/** Session codes, ids and links: identical to web/party.js (makeCode / normCode / PREFIX / PUBLIC_LISTEN_URL). */
object PartyCodes {
    const val PREFIX = "dropline-live-"
    const val PUBLIC_LISTEN_URL = "https://afzalwasfi.github.io/dropline/listen.html"
    const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    const val MAX_DIRECT = 4     // listeners fed directly by the host
    const val MAX_RELAY = 3      // listeners each relay may feed

    private val secure = SecureRandom()

    /** 6 random characters from [ALPHABET] (same modulo mapping of a random byte as the JS). */
    fun makeCode(random: (Int) -> ByteArray = { n -> ByteArray(n).also { secure.nextBytes(it) } }): String =
        random(6).joinToString("") { ALPHABET[(it.toInt() and 0xFF) % ALPHABET.length].toString() }

    /** `String(s||'').toUpperCase().replace(/[^A-Z0-9]/g,'').slice(0,6)` */
    fun normCode(s: String?): String {
        if (s == null) return ""
        val up = s.uppercase()
        val sb = StringBuilder(6)
        for (c in up) {
            if ((c in 'A'..'Z') || (c in '0'..'9')) { sb.append(c); if (sb.length == 6) break }
        }
        return sb.toString()
    }

    fun peerId(code: String) = PREFIX + code
    fun shareUrl(code: String) = "$PUBLIC_LISTEN_URL#$code"

    /** Extracts a code from a pasted link (`…listen.html#CODE`, `?code=CODE`) or plain text. */
    fun codeFromInput(input: String): String {
        val t = input.trim()
        val hash = t.substringAfter('#', "")
        if (hash.isNotEmpty()) return normCode(java.net.URLDecoder.decode(hash, "UTF-8"))
        val q = Regex("[?&]code=([^&#]*)").find(t)?.groupValues?.get(1)
        if (q != null) return normCode(q)
        if (t.contains("://")) return ""
        return normCode(t)
    }

    /** `Math.random().toString(36).slice(2)`-like token (PeerJS uses it for the socket token and connection ids). */
    fun randomToken(random: Random = Random.Default): String {
        val a = "0123456789abcdefghijklmnopqrstuvwxyz"
        return (1..11).map { a[random.nextInt(a.length)] }.joinToString("")
    }
}
