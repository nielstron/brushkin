package io.github.nielstron.brushkin

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Why Brushkin last stopped, so the next launch can offer to send a report — before GEGL and the
 * GPU driver are set up, which is where a crash on every launch would happen.
 *
 * Kotlin/Java crashes are written by an uncaught-exception handler. From Android 11 the system also
 * keeps the last exit's reason; from Android 12 a native crash comes with its tombstone (protobuf),
 * and a freeze (ANR) with its text trace.
 */
internal object CrashLog {
    class Report(
        /** What happened, for the screen: "crashed in native code", … */
        val summary: String,
        /** App, device and exit details, plus the Kotlin/Java stack trace when there is one. */
        val details: String,
        /** The system's trace: a native tombstone (.pb) or an ANR trace (.txt). */
        val trace: ByteArray?,
        val traceName: String?,
        /** The exit's time, remembered once the report is handled. */
        val time: Long,
    )

    /** The report found at startup, until the user sends or skips it. */
    @Volatile var startupReport: Report? = null

    private const val PREFS = "crash-log"
    private const val SEEN = "seen-exit"

    private fun javaFile(context: Context) = File(context.noBackupFilesDir, "crash/java-crash.txt")

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                javaFile(app).apply { parentFile!!.mkdirs() }
                    .writeText("time ${System.currentTimeMillis()}\nthread ${thread.name}\n${Log.getStackTraceString(error)}")
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** A crash or freeze since the last report the user sent or skipped, or null. */
    fun pending(context: Context): Report? {
        val java = javaFile(context).takeIf { it.exists() }?.readText()
        val javaTime = java?.lineSequence()?.firstOrNull()?.removePrefix("time ")?.toLongOrNull() ?: 0L
        val seen = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(SEEN, 0L)
        val exit = if (Build.VERSION.SDK_INT >= 30) {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1).firstOrNull()
                ?.takeIf { it.timestamp > seen && it.reason in REPORTED }
        } else null
        if (exit == null && java == null) return null

        val summary = when (exit?.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "crashed in native code"
            ApplicationExitInfo.REASON_ANR -> "stopped responding"
            else -> "crashed"
        }
        val time = maxOf(exit?.timestamp ?: 0L, javaTime)
        val trace = if (exit != null && Build.VERSION.SDK_INT >= 31 &&
            (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || exit.reason == ApplicationExitInfo.REASON_ANR)
        ) runCatching { exit.traceInputStream?.use { it.readBytes() } }.getOrNull() else null
        val traceName = trace?.let { if (exit?.reason == ApplicationExitInfo.REASON_ANR) "anr-trace.txt" else "tombstone.pb" }
        val details = buildString {
            appendLine("Brushkin ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.APPLICATION_ID})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Build: ${Build.FINGERPRINT}")
            appendLine("When: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT).format(Date(time))}")
            if (exit != null) {
                appendLine("Exit: ${reasonName(exit.reason)}, status ${exit.status}, importance ${exit.importance}")
                exit.description?.let { appendLine("Description: $it") }
            }
            if (trace != null && exit?.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                appendLine(); appendLine("Native crash:")
                // A bad excerpt mustn't crash this screen, which would then come up on every launch.
                append(runCatching { Tombstone.excerpt(trace) }.getOrElse { "(couldn’t read tombstone.pb: $it)\n" })
            }
            if (java != null) { appendLine(); appendLine("Kotlin/Java crash:"); append(java.lines().drop(1).joinToString("\n")) }
        }
        return Report(summary, details, trace, traceName, time)
    }

    /** Sent or skipped: don't offer it again. */
    fun handled(context: Context, report: Report) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong(SEEN, maxOf(prefs.getLong(SEEN, 0L), report.time)).apply()
        javaFile(context).delete()
        if (startupReport === report) startupReport = null
    }

    private val REPORTED = setOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR)

    private fun reasonName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "not responding (ANR)"
        else -> "reason $reason"
    }
}
