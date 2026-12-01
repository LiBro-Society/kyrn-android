package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures uncaught exceptions into a private local file on-device so the next launch can offer
 * one dialog letting the user copy or dismiss the crash report. Nothing is uploaded.
 */
object CrashReporter {
    private const val FILE_NAME = "last_crash_report.txt"
    private val installed = AtomicBoolean(false)

    private val _pendingReport = MutableStateFlow<String?>(null)
    val pendingReport: StateFlow<String?> = _pendingReport.asStateFlow()

    private fun reportFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeReport(app, throwable)
            } catch (_: Exception) { }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun writeReport(
        context: Context,
        throwable: Throwable,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val app = context.applicationContext
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
        val trace = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString()
        val report = buildString {
            append("Time: ").append(stamp).append('\n')
            append("Version: ").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            append('\n')
            append(trace)
        }
        val f = reportFile(app)
        f.parentFile?.mkdirs()
        f.writeText(report, Charsets.UTF_8)
        _pendingReport.value = report
        return report
    }

    fun loadPendingReport(context: Context): String? {
        val f = reportFile(context)
        val content = try {
            if (f.isFile) f.readText(Charsets.UTF_8).takeIf { it.isNotBlank() } else null
        } catch (_: Exception) {
            null
        }
        _pendingReport.value = content
        return content
    }

    fun dismiss(context: Context) {
        try {
            reportFile(context).delete()
        } catch (_: Exception) { }
        _pendingReport.value = null
    }
}
