package com.dropline.autodj.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.dropline.autodj.decode.AudioSource
import com.dropline.autodj.decode.TrackDecoder
import com.dropline.autodj.state.ItemStatus
import com.dropline.autodj.youtube.YouTube
import com.dropline.autodj.youtube.YtItem
import com.dropline.core.model.Analysis
import com.dropline.core.model.Pcm
import com.dropline.core.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private fun atomicWrite(f: File, text: String) {
    f.parentFile?.mkdirs()
    val tmp = File(f.parentFile, f.name + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
}

/** Settings + queue as JSON in filesDir. */
class JsonStore(private val dir: File) : Store {
    private val settingsFile = File(dir, "settings.json")
    private val queueFile = File(dir, "queue.json")
    private val nameFile = File(dir, "username.txt")

    override fun loadSettings(): SavedSettings? =
        settingsFile.takeIf { it.isFile }?.let { runCatching { json.decodeFromString(SavedSettings.serializer(), it.readText()) }.getOrNull() }

    override fun saveSettings(s: SavedSettings) = atomicWrite(settingsFile, json.encodeToString(SavedSettings.serializer(), s))

    override fun loadQueue(): List<SavedItem> =
        queueFile.takeIf { it.isFile }?.let { runCatching { json.decodeFromString(ListSerializer(SavedItem.serializer()), it.readText()) }.getOrNull() }
            ?: emptyList()

    override fun loadUserName(): String? = nameFile.takeIf { it.isFile }?.let { runCatching { it.readText().trim() }.getOrNull() }?.ifEmpty { null }
    override fun saveUserName(name: String) = atomicWrite(nameFile, name)

    override fun saveQueue(items: List<SavedItem>) = atomicWrite(queueFile, json.encodeToString(ListSerializer(SavedItem.serializer()), items))
}

/** Analysis JSON in filesDir/analysis/<key>.json, invalidated by [Analysis.ANALYSIS_VERSION]. */
class AnalysisCache(private val dir: File) {
    fun fileFor(key: String): File {
        val safe = if (key.startsWith("yt:") && key.length <= 20) "yt_" + key.substring(3).replace(Regex("[^A-Za-z0-9_-]"), "_")
        else "f_" + sha1(key)
        return File(dir, "$safe.json")
    }

    fun get(key: String): Analysis? {
        val f = fileFor(key)
        if (!f.isFile) return null
        val a = runCatching { json.decodeFromString(Analysis.serializer(), f.readText()) }.getOrNull()
        if (a == null || a.version != Analysis.ANALYSIS_VERSION) { f.delete(); return null }
        return a
    }

    fun put(key: String, a: Analysis) {
        runCatching { atomicWrite(fileFor(key), json.encodeToString(Analysis.serializer(), a)) }
    }

    companion object {
        fun sha1(s: String): String = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** Downloaded YouTube audio in cacheDir/audio, pruned (oldest first) to [limitBytes]. */
class AudioCache(val dir: File, private val limitBytes: Long = 1_500L * 1024 * 1024) {
    private val partial = Regex("\\.(part|ytdl|temp|tmp)$")

    fun find(id: String): File? = dir.listFiles()?.firstOrNull {
        it.isFile && it.name.startsWith("$id.") && !partial.containsMatchIn(it.name) && it.length() > 0
    }

    /** Mark as recently used (pruning goes by last-modified). */
    fun touch(f: File) { f.setLastModified(System.currentTimeMillis()) }

    fun prune(keep: Set<String> = emptySet()) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= limitBytes) break
            if (keep.any { f.name.startsWith("$it.") }) continue
            val len = f.length()
            if (f.delete()) total -= len
        }
    }
}

/** [TrackSource] on Android: yt-dlp (Chaquopy) + MediaCodec + DropLineAnalyzer, with the caches above. */
class AndroidTrackSource(
    context: Context,
    private val youtube: YouTube,
    private val decoder: TrackDecoder,
    private val analysisCache: AnalysisCache,
    private val audioCache: AudioCache,
) : TrackSource {
    private val app = context.applicationContext

    override suspend fun resolve(query: String): List<YtItem> = youtube.resolve(query)

    private suspend fun ytFile(id: String, onProgress: (Float) -> Unit): File {
        audioCache.find(id)?.let { audioCache.touch(it); return it }
        val f = youtube.download(id, audioCache.dir, onProgress)
        withContext(Dispatchers.IO) { audioCache.prune(keep = setOf(id)) }
        return f
    }

    override suspend fun prepare(req: PrepareRequest, onStage: (ItemStatus, Float?) -> Unit): Analysis {
        val key = req.cacheKey
        if (key != null) withContext(Dispatchers.IO) { analysisCache.get(key) }?.let { return it }
        val src: AudioSource = when (req.kind) {
            Kind.YT -> {
                onStage(ItemStatus.DOWNLOADING, 0f)
                val f = ytFile(req.ytId ?: error("missing YouTube id")) { p -> onStage(ItemStatus.DOWNLOADING, p) }
                AudioSource.FilePath(f.absolutePath)
            }
            Kind.FILE -> AudioSource.of(req.uri ?: error("missing file"))
        }
        onStage(ItemStatus.DECODING, null)
        val a = decoder.analyze(src) { onStage(ItemStatus.ANALYZING, null) }
        if (key != null) withContext(Dispatchers.IO) { analysisCache.put(key, a) }
        return a
    }

    override suspend fun loadPcm(track: Track, sampleRate: Int): Pcm {
        val src = when {
            track.ytId != null -> AudioSource.FilePath(ytFile(track.ytId!!) {}.absolutePath)
            track.uri != null -> AudioSource.of(track.uri!!)
            else -> error("track has no source")
        }
        return decoder.decodePcm(src, sampleRate)
    }

    override suspend fun describeLocal(uri: String): LocalFileInfo? = withContext(Dispatchers.IO) {
        val u = Uri.parse(uri)
        if (u.scheme == "content") {
            try { app.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {
                // GET_CONTENT pickers don't grant persistable permission: still playable this session
            }
        }
        var name: String? = null
        var size: Long? = null
        try {
            app.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) {}
        if (u.scheme == "file" || u.scheme == null) {
            val f = File(u.path ?: uri)
            if (!f.isFile) return@withContext null
            name = name ?: f.name
            size = size ?: f.length()
        }
        val mime = runCatching { app.contentResolver.getType(u) }.getOrNull()
        LocalFileInfo(uri, name ?: u.lastPathSegment ?: "Local file", size, mime)
    }
}
