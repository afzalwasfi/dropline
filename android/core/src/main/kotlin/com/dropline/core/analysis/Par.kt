package com.dropline.core.analysis

import java.util.concurrent.Callable
import java.util.concurrent.ForkJoinPool
import kotlin.math.max
import kotlin.math.min

/** Minimal data-parallel helper on the common ForkJoin pool (works on the JVM and Android). */
internal object Par {
    /**
     * Calls [body] (start, end) over [0, n) split into contiguous chunks of at least [minChunk],
     * in parallel when worthwhile; returns after all chunks completed (exceptions are rethrown).
     */
    fun chunks(n: Int, minChunk: Int, body: (Int, Int) -> Unit) {
        val threads = ForkJoinPool.getCommonPoolParallelism().coerceAtLeast(1)
        if (n <= minChunk || threads <= 1) { if (n > 0) body(0, n); return }
        val chunk = max(minChunk, (n + 4 * threads - 1) / (4 * threads))
        val tasks = ArrayList<Callable<Unit>>()
        var a = 0
        while (a < n) {
            val s = a
            val e = min(n, a + chunk)
            tasks.add(Callable { body(s, e) })
            a = e
        }
        if (tasks.size == 1) { tasks[0].call(); return }
        for (f in ForkJoinPool.commonPool().invokeAll(tasks)) {
            try { f.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        }
    }
}
