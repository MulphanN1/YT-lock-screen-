package com.ytbg.app

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.webkit.WebViewCompat
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Traces why the app disappeared. It survives the process dying, so the reason can be read
 * on the next launch (Settings → Crash log).
 */
object Diagnostics {
    private const val KEY_EVENT = "diag_event"
    private const val KEY_CRASH = "diag_crash"
    private const val KEY_SNAPSHOT = "diag_snapshot"
    private const val KEY_PERF = "diag_perf"
    private const val MAX_EVENTS = 15
    private const val MAX_EXITS = 5

    /** Current resident set size (RSS) of this process in MB, read directly from /proc/self/status. */
    fun currentRssMb(): Int {
        return try {
            val line = File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmRSS:") }
            } ?: return 0
            val kb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: return 0
            (kb / 1024L).toInt()
        } catch (_: Exception) {
            0
        }
    }

    /** Saves the latest lightweight state & RAM snapshot so post-SIGKILL logs show what happened right before death. */
    fun recordSnapshot(context: Context, tag: String, started: Boolean, playing: Boolean) {
        try {
            val rss = currentRssMb()
            val state = "${if (started) "fg" else "bg"}/${if (playing) "play" else "pause"}"
            val entry = "${time(System.currentTimeMillis())} $tag ($state, rss ${rss}MB)"
            context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SNAPSHOT, entry)
                .apply()
        } catch (_: Exception) {
        }
    }

    /** Stores lightweight perf counters (page load latency, network errors, page-script timings). */
    fun recordPerf(context: Context, entry: String) {
        try {
            context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PERF, "${time(System.currentTimeMillis())} $entry")
                .apply()
        } catch (_: Exception) {
        }
    }

    /** Package and version of the system WebView: Huawei ships its own, often outdated one. */
    private fun webViewVersion(context: Context): String = try {
        WebViewCompat.getCurrentWebViewPackage(context)?.let { "${it.packageName} ${it.versionName}" } ?: "?"
    } catch (_: Exception) {
        "?"
    }

    /** Remembers the latest notable events, e.g. the page process crashing or low memory. */
    fun note(context: Context, text: String) {
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val entry = "${time(System.currentTimeMillis())} $text"
        val previous = prefs.getString(KEY_EVENT, null)
            ?.lines()
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val updated = (listOf(entry) + previous).take(MAX_EVENTS).joinToString("\n")
        prefs.edit().putString(KEY_EVENT, updated).apply()
    }

    /** Stores uncaught exceptions before the process goes down, then lets the system handle them. */
    fun installCrashHandler(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CRASH, "${time(System.currentTimeMillis())} ${error.javaClass.simpleName}: ${error.message}")
                    .commit()
            } catch (e: Exception) {
                // Nothing more can be done while crashing.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** A multi-line summary for the dialog, or null when there is nothing to show. */
    fun report(context: Context): String? {
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val lines = mutableListOf<String>()
        val header = "Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}) · build ${BuildConfig.BUILD_NUMBER} · rss ${currentRssMb()}MB"
        lines.add(header)
        lines.add("WebView: ${webViewVersion(context)}")
        prefs.getString(KEY_SNAPSHOT, null)?.let { lines.add("Last state: $it") }
        prefs.getString(KEY_PERF, null)?.let { lines.add("Perf: $it") }
        prefs.getString(KEY_CRASH, null)?.let { lines.add(context.getString(R.string.diag_crash, it)) }
        prefs.getString(KEY_EVENT, null)
            ?.lines()
            ?.filter { it.isNotBlank() }
            ?.forEach { lines.add(context.getString(R.string.diag_event, it)) }
        lastProcessExits(context).forEach { lines.add(context.getString(R.string.diag_process, it)) }
        return lines.takeIf { it.size > 1 }?.joinToString("\n")
    }

    /** Android 11+ keeps the reasons the previous processes ended (low memory, crash, killed...). */
    private fun lastProcessExits(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val manager = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        return manager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS).map { exit ->
            val details = mutableListOf<String>()
            if (exit.reason == ApplicationExitInfo.REASON_SIGNALED && exit.status > 0) {
                details.add(signalName(exit.status))
            }
            importanceName(exit.importance)?.let { details.add(it) }
            if (exit.rss > 0) details.add("rss ${exit.rss / 1024}MB")
            exit.description?.takeIf { it.isNotBlank() }?.let { details.add(it) }
            val suffix = details.takeIf { it.isNotEmpty() }?.joinToString(", ", " (", ")") ?: ""
            "${time(exit.timestamp)} ${reasonName(context, exit.reason)}$suffix"
        }
    }

    private fun signalName(signal: Int): String = when (signal) {
        6 -> "SIGABRT"
        9 -> "SIGKILL"
        11 -> "SIGSEGV"
        15 -> "SIGTERM"
        else -> "sig $signal"
    }

    private fun importanceName(importance: Int): String? = when (importance) {
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "fg"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "fg-service"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "visible"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "perceptible"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "service"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "cached"
        else -> null
    }

    private fun reasonName(context: Context, reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> context.getString(R.string.exit_self)
        ApplicationExitInfo.REASON_SIGNALED -> context.getString(R.string.exit_signaled)
        ApplicationExitInfo.REASON_LOW_MEMORY -> context.getString(R.string.exit_low_memory)
        ApplicationExitInfo.REASON_CRASH -> context.getString(R.string.exit_crash)
        ApplicationExitInfo.REASON_CRASH_NATIVE -> context.getString(R.string.exit_crash_native)
        ApplicationExitInfo.REASON_ANR -> context.getString(R.string.exit_anr)
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> context.getString(R.string.exit_init_failure)
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> context.getString(R.string.exit_permission_change)
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> context.getString(R.string.exit_excessive_resources)
        ApplicationExitInfo.REASON_USER_REQUESTED -> context.getString(R.string.exit_user_requested)
        ApplicationExitInfo.REASON_USER_STOPPED -> context.getString(R.string.exit_user_stopped)
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> context.getString(R.string.exit_dependency_died)
        ApplicationExitInfo.REASON_OTHER -> context.getString(R.string.exit_other)
        else -> when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                reason == ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE ->
                context.getString(R.string.exit_package_state_change)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED ->
                context.getString(R.string.exit_package_updated)
            else -> context.getString(R.string.exit_code, reason)
        }
    }

    private fun time(millis: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(millis))
}
