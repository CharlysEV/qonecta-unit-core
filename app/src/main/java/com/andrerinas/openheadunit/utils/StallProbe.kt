package com.andrerinas.openheadunit.utils

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Catches freezes of the projection in the act.
 *
 * On the C10 every audible music dropout coincided with ~0.5-1.6 s in which the whole app went
 * quiet at once: display, video decode and the audio reader. A log written after the fact cannot
 * say why. This thread wakes every [TICK_MS] and tells two shapes apart:
 *
 * - **process pause**: the probe itself wakes far too late, so nothing in the process ran -
 *   a garbage-collection pause or the system starving the app of CPU (GC deltas say which);
 * - **main thread blocked**: the probe runs but a task posted to the main thread does not, so
 *   something on the main thread is holding it - its stack, and the transport threads', are logged.
 *
 * Cheap when nothing happens (one wake and one post per 100 ms); stacks are only taken on a stall.
 */
object StallProbe {
    private const val TICK_MS = 100L
    private const val PROCESS_PAUSE_MS = 400L
    private const val MAIN_BLOCK_MS = 500L
    private const val STACK_DEPTH = 14

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var thread: Thread? = null
    @Volatile private var mainPending = false

    @Synchronized
    fun start() {
        if (thread != null) return
        thread = Thread({ loop() }, "QU-StallProbe").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        AppLog.i("StallProbe: started")
    }

    @Synchronized
    fun stop() {
        thread?.interrupt()
        thread = null
    }

    private fun stat(name: String): Long = runCatching { Debug.getRuntimeStat(name)?.toLong() ?: -1L }.getOrDefault(-1L)

    private class Gc(val count: Long, val timeMs: Long, val blockingCount: Long, val blockingMs: Long) {
        fun minus(o: Gc) = "gc +${count - o.count} (${timeMs - o.timeMs} ms), blocking gc +${blockingCount - o.blockingCount} (${blockingMs - o.blockingMs} ms)"
    }

    private fun gc() = Gc(
        stat("art.gc.gc-count"), stat("art.gc.gc-time"),
        stat("art.gc.blocking-gc-count"), stat("art.gc.blocking-gc-time"),
    )

    private fun loop() {
        val self = Thread.currentThread()
        var lastTick = SystemClock.elapsedRealtime()
        var lastGc = gc()
        var postedAt = 0L
        var reportedThisBlock = false
        while (thread === self) {
            try {
                Thread.sleep(TICK_MS)
            } catch (e: InterruptedException) {
                break
            }
            val now = SystemClock.elapsedRealtime()
            val lateMs = now - lastTick - TICK_MS
            lastTick = now
            if (lateMs >= PROCESS_PAUSE_MS) {
                val g = gc()
                AppLog.w("StallProbe: whole process paused ~${lateMs} ms (probe woke late) - ${g.minus(lastGc)}")
                lastGc = g
            }
            if (!mainPending) {
                mainPending = true
                postedAt = now
                reportedThisBlock = false
                main.post { mainPending = false }
            } else if (!reportedThisBlock && now - postedAt >= MAIN_BLOCK_MS) {
                reportedThisBlock = true
                val g = gc()
                AppLog.w("StallProbe: main thread blocked ${now - postedAt} ms - ${g.minus(lastGc)}\n${stacks()}")
                lastGc = g
            } else if (reportedThisBlock && !mainPending) {
                reportedThisBlock = false
            }
        }
    }

    private fun stacks(): String {
        val wanted = Thread.getAllStackTraces().filterKeys { t ->
            t === Looper.getMainLooper().thread || t.name.startsWith("AapTransport") || t.name.startsWith("AudioPlayback")
        }
        return wanted.entries.joinToString("\n") { (t, frames) ->
            "  [${t.name} ${t.state}]\n" + frames.take(STACK_DEPTH).joinToString("\n") { "    at $it" }
        }
    }
}
