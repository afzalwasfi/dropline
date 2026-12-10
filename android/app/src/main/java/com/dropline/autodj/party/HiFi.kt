package com.dropline.autodj.party

/**
 * Port of `hiFi(sdp)` in web/party.js: ask for high-quality stereo Opus (WebRTC defaults are tuned
 * for voice). Applied to every local offer/answer before setLocalDescription, exactly like the web
 * version's `sdpTransform`, so both directions negotiate stereo=1 at up to 256 kbit/s.
 */
object HiFi {
    private const val EXTRA = "stereo=1;sprop-stereo=1;maxaveragebitrate=256000;useinbandfec=1;cbr=0"
    private val RTPMAP = Regex("""a=rtpmap:(\d+) opus/48000/2""", RegexOption.IGNORE_CASE)
    private val DROP = Regex("^(stereo|sprop-stereo|maxaveragebitrate|useinbandfec|cbr)=")

    fun apply(sdp: String): String {
        val m = RTPMAP.find(sdp) ?: return sdp
        val pt = m.groupValues[1]
        val fmtp = Regex("""a=fmtp:$pt ([^\r\n]*)""")
        val f = fmtp.find(sdp)
        if (f != null) {
            val kept = f.groupValues[1].split(';').map { it.trim() }.filter { it.isNotEmpty() && !DROP.containsMatchIn(it) }
            val line = "a=fmtp:$pt " + (kept + EXTRA).joinToString(";")
            return sdp.substring(0, f.range.first) + line + sdp.substring(f.range.last + 1)
        }
        return sdp.substring(0, m.range.first) + m.value + "\r\na=fmtp:$pt $EXTRA" + sdp.substring(m.range.last + 1)
    }
}
