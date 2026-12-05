package com.armplay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Game stats (the Stats page of a game ArmPlay can read): kept while you play in ArmPlay's own emulator, from what GameWatch reads every
 * 2 seconds. Per game, one small file (filesDir/stats/<key>.json, a few KB):
 *  - time played, in total and in each place (level, world, course, board, mini-game: whatever the game's line names);
 *  - deaths: a life lost (the lives counter going down by exactly one while playing), and where;
 *  - counters that grow (stars, exits found, Jiggies, golden bananas, level, best score): the highest seen, and when each went up;
 *  - sessions, first and last played.
 * Kept under Settings > Games > Game records (off: nothing is saved). The game's process writes it; the launcher only reads it.
 */
object GameStats {
    /** what GameWatch reads, in the shape stats need (set by describe() where the game has these) */
    class Stat(val place: String?, val lives: Int? = null, val counts: Map<String, Int> = emptyMap(), val file: String? = null)

    /** the lines on the game's Discord status that mean "not playing" (menus, title, credits): no time counted there */
    private val idle = listOf("menu", "title screen", "credits", "ending", "story scene", "choosing", "how to play", "game over")
    fun playing(place: String?) = place != null && idle.none { place.lowercase().contains(it) }

    private fun file(ctx: Context, key: String) = File(File(ctx.filesDir, "stats").apply { mkdirs() }, key.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".json")
    fun load(ctx: Context, key: String): JSONObject = try { JSONObject(file(ctx, key).readText()) } catch (_: Exception) { JSONObject() }
    fun has(ctx: Context, key: String) = file(ctx, key).exists()
    fun clearAll(ctx: Context) { File(ctx.filesDir, "stats").listFiles()?.forEach { it.delete() } }
    fun size(ctx: Context): Long = File(ctx.filesDir, "stats").listFiles()?.sumOf { it.length() } ?: 0L

    // ---------- recording (the game's process) ----------
    /** [progress] false: a Link guest. It's the host's save, so no progress is kept here (time and lives lost still are) */
    /** "World 1-2" -> 12, "World C-4" -> 124, "World 3" -> 30: the order of levels, for telling a clear (going on) from going back. null: not a level */
    fun order(place: String?): Int? {
        if (place == null || place.contains("map")) return null
        val m = Regex("""World ([0-9A-D])(?:-(\d))?""").find(place) ?: return null
        val w = m.groupValues[1]; val wi = w.toIntOrNull() ?: (10 + (w[0] - 'A'))
        return wi * 10 + (m.groupValues[2].toIntOrNull() ?: 0)
    }
    fun worldOf(place: String) = Regex("""World ([0-9A-D])""").find(place)?.groupValues?.get(1)
    /** "0:41.3" */
    fun secs(t: Double): String { val ds = Math.round(t * 10); return "%d:%02d.%d".format(ds / 600, (ds / 10) % 60, ds % 10) }

    class Recorder(private val ctx: Context, private val key: String, name: String, private val progress: Boolean = true, private val say: (String) -> Unit = {}) {
        // levels (games whose place is "World 1-2"): the attempt in the level you're in, the level you just left, the run from 1-1
        private var inLevel: String? = null; private var attempt = 0.0
        private var leftLevel: String? = null; private var leftSecs = 0.0
        private var run = -1.0; private var runWorlds = HashSet<String>(); private var streak = 0
        // Super Mario 64: how long since you came into this course (a star's time)
        private var course: String? = null; private var courseSecs = 0.0; private var lastStars: Int? = null
        private val o = load(ctx, key)
        private var lastAt = 0L; private var lastLives: Int? = null; private var lastPlace: String? = null
        private var looks = 0; private var dirty = false; private var savedAt = 0L
        init {
            o.put("name", name)
            o.put("sessions", o.optInt("sessions") + 1)
            val now = System.currentTimeMillis()
            if (!o.has("first")) o.put("first", now)
            o.put("last", now); dirty = true
        }
        private fun obj(k: String) = o.optJSONObject(k) ?: JSONObject().also { o.put(k, it) }
        private fun add(k: String, name: String, by: Double) { val m = obj(k); m.put(name, m.optDouble(name, 0.0) + by) }

        /** one look at the game (every 2 s): [details] is its Discord line, [stat] what the game's reader found (or null) */
        fun look(details: String?, stat: Stat?, state: String? = null) {
            if (!Races.on) return
            timeline(details, state, stat)
            val now = System.currentTimeMillis()
            val place = stat?.place ?: details
            val play = playing(place)
            var dt = 0.0
            if (play && lastAt != 0L) {
                dt = ((now - lastAt) / 1000.0).coerceIn(0.0, 3.0)          // (a pause or the menu in between: not counted)
                o.put("secs", o.optDouble("secs", 0.0) + dt); add("places", place!!, dt); dirty = true
            }
            lastAt = now
            looks++
            if (play) { attempt += dt; if (run >= 0) run += dt; courseSecs += dt }
            if (play) levelLook(place, now)
            if (play && looks > 1) starLook(place, details, stat, now)
            // a life lost: the counter down by exactly one (not the first look: a resumed game; not a game over's reset)
            val lv = stat?.lives
            if (lv != null) {
                val was = lastLives
                if (was != null && looks > 1 && lv == was - 1 && play) {
                    o.put("deaths", o.optInt("deaths") + 1); add("deathsAt", lastPlace ?: place ?: "Somewhere", 1.0)
                    o.put("lastDeath", now); dirty = true
                    attempt = 0.0; leftLevel = null; streak = 0; courseSecs = 0.0          // (back to the start of the level: a new attempt)
                }
                lastLives = lv
            }
            // counters: the highest seen, and when it went up
            // (per save file where the game says which is loaded: "files" > "File A" > counters; otherwise one set for the game)
            if (progress) stat?.counts?.forEach { (name, v) ->
                val c = stat?.file?.let { f -> val fs = obj("files"); fs.optJSONObject(f) ?: JSONObject().also { fs.put(f, it) } } ?: obj("counts")
                val e = c.optJSONObject(name) ?: JSONObject().also { c.put(name, it) }
                // "now" is what the save being played has; "best" the most ever; "hist" this run's climb. A big drop (70 stars to 0: a
                // new file, or an older save loaded) starts a new run instead of a crash in the graph. Scores just keep the best
                if (!e.has("now") || e.optInt("now") != v) { e.put("now", v); dirty = true }
                if (!e.has("best") || v > e.optInt("best")) { e.put("best", v); dirty = true }
                if (!name.lowercase().contains("score")) {
                    val h = e.optJSONArray("hist") ?: JSONArray().also { e.put("hist", it) }
                    val last = if (h.length() > 0) h.optJSONArray(h.length() - 1)?.optInt(1) ?: 0 else null
                    when {
                        last == null || v > last -> { h.put(JSONArray().put(now).put(v)); while (h.length() > 300) h.remove(0); dirty = true }
                        v < last && last - v >= 3 && v <= last / 2 -> {          // a new run: the old climb is kept (the last 5)
                            val runs = e.optJSONArray("runs") ?: JSONArray().also { e.put("runs", it) }
                            runs.put(JSONObject().put("from", h.optJSONArray(0)?.optLong(0) ?: now).put("to", now).put("peak", last))
                            while (runs.length() > 5) runs.remove(0)
                            e.put("hist", JSONArray().put(JSONArray().put(now).put(v))); dirty = true
                        }
                    }
                }
            }
            if (play && place != null) lastPlace = place
            if (dirty && now - savedAt > 20_000) save()
        }
        /** levels: entering one, leaving one, and a clear when the next one you enter comes after it */
        private fun levelLook(place: String?, now: Long) {
            val ord = order(place)
            if (place == inLevel) return
            // leaving the level you were in (to the map, or straight into another)
            inLevel?.let { l -> leftLevel = l; leftSecs = attempt }
            if (ord == null) { inLevel = null; return }
            val prev = leftLevel; val prevOrd = order(prev)
            if (prev != null && prevOrd != null && ord > prevOrd && leftSecs > 3.0) cleared(prev, leftSecs, now)
            inLevel = place; attempt = 0.0; leftLevel = null
            // the run from the first level: splits the first time each world is reached in it
            if (ord <= 11) { run = 0.0; runWorlds.clear(); runWorlds.add(worldOf(place!!) ?: "1") }
            else if (run >= 0) worldOf(place!!)?.let { w -> if (runWorlds.add(w)) {
                val sp = obj("splits"); val k = "World $w"; val was = sp.optDouble(k, -1.0)
                if (was < 0 || run < was) { sp.put(k, run); if (was >= 0) say("Best run to World $w: ${secs(run)}, ${"%.1f".format(was - run)} s faster") }
                dirty = true } }
            if (ord > o.optInt("furthestOrder", 0)) { o.put("furthestOrder", ord); o.put("furthest", place); dirty = true }
        }
        private fun cleared(level: String, t: Double, now: Long) {
            val lv = obj("levels"); val e = lv.optJSONObject(level) ?: JSONObject().also { lv.put(level, it) }
            val best = e.optDouble("best", -1.0)
            e.put("clears", e.optInt("clears") + 1)
            val ts = e.optJSONArray("times") ?: JSONArray().also { e.put("times", it) }
            ts.put(JSONArray().put(now).put(Math.round(t * 10) / 10.0)); while (ts.length() > 60) ts.remove(0)
            if (best < 0) { e.put("best", t); say("First clear of $level: ${secs(t)}") }
            else if (t < best) { e.put("best", t); say("New best on $level: ${secs(t)}, ${"%.1f".format(best - t)} s faster") }
            streak++; if (streak >= 5 && streak % 5 == 0) say("$streak levels in a row without losing a life")
            dirty = true
        }
        /** Super Mario 64: a new star while in a course is that star's time (from coming into the course, or the last life lost) */
        private fun starLook(place: String?, details: String?, stat: Stat?, now: Long) {
            val stars = stat?.counts?.get("Stars") ?: return
            if (place != course) { course = place; courseSecs = 0.0 }
            val was = lastStars; lastStars = stars
            if (was == null || stars != was + 1 || details == null || !details.contains(" \u00B7 ")) return
            val name = details.substringAfter(" \u00B7 ")
            val st = obj("starTimes"); val e = st.optJSONObject(name) ?: JSONObject().also { st.put(name, it) }
            val best = e.optDouble("best", -1.0); e.put("course", place); e.put("count", e.optInt("count") + 1)
            if (best < 0 || courseSecs < best) { e.put("best", courseSecs); say(if (best < 0) "$name: ${secs(courseSecs)}" else "New best on $name: ${secs(courseSecs)}, ${"%.1f".format(best - courseSecs)} s faster") }
            courseSecs = 0.0; dirty = true
        }
        // ---------- the timeline: everything the game's reader saw, kept raw for stats ArmPlay doesn't show yet ----------
        // One line each time something changes (not every look): when, the Discord lines (where you are, form, lives, coins, score...),
        // and the numbers behind them. Written with each save (every 20 s and on leaving); kept to about the last 300 KB per game
        private val tl = StringBuilder(); private var tlLast = ""
        private fun timeline(details: String?, state: String?, stat: Stat?) {
            val sig = "$details|$state|${stat?.place}|${stat?.lives}|${stat?.counts}|${stat?.file}"
            if (sig == tlLast) return
            tlLast = sig
            val j = JSONObject().put("t", System.currentTimeMillis())
            details?.let { j.put("d", it) }; state?.let { j.put("s", it) }
            stat?.place?.let { j.put("p", it) }; stat?.lives?.let { j.put("l", it) }; stat?.file?.let { j.put("f", it) }
            if (!stat?.counts.isNullOrEmpty()) j.put("c", JSONObject(stat!!.counts as Map<*, *>))
            if (tl.isEmpty() && looks == 0) tl.append(JSONObject().put("t", System.currentTimeMillis()).put("ev", "start").put("guest", !progress)).append('\n')
            tl.append(j).append('\n'); dirty = true
        }
        private fun flushTimeline() {
            if (tl.isEmpty()) return
            try {
                val f = File(File(ctx.filesDir, "stats").apply { mkdirs() }, file(ctx, key).name.removeSuffix(".json") + ".log.jsonl")
                f.appendText(tl.toString()); tl.setLength(0)
                if (f.length() > 400_000) { val keep = f.readText().let { it.substring(it.indexOf('\n', it.length - 300_000) + 1) }; f.writeText(keep) }
            } catch (_: Exception) { }
        }
        fun save() {
            flushTimeline()
            if (!dirty) return
            o.put("last", System.currentTimeMillis())
            try { val f = file(ctx, key); val t = File(f.path + ".tmp"); t.writeText(o.toString()); t.renameTo(f) } catch (_: Exception) { }
            dirty = false; savedAt = System.currentTimeMillis()
        }
    }

    /** "1 h 20 min", "12 min", "40 s" */
    fun dur(secs: Double): String {
        val s = secs.toLong()
        return when { s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min"; s >= 60 -> "${s / 60} min"; else -> "$s s" }
    }
}
