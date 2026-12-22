package lu.andreasbraun.objectscan

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun stamp(time: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(time))

/** What happened while one model was made. Every line is written at once, so it survives a crash. */
class RunLog(folder: File) {
    val file = File(folder, "model-run.txt")
    private val before = File(folder, "model-run-before.txt")
    private var began = 0L

    fun start(title: String) {
        file.parentFile?.mkdirs()
        if (file.exists()) file.renameTo(before)
        began = SystemClock.elapsedRealtime()
        file.writeText("$title, ${stamp(System.currentTimeMillis())}, app ${BuildConfig.VERSION_NAME}\n")
    }

    fun line(text: String) = file.appendText("%6.1f s  %s\n".format(Locale.ROOT, (SystemClock.elapsedRealtime() - began) / 1000.0, text))

    /** False if the app was closed in the middle of the last run. */
    fun ended(): Boolean = !file.exists() || file.readLines().any { it.contains(END) }

    fun text(): String = listOf(before, file).filter { it.exists() }.joinToString("\n") { it.readText() }

    companion object {
        const val END = "END:"
    }
}

/** One time that the app did not close by itself or by hand. */
class Closed(val time: Long, val reason: String, val plain: String)

class Diagnostics(private val context: Context) {

    private val folder = File(context.filesDir, "log")
    private val crash = File(folder, "crash.txt")
    private val manager = context.getSystemService(ActivityManager::class.java)
    val run = RunLog(folder)

    /** Notes errors in the Kotlin part, which Android's own record leaves out. */
    fun watch() {
        val usual = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                folder.mkdirs()
                crash.writeText("${stamp(System.currentTimeMillis())}, app ${BuildConfig.VERSION_NAME}, thread ${thread.name}\n${e.stackTraceToString().take(12_000)}\n")
            }
            usual?.uncaughtException(thread, e)
        }
    }

    private fun exits(): List<ApplicationExitInfo> = runCatching { manager.getHistoricalProcessExitReasons(context.packageName, 0, 16) }.getOrDefault(emptyList())

    /** The latest unexpected end after [since], or null. */
    fun lastClosed(since: Long): Closed? {
        val interrupted = !run.ended()
        return exits().filter { it.timestamp > since }.firstNotNullOfOrNull { e ->
            val plain = when (e.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "An error in the model maker closed it."
                ApplicationExitInfo.REASON_CRASH -> "An error in the app closed it."
                ApplicationExitInfo.REASON_ANR -> "It had stopped responding."
                ApplicationExitInfo.REASON_LOW_MEMORY -> "Android closed it because the phone ran out of memory."
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android closed it because it used too much power or memory."
                // Android names no cause here. It also happens when an app in the background is cleared away, which is no problem.
                ApplicationExitInfo.REASON_SIGNALED ->
                    if (interrupted || e.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) "Android closed it, most likely because memory ran out." else null
                else -> null
            }
            plain?.let { Closed(e.timestamp, name(e.reason), it) }
        }
    }

    private fun name(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit by itself"
        ApplicationExitInfo.REASON_SIGNALED -> "signalled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH in Kotlin"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH in C++"
        ApplicationExitInfo.REASON_ANR -> "NOT RESPONDING"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE USE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by hand"
        ApplicationExitInfo.REASON_OTHER -> "other"
        else -> "reason $reason"
    }

    /** Everything that helps to find a problem. Contains no pictures. */
    fun report(scans: List<SavedScan>, lockOf: (String) -> String?): String = buildString {
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        append("OBJECT SCAN REPORT, ").append(stamp(System.currentTimeMillis())).append('\n')
        append("app ").append(BuildConfig.VERSION_NAME).append(", ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(", Android ").append(Build.VERSION.RELEASE).append(", ").append(Build.DISPLAY).append('\n')
        append("memory ").append(memory.totalMem / 1_000_000).append(" MB, free ").append(memory.availMem / 1_000_000)
            .append(" MB, Android gets nervous below ").append(memory.threshold / 1_000_000).append(" MB\n")

        append("\nSCANS\n")
        for (s in scans) append(s.name).append(": ").append(s.pictures).append(" views, ").append(s.bytes / 1_000_000).append(" MB")
            .append(if (s.hasModel) ", with model" else "").append(lockOf(s.name)?.let { "\n  $it" } ?: "").append('\n')

        append("\nLAST MODEL RUNS\n").append(run.text().ifBlank { "none recorded\n" })

        append("\nWHY THE APP CLOSED, latest first\n")
        val all = exits()
        var traces = 0
        if (all.isEmpty()) append("nothing recorded\n")
        for (e in all) {
            append(stamp(e.timestamp)).append("  ").append(name(e.reason)).append(", status ").append(e.status).append(", importance ").append(e.importance)
                .append(", memory ").append(e.rss / 1024).append(" MB, ").append(e.description ?: "no description").append('\n')
            if (e.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && traces++ < 3) {
                val trace = runCatching { e.traceInputStream?.use { it.readBytes() } }.getOrNull()
                append(trace?.let { runCatching { readTombstone(it) }.getOrNull() }?.ifBlank { null } ?: "  no trace left\n")
            }
        }
        if (crash.exists()) append("\nLAST ERROR IN KOTLIN\n").append(crash.readText())
    }
}
