package com.armplay

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * The race board: every race ArmPlay sees finish in its own emulator (GameWatch.finished), kept on this phone as one line of text each
 * in races.jsonl (a few dozen bytes a race: years of racing stay well under a megabyte). Written by the game's process when a race
 * ends; read by the launcher for the Race board and by the game for "New best".
 */
object Races {
    const val DONE = "com.armplay.RACE_DONE"          // the game's process: a race finished (extras sys, name, course, ms)

    /** in the launcher's process: a finished race's time goes to the open "fastest time" challenges on that game whose note names the
     *  course (a challenge's note is where the course is written: "Rainbow Road"), as if you'd posted it yourself */
    private var listening = false
    fun listen(ctx: Context, done: (String) -> Unit) {
        if (listening) return
        listening = true
        try { ctx.applicationContext.registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val sys = i.getStringExtra("sys") ?: return; val name = i.getStringExtra("name") ?: return
                val course = i.getStringExtra("course") ?: return; val ms = i.getLongExtra("ms", 0L); if (ms <= 0) return
                val key = sys + ":" + PalPass.norm(name); val cn = PalPass.norm(course)
                for (ch in Challenges.all().filter { it.key == key && it.open && it.kind == Challenges.TIME && cn.isNotEmpty() && PalPass.norm(it.note).contains(cn) }) {
                    val prev = if (ch.bestBy == PalPass.myId) null else ch.bestByN
                    if (Challenges.better(ch.kind, ms, ch.best)) { val beat = Challenges.post(ch, ms); if (beat) done("You beat ${prev ?: "the challenge"} on $course: ${fmt(ms)}") }
                }
            }
        }, android.content.IntentFilter(DONE), Context.RECEIVER_NOT_EXPORTED) } catch (_: Exception) { }
    }
    class Entry(val game: String, val gameName: String, val course: String, val place: Int?, val timeMs: Long?, val mode: String?,
                val party: Boolean, val at: Long, val laps: List<Long>? = null)

    /** Settings > Record races (on unless you turn it off) */
    var on: Boolean
        get() = Prefs.p.getBoolean("raceLog", true)
        set(v) { Prefs.p.edit().putBoolean("raceLog", v).apply() }
    /** Settings > Clear race history (after two confirmations) */
    @Synchronized fun clear(ctx: Context) { try { file(ctx).delete() } catch (_: Exception) { } }
    fun size(ctx: Context): Long = try { file(ctx).length() } catch (_: Exception) { 0L }

    private fun file(ctx: Context) = File(ctx.filesDir, "races.jsonl")

    /** the same race twice (same game, course and time to the hundredth: two real races never match that closely). A race read again
     *  after the game was resumed past its finish line, say: kept once */
    private fun same(a: Entry, b: Entry) = a.timeMs != null && a.timeMs == b.timeMs && a.game == b.game && a.course == b.course
    @Synchronized fun add(ctx: Context, e: Entry) = try {
        if (all(ctx).any { same(it, e) }) Unit else {
        val o = JSONObject().put("g", e.game).put("n", e.gameName).put("c", e.course).put("t", e.at).put("y", e.party)
        e.place?.let { o.put("p", it) }; e.timeMs?.let { o.put("ms", it) }; e.mode?.let { o.put("m", it) }
        e.laps?.let { l -> o.put("l", org.json.JSONArray(l)) }
        file(ctx).appendText(o.toString() + "\n") }
    } catch (_: Exception) { }

    @Synchronized fun all(ctx: Context): List<Entry> = try {
        val f = file(ctx)
        if (!f.exists()) emptyList() else f.readLines().mapNotNull { l ->
            try {
                val o = JSONObject(l)
                Entry(o.getString("g"), o.optString("n"), o.getString("c"), if (o.has("p")) o.getInt("p") else null,
                    if (o.has("ms")) o.getLong("ms") else null, o.optString("m").ifEmpty { null }, o.optBoolean("y"), o.optLong("t"),
                    o.optJSONArray("l")?.let { a -> (0 until a.length()).map { a.getLong(it) } })
            } catch (_: Exception) { null }
        }.let { l -> val kept = ArrayList<Entry>(); for (e in l) if (kept.none { same(it, e) }) kept.add(e); kept }          // (doubles already saved: shown once, file untouched)
    } catch (_: Exception) { emptyList() }

    /** which games have races on the board (read again only when the file changes: cheap enough to ask while drawing) */
    private var keysAt = -1L; private var keysCache: Set<String> = emptySet()
    @Synchronized fun keys(ctx: Context): Set<String> {
        val f = file(ctx); val m = if (f.exists()) f.lastModified() else 0L
        if (m != keysAt) { keysAt = m; keysCache = all(ctx).map { it.game }.toSet() }
        return keysCache
    }
    fun forGame(ctx: Context, gameId: String) = all(ctx).filter { it.game == gameId }
    /** the best time on each course of this game (fastest first within the course list's own order of first racing) */
    fun bests(list: List<Entry>): List<Pair<String, Entry>> {
        val m = LinkedHashMap<String, Entry>()
        for (e in list) { val t = e.timeMs ?: continue; val b = m[e.course]; if (b == null || t < (b.timeMs ?: Long.MAX_VALUE)) m[e.course] = e }
        return m.toList()
    }
    fun best(ctx: Context, gameId: String, course: String): Long? = forGame(ctx, gameId).filter { it.course == course }.mapNotNull { it.timeMs }.minOrNull()

    /** 1:52.31 */
    fun fmt(ms: Long): String { val cs = ms / 10; return "%d:%02d.%02d".format(cs / 6000, (cs / 100) % 60, cs % 100) }
    fun place(p: Int): String = "$p" + when { p % 100 in 11..13 -> "th"; p % 10 == 1 -> "st"; p % 10 == 2 -> "nd"; p % 10 == 3 -> "rd"; else -> "th" }
}
