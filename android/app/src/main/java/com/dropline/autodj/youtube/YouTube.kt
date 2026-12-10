package com.dropline.autodj.youtube

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One video from [YouTube.resolve] (same fields as server.py's /api/resolve items). */
@Serializable
data class YtItem(val id: String, val title: String, val duration: Double? = null, val channel: String = "")

/** A YouTube failure with a message that is already friendly enough to show in the UI log. */
class YouTubeException(message: String, val kind: String = "other") : Exception(message) {
    /** Bot checks / network hiccups are worth retrying later; a removed video is not. */
    val retryable: Boolean get() = kind == "bot" || kind == "network" || kind == "other"
}

/** The Python side (app/src/main/python/dropline_yt.py). Blocking calls; [YouTube] runs them off the main thread. */
interface YouTubeBridge {
    fun resolveJson(query: String): String
    fun downloadJson(id: String, destDir: String, progress: ProgressSink): String
    fun cancel(id: String)
}

/** Passed to Python as the progress callback: dropline_yt calls `cb.onProgress(frac)`. */
fun interface ProgressSink { fun onProgress(fraction: Double) }

@Serializable
internal data class ResolveReply(val ok: Boolean, val items: List<YtItem> = emptyList(), val error: String? = null, val kind: String? = null)

@Serializable
internal data class DownloadReply(val ok: Boolean, val path: String? = null, val ext: String? = null, val acodec: String? = null,
                                  val error: String? = null, val kind: String? = null)

/** Resolve YouTube links / playlists / song names and download their audio via yt-dlp. */
class YouTube(private val bridge: YouTubeBridge) {

    suspend fun resolve(query: String): List<YtItem> = withContext(Dispatchers.IO) { parseResolve(bridge.resolveJson(query)) }

    /** Downloads (or reuses) `<destDir>/<id>.<ext>`. Cancelling the coroutine aborts the download. */
    suspend fun download(id: String, destDir: File, onProgress: (Float) -> Unit = {}): File {
        destDir.mkdirs()
        val json = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { bridge.cancel(id) } }
            Dispatchers.IO.asExecutor().execute {
                try {
                    val r = bridge.downloadJson(id, destDir.absolutePath) { f -> onProgress(f.toFloat().coerceIn(0f, 1f)) }
                    cont.resume(r)
                } catch (t: Throwable) {
                    cont.resumeWithException(t)
                }
            }
        }
        return File(parseDownload(json))
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

        fun thumbnailUrl(id: String) = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

        fun parseResolve(s: String): List<YtItem> {
            val r = try { json.decodeFromString(ResolveReply.serializer(), s) } catch (e: Exception) {
                throw YouTubeException("Unexpected reply from the YouTube helper")
            }
            if (!r.ok) throw YouTubeException(r.error ?: "YouTube lookup failed", r.kind ?: "other")
            return r.items.filter { ID_RE.matches(it.id) }.distinctBy { it.id }
        }

        fun parseDownload(s: String): String {
            val r = try { json.decodeFromString(DownloadReply.serializer(), s) } catch (e: Exception) {
                throw YouTubeException("Unexpected reply from the YouTube helper")
            }
            if (!r.ok || r.path.isNullOrEmpty()) throw YouTubeException(r.error ?: "Download failed", r.kind ?: "other")
            return r.path
        }

        val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
