package com.andrerinas.openheadunit.utils

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the stack trace of the last crashes so the next diagnostic report can show them.
 *
 * The report reads the app's own logcat, which a crash takes away with the process; drivers could
 * say "it closes" and the report showed nothing (#110). The previous handler still runs afterwards,
 * so the system's own crash handling is unchanged.
 */
object CrashRecorder {

    private const val FILE_NAME = "last_crashes.txt"
    private const val MAX_CHARS = 24_000

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(app, previous))
    }

    /** The recorded crashes, newest first, or an empty string. */
    fun read(context: Context): String =
        runCatching { File(context.applicationContext.filesDir, FILE_NAME).takeIf { it.isFile }?.readText() }
            .getOrNull().orEmpty()

    internal fun format(versionName: String, threadName: String, error: Throwable, nowMs: Long): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(nowMs))
        return "=== $stamp · v$versionName · thread=$threadName ===\n${trace.take(8_000)}\n"
    }

    private class Handler(
        private val app: Context,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            runCatching {
                val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }
                    .getOrNull().orEmpty()
                val entry = format(version, thread.name, error, System.currentTimeMillis())
                val file = File(app.filesDir, FILE_NAME)
                val old = if (file.isFile) file.readText() else ""
                file.writeText((entry + old).take(MAX_CHARS))
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
