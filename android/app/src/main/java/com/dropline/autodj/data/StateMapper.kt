package com.dropline.autodj.data

import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.state.PartyMeta
import com.dropline.autodj.state.QueueItem
import com.dropline.autodj.state.TransitionUi
import com.dropline.autodj.youtube.YouTube
import com.dropline.core.engine.EngineSnapshot
import com.dropline.core.engine.PlanInfo
import com.dropline.core.engine.Planner
import com.dropline.core.engine.Settings
import com.dropline.core.model.Analysis
import java.util.Locale
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/** Pure functions turning model + engine snapshot into the UI contract (web/app.js render + updateMixCard). */
object StateMapper {
    private val WORKING = setOf(ItemStatus.RESOLVING, ItemStatus.DOWNLOADING, ItemStatus.DECODING, ItemStatus.ANALYZING)

    fun fmt(sec: Double): String {
        val s = if (sec.isFinite() && sec >= 0) sec else 0.0
        val m = floor(s / 60).toInt()
        val x = floor(s % 60).toInt()
        return "$m:${x.toString().padStart(2, '0')}"
    }

    private fun f1(x: Double) = String.format(Locale.US, "%.1f", x)
    private fun f0(x: Double) = String.format(Locale.US, "%.0f", x)

    fun queueItem(i: Item, cur: Analysis?, curUid: Long?, settings: Settings): QueueItem {
        val a = i.analysis
        val match = if (a != null && cur != null && i.uid != curUid && !i.played && settings.smart)
            (Planner.mixScore(cur, a, settings).total * 100).roundToInt() else null
        return QueueItem(
            uid = i.uid,
            title = cleanTitle(i.title),
            artist = i.channel,
            thumbnailUrl = i.ytId?.let { YouTube.thumbnailUrl(it) },
            durationSec = i.duration ?: a?.duration,
            status = i.status,
            progress = i.progress,
            bpm = a?.bpm,
            camelot = a?.key?.camelot,
            keyName = a?.key?.name,
            energy = a?.energy,
            matchPct = match,
            pinned = i.pinned,
            error = i.error,
        )
    }

    /** "8A → 9A ✓ harmonic" (web updateMixCard `keys`). */
    fun keysText(p: PlanInfo): String {
        val A = p.outgoing.a.key
        val B = p.incoming.a.key
        val tag = when {
            min(A.conf, B.conf) < 0.2 -> " ? key uncertain"
            p.keyScore >= 0.8 -> " ✓ harmonic"
            p.keyScore >= 0.5 -> " ~ compatible"
            else -> " ⚠ clash"
        }
        return "${A.camelot} → ${B.camelot}$tag"
    }

    /** "128.0 BPM locked" for blends, "124 → 128 BPM" for cuts. */
    fun bpmsText(p: PlanInfo): String {
        val A = p.outgoing.a
        val B = p.incoming.a
        return if (p.kind == "blend") "${f1(A.bpm * p.rateOut)} BPM locked" else "${f0(A.bpm)} → ${f0(B.bpm)} BPM"
    }

    /** Mix card for a planned / running transition (null when there is no plan). */
    fun transition(snap: EngineSnapshot?): TransitionUi? {
        val p = snap?.plan ?: return null
        val now = snap.now
        val keys = keysText(p)
        val span = maxOf(0.01, p.tEnd - p.tStart)
        return when {
            now < p.tStart -> TransitionUi(p.label, "$keys · ${bpmsText(p)}", TransitionUi.Phase.WAITING, p.tStart - now, 0f)
            now < p.tSwap && !p.swapped -> TransitionUi(
                p.label,
                "${if (p.kind == "blend") "Bass swap" else "Drop"} in ${f1(p.tSwap - now)} s · $keys",
                TransitionUi.Phase.BLENDING, null, ((now - p.tStart) / span).toFloat().coerceIn(0f, 1f),
            )
            else -> TransitionUi(
                p.label, "Now: ${p.incoming.track.title} · $keys", TransitionUi.Phase.SWAPPED, null,
                min(1.0, (now - p.tStart) / span).toFloat().coerceIn(0f, 1f),
            )
        }
    }

    /** web updateMixCard `status` line. */
    fun statusText(items: List<Item>, snap: EngineSnapshot?, engineExists: Boolean): String {
        val ready = items.count { it.status == ItemStatus.READY || it.status == ItemStatus.NEXT }
        val working = items.count { it.status in WORKING }
        if (items.isEmpty() && !engineExists) return "Add music, then press Start"
        if (!engineExists) {
            return "$ready track${if (ready == 1) "" else "s"} ready${if (working > 0) " · preparing $working more" else ""} — press Start"
        }
        if (snap != null && !snap.running) return "Paused"
        val cur = snap?.current
        if (cur != null) return "Now playing: ${cur.track.title}"
        return when {
            ready > 0 -> "Starting… loading the first track"
            working > 0 -> "Waiting for the first track to be analysed…"
            else -> "Add some music"
        }
    }

    /** web updateMixCard detail line when no transition is planned (for the UI's idle mix card). */
    fun idleDetail(items: List<Item>, snap: EngineSnapshot?): String {
        val ready = items.count { it.status == ItemStatus.READY || it.status == ItemStatus.NEXT }
        val working = items.count { it.status in WORKING }
        if (snap == null) return "Drop files or paste YouTube links below"
        return if (snap.current != null) {
            when {
                snap.busy -> "Preparing the next mix…"
                ready > 0 -> "Planning the next mix…"
                working > 0 -> "Downloading & analysing more tracks…"
                else -> "Add more music to keep the party going"
            }
        } else if (snap.running) {
            if (ready > 0) "Loading first track" else if (working > 0) "Waiting for the first track to be analysed…" else "Add some music"
        } else "Paused"
    }

    /** web partyMeta(): now-playing info for Listen Together listeners. */
    fun partyMeta(snap: EngineSnapshot?): PartyMeta {
        val cur = snap?.current ?: return PartyMeta(title = "Waiting for the first track…")
        val rate = snap.decks.firstOrNull { it.track?.track?.uid == cur.track.uid }?.rate ?: 1.0
        val p = snap.plan?.takeIf { !it.swapped }
        return PartyMeta(
            title = cur.track.title,
            channel = cur.track.artist,
            ytId = cur.track.ytId,
            bpm = (cur.a.bpm * rate * 10).roundToInt() / 10.0,
            key = cur.a.key.camelot,
            keyName = cur.a.key.name,
            next = p?.incoming?.track?.title,
            mix = p?.label,
        )
    }

    /** Camelot wheel colour (web camelotColor: hsl((num-1)*30+140, 85%, 62%)) as ARGB, for the UI. */
    fun camelotColor(num: Int?): Long {
        if (num == null) return 0xFF444444
        val h = (((num - 1) * 30 + 140) % 360) / 360.0
        val s = 0.85; val l = 0.62
        val q = if (l < 0.5) l * (1 + s) else l + s - l * s
        val p = 2 * l - q
        fun hue(t0: Double): Double {
            var t = t0
            if (t < 0) t += 1.0
            if (t > 1) t -= 1.0
            return when {
                t < 1 / 6.0 -> p + (q - p) * 6 * t
                t < 1 / 2.0 -> q
                t < 2 / 3.0 -> p + (q - p) * (2 / 3.0 - t) * 6
                else -> p
            }
        }
        val r = (hue(h + 1 / 3.0) * 255).roundToInt()
        val g = (hue(h) * 255).roundToInt()
        val b = (hue(h - 1 / 3.0) * 255).roundToInt()
        return 0xFF000000 or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
    }
}
