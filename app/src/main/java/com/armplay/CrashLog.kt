package com.armplay

import android.content.Context
import java.io.File
import java.util.Date

/** keeps the last crash (what went wrong and where) on the phone, so Settings > Phone > Last crash can show it. Nothing leaves the phone. */
object CrashLog {
    @Volatile private var installed = false
    /** the whole chain of causes, and the lines of ArmPlay's own code the deepest one went through */
    fun summary(e: Throwable): String {
        val sb = StringBuilder()
        var c: Throwable? = e; var last = e; var n = 0
        while (c != null && n < 8) { sb.append(if (n == 0) "" else "Caused by: ").append(c.javaClass.name).append(": ").append(c.message ?: "").append('\n'); last = c; c = c.cause; n++ }
        sb.append("Where:\n")
        var k = 0
        for (f in last.stackTrace) { if (f.className.startsWith("com.armplay") && k < 10) { sb.append("  ").append(f.className.substringAfterLast('.')).append('.').append(f.methodName).append(':').append(f.lineNumber).append('\n'); k++ } }
        if (k == 0) for (f in last.stackTrace.take(6)) sb.append("  ").append(f.className.substringAfterLast('.')).append('.').append(f.methodName).append(':').append(f.lineNumber).append('\n')
        return sb.toString()
    }
    fun record(ctx: Context, e: Throwable, thread: String = "main") {
        try { File(ctx.applicationContext.filesDir, "crash.txt").writeText("${Date()}  (thread $thread)\n" + summary(e).take(4000)) } catch (_: Throwable) {}
    }
    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val app = ctx.applicationContext
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> record(app, e, t.name); old?.uncaughtException(t, e) }
    }
    /** a short running log of what the party did (joined, left, why it ended), for Settings > Party > Party log */
    @Synchronized fun note(ctx: Context, s: String) {
        try {
            val f = File(ctx.applicationContext.filesDir, "party.log")
            val old = if (f.exists()) f.readLines().takeLast(150) else emptyList()
            f.writeText((old + "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(Date())} $s").joinToString("\n"))
        } catch (_: Throwable) {}
    }
    fun notes(ctx: Context): List<String> = try { File(ctx.filesDir, "party.log").takeIf { it.exists() }?.readLines()?.reversed() ?: emptyList() } catch (_: Exception) { emptyList() }
    fun clearNotes(ctx: Context) { try { File(ctx.filesDir, "party.log").delete() } catch (_: Exception) {} }
    fun last(ctx: Context): String? = try { File(ctx.filesDir, "crash.txt").takeIf { it.exists() }?.readText() } catch (_: Exception) { null }
    fun clear(ctx: Context) { try { File(ctx.filesDir, "crash.txt").delete() } catch (_: Exception) {} }
}
