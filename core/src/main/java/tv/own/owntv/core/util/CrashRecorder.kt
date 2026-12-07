package tv.own.owntv.core.util

import android.content.Context
import android.os.Build
import tv.own.owntv.core.CoreBuildInfo
import java.io.File
import kotlin.system.exitProcess

/**
 * Keeps the last crash on disk so it survives the process dying.
 *
 * The 4.2.3 Live TV crash took days to find because the only way to see the stack trace was
 * `adb logcat`, and the people hitting it were watching television, not holding a laptop. A crash
 * that leaves no trace behind is a crash that has to be guessed at.
 *
 * This writes the trace to the app's own files directory the moment the process goes down, and
 * [PlaybackErrorLog.export] picks it up on the next launch — so the whole handover is
 * *More → Error log → Export*, and a file in Downloads that can be sent.
 *
 * The trace from a release build is obfuscated: retrace it with the `mapping.txt` of the matching
 * release. Line numbers are kept (`-keepattributes SourceFile,LineNumberTable`), so a retraced
 * trace names the exact line.
 */
object CrashRecorder {

    private const val FILE_NAME = "last_crash.txt"

    /**
     * Extra text appended to a recorded crash, supplied by whoever has diagnostics worth keeping —
     * today the player's live diagnostics ring. Core cannot reach into the player, so the player
     * hands its snapshot in here instead; unset, a crash is simply recorded without the extra
     * section. Set it alongside [install], before anything can throw.
     */
    var diagnostics: (() -> String)? = null

    /** Install from `Application.onCreate`, before anything else can throw. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Never let the recorder itself be the reason the process dies differently than it would
            // have: whatever happens here, the original handler still gets the original throwable.
            runCatching { write(app, thread, error) }
            runCatching { runPrefs(app).edit().putBoolean(RUN_CRASHED, true).commit() }
            if (previous != null) previous.uncaughtException(thread, error) else exitProcess(2)
        }
        beginRun(app)
    }

    // --- glcn: Android 10 and older keep no record of how the app ended --------------------------------------
    // Each run marks itself alive and leaves a heartbeat (what was on screen, whether the app was in view); a run
    // that ends without a crash on record and without closing finds that mark still there on the next start.

    /** glcn: what is on screen now ("HOME", "MORE"…), for the heartbeat; set by the app. */
    @Volatile var screen: () -> String = { "" }
    /** glcn: whether the app is in view; set by the activity. */
    @Volatile var foreground = false

    private fun beginRun(context: Context) {
        if (Build.VERSION.SDK_INT >= 30) return
        runCatching {
            val p = runPrefs(context)
            if (p.getBoolean(RUN_ALIVE, false) && !p.getBoolean(RUN_CRASHED, false)) {
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                val seen = p.getLong(RUN_BEAT, 0L)
                val inView = p.getBoolean(RUN_FOREGROUND, false)
                val entry = "[${stamp.format(java.util.Date(seen))}] ENDED WITHOUT CLOSING · " +
                    (if (inView) "foreground (in use: a freeze the system closed, or killed)" else "background (the system reclaims apps out of view: usually normal)") +
                    " · last seen on ${p.getString(RUN_SCREEN, null).orEmpty().ifBlank { "?" }} · heap ${p.getInt(RUN_HEAP, 0)} MB"
                val history = (listOf(entry) + p.getString(RUN_HISTORY, null).orEmpty().split(RUN_SEP).filter { it.isNotBlank() }).take(RUN_KEEP)
                p.edit().putString(RUN_HISTORY, history.joinToString(RUN_SEP)).apply()
            }
            p.edit().putBoolean(RUN_ALIVE, true).putBoolean(RUN_CRASHED, false).putLong(RUN_BEAT, System.currentTimeMillis()).apply()
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val tick = object : Runnable {
                override fun run() {
                    runCatching {
                        val rt = Runtime.getRuntime()
                        p.edit().putLong(RUN_BEAT, System.currentTimeMillis())
                            .putString(RUN_SCREEN, screen())
                            .putBoolean(RUN_FOREGROUND, foreground)
                            .putInt(RUN_HEAP, ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)).toInt())
                            .apply()
                    }
                    handler.postDelayed(this, RUN_BEAT_MS)
                }
            }
            handler.postDelayed(tick, RUN_BEAT_MS)
        }
    }

    private fun runPrefs(context: Context) = context.getSharedPreferences(RUN_PREFS, Context.MODE_PRIVATE)

    private fun runHistory(context: Context): String? = runCatching {
        runPrefs(context).getString(RUN_HISTORY, null)?.split(RUN_SEP)?.filter { it.isNotBlank() }?.joinToString("\n")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private const val RUN_PREFS = "glcn_run_marker"
    private const val RUN_ALIVE = "alive"
    private const val RUN_CRASHED = "crashed"
    private const val RUN_BEAT = "beat"
    private const val RUN_SCREEN = "screen"
    private const val RUN_FOREGROUND = "foreground"
    private const val RUN_HEAP = "heap"
    private const val RUN_HISTORY = "history"
    private val RUN_SEP = 30.toChar().toString()
    private const val RUN_KEEP = 6
    private const val RUN_BEAT_MS = 15_000L

    /** The recorded crash, or null when the app has never gone down on this device. */
    fun read(context: Context): String? =
        runCatching { file(context).takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() } }.getOrNull()

    private fun write(context: Context, thread: Thread, error: Throwable) {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        val text = buildString {
            appendLine("OwnTV ${CoreBuildInfo.versionName} (${CoreBuildInfo.versionCode})")
            appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Crashed $stamp on thread \"${thread.name}\"")
            appendLine()
            appendLine(android.util.Log.getStackTraceString(error))
            val live = runCatching { diagnostics?.invoke() }.getOrNull().orEmpty()
            if (live.isNotBlank()) {
                appendLine("--- live diagnostics leading up to the crash ---")
                appendLine(live)
            }
        }
        val f = file(context)
        f.parentFile?.mkdirs()
        f.writeText(text)
    }

    /**
     * glcn: why the app's last few processes ended, as Android itself recorded it (Android 11+): a crash, a
     * freeze the system closed ("ANR", with the threads' state at that moment), a native crash in a player
     * engine, or the system reclaiming memory. The recorder above only sees the first kind; a box where the
     * app "just closes" is usually one of the others, and that left no trace at all.
     */
    fun exitReasons(context: Context, max: Int = 6): String? {
        if (Build.VERSION.SDK_INT < 30) return runHistory(context)
        return exitReasons30(context, max)
    }

    @androidx.annotation.RequiresApi(30)
    private fun exitReasons30(context: Context, max: Int): String? = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, max)
        if (exits.isEmpty()) return null
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        buildString {
            var tracedSoFar = 0
            exits.forEach { e ->
                appendLine("[${stamp.format(java.util.Date(e.timestamp))}] ${reasonName(e.reason)}" +
                    " · ${if (e.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) "foreground" else "background"}" +
                    " · pss ${e.pss / 1024} MB · rss ${e.rss / 1024} MB")
                e.description?.takeIf { it.isNotBlank() }?.let { appendLine("  ${it.take(300)}") }
                // The threads at the moment of a freeze, or the native backtrace: only for the most recent ones.
                val traced = e.reason == android.app.ApplicationExitInfo.REASON_ANR || e.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE
                // glcn: the two most recent freezes or native crashes, wherever they sit: a freeze followed by two
                // "closed by user" lines (the person closing the app after it) used to lose its threads.
                if (traced && tracedSoFar++ < 2) runCatching {
                    e.traceInputStream?.bufferedReader()?.useLines { lines ->
                        val picked = if (e.reason == android.app.ApplicationExitInfo.REASON_ANR) anrDigest(lines.toList())
                            else lines.take(TRACE_LINES).toList()
                        picked.forEach { appendLine("    $it") }
                    }
                }
            }
        }.takeIf { it.isNotBlank() }
    }.getOrNull()

    @androidx.annotation.RequiresApi(30)
    private fun reasonName(reason: Int): String = when (reason) {
        android.app.ApplicationExitInfo.REASON_ANR -> "FROZEN (ANR)"
        android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE CRASH"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY (system)"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE RESOURCE USE"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "KILLED (signal)"
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXITED"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "CLOSED BY USER"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "STOPPED BY USER"
        android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION CHANGE"
        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY DIED"
        android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT FAILURE"
        android.app.ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "UNKNOWN ($reason)"
    }

    private const val TRACE_LINES = 120

    /**
     * glcn: what matters in a freeze's thread dump. The dump opens with hundreds of lines of runtime
     * statistics, so its first [TRACE_LINES] never reached the threads — the report showed GC histograms
     * and not the reason. Kept: the process header, the heap and GC totals, the whole "main" thread, and
     * the app's own threads that were running or blocked at that moment (each one capped).
     */
    internal fun anrDigest(lines: List<String>): List<String> {
        val out = ArrayList<String>()
        out += lines.take(6)
        lines.filter { l ->
            ANR_STAT_KEYS.any { l.trimStart().startsWith(it) }
        }.forEach { out += it }
        // Thread blocks start with `"name" ...` and end at a blank line.
        val blocks = ArrayList<List<String>>()
        var cur: ArrayList<String>? = null
        for (l in lines) {
            if (l.startsWith("\"")) { cur?.let { blocks += it }; cur = arrayListOf(l) }
            else if (l.isBlank()) { cur?.let { blocks += it }; cur = null }
            else cur?.add(l)
        }
        cur?.let { blocks += it }
        blocks.firstOrNull { it.first().startsWith("\"main\"") }?.let { out += ""; out += it.take(80) }
        blocks.filter { b ->
            !b.first().startsWith("\"main\"") &&
                (b.any { it.contains("state=R") || it.contains("Blocked") || it.contains("waiting to lock") }) &&
                b.any { it.contains("tv.own.owntv") }
        }.take(4).forEach { out += ""; out += it.take(30) }
        return out
    }

    private val ANR_STAT_KEYS = listOf("Heap:", "Total time spent in GC", "Total bytes allocated", "Free memory until OOME", "Peak regions allocated")

    private fun file(context: Context): File =
        File(File(context.filesDir, "diagnostics"), FILE_NAME)
}
