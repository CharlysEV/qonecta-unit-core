package com.andrerinas.openheadunit.utils

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Read-only health notes for the diagnostic journal, so a car restart can be explained afterwards:
 * - at start: whether the car rebooted completely, only Android (system_server) restarted, or
 *   only Qonecta was restarted, plus why the previous Qonecta process ended;
 * - once a minute: how much memory and processor Qonecta uses and how much memory the car has left;
 * - at start: how much disk Qonecta takes (app, data, cache, by folder) and the car's free space.
 * One line a minute, no binder calls to the car's own services.
 */
object SystemHealthLog {
    private const val PREFS = "qu_system_health"
    private const val PERIOD_MS = 60_000L
    private const val MB = 1024L * 1024L

    @Volatile private var started = false
    private var lastCpuMs = -1L
    private var lastWallMs = -1L

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        val thread = HandlerThread("qu-health", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val h = Handler(thread.looper)
        h.post { runCatching { logStartup(app) }.onFailure { AppLog.w("[Health] start note failed: ${it.message}") } }
        h.postDelayed({
            runCatching { AppLog.i(diskNote(app)) }.onFailure { AppLog.w("[Health] disk note failed: ${it.message}") }
        }, 20_000L)
        h.postDelayed(object : Runnable {
            override fun run() {
                runCatching { AppLog.i(sample(app)) }
                h.postDelayed(this, PERIOD_MS)
            }
        }, PERIOD_MS)
    }

    /** Called from Application.onTrimMemory: the car's Android is short of memory. */
    fun onTrimMemory(context: Context, level: Int) {
        runCatching { AppLog.w("[Health] Android asked to free memory (level=$level) · ${sample(context.applicationContext)}") }
    }

    private fun logStartup(app: Context) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val kernelBootAt = now - SystemClock.elapsedRealtime()
        val bootCount = runCatching {
            android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
        }.getOrDefault(-1)
        val ssCount = getprop("sys.system_server.start_count").toIntOrNull() ?: -1
        val ssElapsed = getprop("sys.system_server.start_elapsed").toLongOrNull() ?: -1L

        val prevBootAt = prefs.getLong("kernel_boot_at", 0L)
        val prevBootCount = prefs.getInt("boot_count", -1)
        val prevSsCount = prefs.getInt("ss_count", -1)
        val sameKernel = prevBootAt != 0L && abs(kernelBootAt - prevBootAt) < 60_000L &&
            (bootCount < 0 || prevBootCount < 0 || bootCount == prevBootCount)
        val what = when {
            prevBootAt == 0L -> "first note on this car"
            !sameKernel -> "the car REBOOTED COMPLETELY since Qonecta last started"
            ssCount >= 0 && prevSsCount >= 0 && ssCount != prevSsCount ->
                "ANDROID RESTARTED (system_server ${prevSsCount}→${ssCount}) without a full reboot"
            else -> "same car boot: only Qonecta was restarted"
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        AppLog.i(
            "[Health] start: $what · car booted ${fmt.format(Date(kernelBootAt))} · bootCount=$bootCount" +
                " · systemServerStarts=$ssCount" + (if (ssElapsed >= 0) " (last at +${ssElapsed / 1000} s)" else ""),
        )
        prefs.edit().putLong("kernel_boot_at", kernelBootAt).putInt("boot_count", bootCount).putInt("ss_count", ssCount).apply()

        if (Build.VERSION.SDK_INT >= 30) {
            val am = app.getSystemService(ActivityManager::class.java) ?: return
            val lastSeen = prefs.getLong("exit_seen_at", 0L)
            val exits = runCatching { am.getHistoricalProcessExitReasons(app.packageName, 0, 5) }.getOrDefault(emptyList())
            for (e in exits.filter { it.timestamp > lastSeen }.sortedBy { it.timestamp }) {
                AppLog.i(
                    "[Health] previous Qonecta end: ${fmt.format(Date(e.timestamp))} · ${reasonName(e.reason)}" +
                        " · status=${e.status} · importance=${e.importance} · pss=${e.pss / 1024} MB rss=${e.rss / 1024} MB" +
                        (e.description?.let { " · $it" } ?: ""),
                )
            }
            exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("exit_seen_at", maxOf(it, lastSeen)).apply() }
        }
    }

    internal fun sample(app: Context): String {
        val rt = Runtime.getRuntime()
        val javaUsed = (rt.totalMemory() - rt.freeMemory()) / MB
        val javaMax = rt.maxMemory() / MB
        val native = Debug.getNativeHeapAllocatedSize() / MB
        val pss = Debug.getPss() / 1024
        var rss = -1L
        var threads = -1
        runCatching {
            File("/proc/self/status").forEachLine { l ->
                when {
                    l.startsWith("VmRSS:") -> rss = l.filter(Char::isDigit).toLong() / 1024
                    l.startsWith("Threads:") -> threads = l.filter(Char::isDigit).toInt()
                }
            }
        }
        val fds = runCatching { File("/proc/self/fd").list()?.size ?: -1 }.getOrDefault(-1)
        val cpuMs = Process.getElapsedCpuTime()
        val wallMs = SystemClock.elapsedRealtime()
        val cpu = if (lastCpuMs >= 0 && wallMs > lastWallMs) {
            val pct = (cpuMs - lastCpuMs) * 100.0 / (wallMs - lastWallMs)
            String.format(Locale.US, "cpu=%.1f%% of one core (%.1f%% of %d cores)", pct, pct / CORES, CORES)
        } else "cpu=measuring"
        lastCpuMs = cpuMs
        lastWallMs = wallMs
        val mi = ActivityManager.MemoryInfo()
        runCatching { app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mi) }
        return "[Health] Qonecta pss=${pss} MB rss=${rss} MB java=${javaUsed}/${javaMax} MB native=${native} MB" +
            " threads=$threads fds=$fds · $cpu · car free=${mi.availMem / MB}/${mi.totalMem / MB} MB" +
            " (Android low-memory line ${mi.threshold / MB} MB, low=${mi.lowMemory})"
    }

    private val CORES = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    /** Disk used by Qonecta (as Android counts it) plus the biggest folders, and the car's free space. */
    internal fun diskNote(app: Context): String {
        val sb = StringBuilder("[Health] disk:")
        if (Build.VERSION.SDK_INT >= 26) {
            runCatching {
                val ssm = app.getSystemService(android.app.usage.StorageStatsManager::class.java)
                val st = ssm.queryStatsForUid(android.os.storage.StorageManager.UUID_DEFAULT, Process.myUid())
                sb.append(" Qonecta app=${st.appBytes / MB} MB data=${st.dataBytes / MB} MB (cache ${st.cacheBytes / MB} MB)")
            }.onFailure { sb.append(" Qonecta totals unavailable (${it.javaClass.simpleName})") }
        }
        val dirs = ArrayList<Pair<String, Long>>()
        app.dataDir?.listFiles()?.forEach { f -> dirs += f.name to sizeOf(f) }
        app.getExternalFilesDir(null)?.let { dirs += "external" to sizeOf(it) }
        app.externalCacheDir?.let { dirs += "external-cache" to sizeOf(it) }
        val top = dirs.filter { it.second >= MB }.sortedByDescending { it.second }.take(8)
        if (top.isNotEmpty()) sb.append(" · folders: ").append(top.joinToString(", ") { "${it.first}=${it.second / MB} MB" })
        // What fills the cache, folder by folder.
        val cacheParts = app.cacheDir.listFiles().orEmpty().map { it.name to sizeOf(it) }
            .filter { it.second >= MB }.sortedByDescending { it.second }.take(6)
        if (cacheParts.isNotEmpty()) sb.append(" · in cache: ").append(cacheParts.joinToString(", ") { "${it.first}=${it.second / MB} MB" })
        runCatching {
            val fs = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            sb.append(" · car free disk=${fs.availableBytes / MB}/${fs.totalBytes / MB} MB")
        }
        return sb.toString()
    }

    private fun sizeOf(f: File): Long = runCatching {
        if (f.isFile) f.length() else f.walkTopDown().onFail { _, _ -> }.filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    private fun getprop(name: String): String = runCatching {
        val p = ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
        p.waitFor()
        out
    }.getOrDefault("")

    private fun reasonName(r: Int): String = when (r) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "closed itself"
        ApplicationExitInfo.REASON_SIGNALED -> "killed by a signal"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY (killed by Android)"
        ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH (native)"
        ApplicationExitInfo.REASON_ANR -> "ANR (not responding)"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE RESOURCE USE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "stopped by the user"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "a dependency died"
        ApplicationExitInfo.REASON_OTHER -> "other (system)"
        14 -> "frozen by Android"
        15 -> "package state change"
        16 -> "Qonecta was updated"
        else -> "unknown ($r)"
    }
}
