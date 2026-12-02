package com.armplay

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process

/**
 * Play time from Android's own screen-time records ("Usage access", switched on once in Settings > Library).
 * Android games: their whole play time and when you last played them, even when you didn't start them from ArmPlay.
 * Emulators: exactly how long the emulator was on screen during a session (the game's time, not time spent elsewhere).
 */
object Usage {
    /** really allowed: some phones (Xiaomi) report "allowed" when it isn't, so it's also checked by asking for the records */
    @Volatile private var known = false; @Volatile private var knownAt = 0L
    fun allowed(ctx: Context): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - knownAt < 4000 && knownAt > 0) return known          // asked every frame by Settings: checked at most every few seconds
        known = check(ctx); knownAt = now; return known
    }
    private fun check(ctx: Context): Boolean = try {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        val granted = mode == AppOpsManager.MODE_ALLOWED ||
            (mode == AppOpsManager.MODE_DEFAULT && ctx.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        granted && run {
            val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            um.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 3 * 86_400_000L, now).isNotEmpty()   // empty = not really allowed
        }
    } catch (_: Exception) { false }

    /** how long pkg was on screen between from and to, in ms (-1 if ArmPlay isn't allowed to see it) */
    fun foreground(ctx: Context, pkg: String, from: Long, to: Long): Long {
        if (!allowed(ctx)) return -1
        return try {
            val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val ev = um.queryEvents(from, to); val e = UsageEvents.Event()
            var start = -1L; var total = 0L
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                if (e.packageName != pkg) continue
                when (e.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> if (start < 0) start = e.timeStamp
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> if (start >= 0) { total += e.timeStamp - start; start = -1 }
                }
            }
            if (start >= 0) total += to - start
            total
        } catch (_: Exception) { -1 }
    }

    /** is pkg still open (on screen, or behind something) since `since`? null when ArmPlay can't tell */
    fun stillOpen(ctx: Context, pkg: String, since: Long): Boolean? {
        if (!allowed(ctx)) return null
        return try {
            val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val ev = um.queryEvents(since, System.currentTimeMillis()); val e = UsageEvents.Event()
            var open: Boolean? = null
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                if (e.packageName != pkg) continue
                when (e.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> open = true
                    UsageEvents.Event.ACTIVITY_STOPPED -> open = false
                }
            }
            open
        } catch (_: Exception) { null }
    }

    /** Android games: play time and last played from the phone's records (only ever raises what ArmPlay already counted) */
    fun applyToApps(ctx: Context, games: List<Game>) {
        if (!allowed(ctx)) return
        try {
            val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val stats = um.queryAndAggregateUsageStats(now - 2L * 365 * 86_400_000L, now)
            for (g in games) {
                if (g.system != "android") continue
                val s = stats[g.pkg ?: continue] ?: continue
                if (s.totalTimeInForeground <= 0) continue
                val mins = (s.totalTimeInForeground / 60_000).toInt()
                var changed = false
                if (mins > g.minutes) { g.minutes = mins; changed = true }
                if (s.lastTimeUsed > g.lastPlayed) { g.lastPlayed = s.lastTimeUsed; changed = true }
                if (changed) Prefs.saveStats(g)
            }
        } catch (_: Exception) {}
    }
}
