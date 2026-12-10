package com.dropline.autodj.youtube

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

/** [YouTubeBridge] backed by Chaquopy. Python is started lazily on first use (never on the main thread by [YouTube]). */
class ChaquopyBridge(context: Context) : YouTubeBridge {
    private val app = context.applicationContext
    @Volatile private var module: PyObject? = null

    private fun mod(): PyObject {
        module?.let { return it }
        synchronized(this) {
            module?.let { return it }
            if (!Python.isStarted()) Python.start(AndroidPlatform(app))
            val m = Python.getInstance().getModule("dropline_yt")
            module = m
            return m
        }
    }

    /** Start Python and import yt-dlp ahead of the first lookup (blocking; call off the main thread). */
    fun warmUp() { mod() }

    override fun resolveJson(query: String): String = mod().callAttr("resolve_json", query).toString()

    override fun downloadJson(id: String, destDir: String, progress: ProgressSink): String =
        mod().callAttr("download_json", id, destDir, progress).toString()

    override fun cancel(id: String) { module?.callAttr("cancel", id) }
}
