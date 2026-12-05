package com.armplay

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Friendly challenges on a game: "beat my 1:52.330 in Mario Kart's time trial". Someone sets one with their result, the other posts
 * theirs whenever they get round to it, and it's settled the first time it's beaten. They travel between phones in a party (the host
 * passes everyone's along) and inside shared PalPass shelves, so they work even when you only see each other now and then.
 * Kept on this phone in Prefs ("chals").
 */
object Challenges {
    const val SCORE = 0; const val TIME = 1; const val ACH = 2          // higher wins, lower wins, higher wins
    const val MAX = 80
    val KINDS = arrayOf("High score", "Fastest time", "Most achievements")

    class Ch(val id: String, val sys: String, val game: String, val kind: Int, val note: String,
             val from: String, val fromN: String, val to: String, val toN: String,
             var best: Long, var bestBy: String, var bestByN: String, var beatAt: Long, var v: Int, val made: Long) {
        val key get() = sys + ":" + PalPass.norm(game)
        val open get() = beatAt == 0L
        fun json(): JSONObject = JSONObject().put("i", id).put("s", sys).put("g", game).put("k", kind).put("o", note).put("f", from).put("fn", fromN)
            .put("t", to).put("tn", toN).put("b", best).put("bb", bestBy).put("bn", bestByN).put("w", beatAt).put("v", v).put("m", made)
        /** "Sam: 1:52.330 (fastest time)" */
        fun line(): String = "${if (bestBy == PalPass.myId) "You" else bestByN}: ${fmt(kind, best)}"
    }

    private val p get() = Prefs.p
    @Volatile private var cache: MutableList<Ch>? = null
    @Volatile var ver = 0; private set
    @Volatile var onChange: (() -> Unit)? = null
    /** changes whenever any challenge does (loads them first) */
    fun version(): Int { all(); return ver }

    private fun read(o: JSONObject): Ch? {
        val id = o.optString("i"); if (!Regex("[0-9a-f]{12}").matches(id)) return null
        val kind = o.optInt("k", -1); if (kind !in 0..2) return null
        val sys = PalPass.clean(o.optString("s"), 16); if (Systems.byId(sys) == null) return null
        val game = PalPass.clean(o.optString("g"), 60); if (game.isEmpty() || !PalPass.ok(game)) return null
        fun nm(k: String) = PalPass.clean(o.optString(k), 20).takeIf { PalPass.ok(it) } ?: "Player"
        fun pid(k: String) = o.optString(k).takeIf { Regex("[0-9a-f]{16}").matches(it) } ?: ""
        val from = pid("f"); if (from.isEmpty()) return null
        val note = PalPass.clean(o.optString("o"), 60).takeIf { PalPass.ok(it) } ?: ""
        val best = o.optLong("b").coerceIn(0L, 999_999_999_999L)
        return Ch(id, sys, game, kind, note, from, nm("fn"), pid("t"), if (pid("t").isEmpty()) "" else nm("tn"), best, pid("bb").ifEmpty { from }, nm("bn"),
            o.optLong("w").coerceAtLeast(0L), o.optInt("v").coerceIn(0, 1_000_000), o.optLong("m"))
    }
    fun all(): List<Ch> = (cache ?: try {
        val a = JSONArray(p.getString("chals", "[]")); (0 until a.length()).mapNotNull { read(a.getJSONObject(it)) }.toMutableList()
    } catch (_: Exception) { mutableListOf() }).also { cache = it; if (ver == 0) ver = it.sumOf { c -> c.id.hashCode() * 31 + c.v } }
    private fun save(l: List<Ch>) {
        // keep every open one, and the most recent settled ones up to MAX
        val keep = (l.filter { it.open } + l.filter { !it.open }.sortedByDescending { it.beatAt }).take(MAX)
        cache = keep.toMutableList(); ver = keep.sumOf { it.id.hashCode() * 31 + it.v }
        p.edit().putString("chals", JSONArray(keep.map { it.json() }).toString()).apply()
        onChange?.invoke()
    }
    fun keyOf(g: Game) = g.system + ":" + PalPass.norm(g.name)
    fun forGame(g: Game): List<Ch> { val k = keyOf(g); return all().filter { it.key == k }.sortedWith(compareByDescending<Ch> { it.open }.thenByDescending { it.made }) }
    /** open challenges waiting on me (someone else holds them) */
    fun waiting(): List<Ch> = all().filter { it.open && it.bestBy != PalPass.myId && (it.to.isEmpty() || it.to == PalPass.myId) }

    fun better(kind: Int, a: Long, b: Long) = if (kind == TIME) a < b else a > b

    fun create(g: Game, kind: Int, value: Long, note: String, to: String, toN: String): Ch {
        val id = ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val me = PalPass.name.ifEmpty { "Player" }
        val c = Ch(id, g.system, PalPass.clean(g.name, 60), kind, PalPass.clean(note, 60), PalPass.myId, me, to, toN, value, PalPass.myId, me, 0L, 1, System.currentTimeMillis())
        save(all() + c); return c
    }
    /** my result on a challenge: true if it beat the holder (and so settles it) */
    fun post(c: Ch, value: Long): Boolean {
        val l = all().toMutableList(); val cur = l.firstOrNull { it.id == c.id } ?: c.also { l.add(it) }
        if (!cur.open || !better(cur.kind, value, cur.best)) return false
        val wasMine = cur.bestBy == PalPass.myId
        cur.best = value; cur.bestBy = PalPass.myId; cur.bestByN = PalPass.name.ifEmpty { "Player" }; cur.v += 1
        if (!wasMine) cur.beatAt = System.currentTimeMillis()          // someone else's record beaten: settled
        save(l); return !wasMine
    }
    /** take on a challenge seen on someone's shelf (kept here so my result can go back to them) */
    fun adopt(c: Ch) { if (all().none { it.id == c.id }) save(all() + c) }
    fun remove(id: String) = save(all().filter { it.id != id })

    /** challenges from another phone. trusted (a party): taken as they are. A shelf: only ones between its owner and me */
    fun merge(arr: JSONArray?, owner: String? = null) {
        if (arr == null) return
        val l = all().toMutableList(); var changed = false
        for (i in 0 until minOf(arr.length(), 120)) {
            val c = try { read(arr.getJSONObject(i)) } catch (_: Exception) { null } ?: continue
            val cur = l.firstOrNull { it.id == c.id }
            if (owner != null) {
                val newToMe = cur == null && c.from == owner && c.to == PalPass.myId
                val theirResult = cur != null && c.bestBy == owner
                if (!newToMe && !theirResult) continue
            }
            if (cur == null) { l.add(c); changed = true }
            else if (c.v > cur.v || (c.v == cur.v && better(c.kind, c.best, cur.best))) { l[l.indexOf(cur)] = c; changed = true }
        }
        if (changed) save(l)
    }
    fun toJson(f: (Ch) -> Boolean = { true }) = JSONArray(all().filter(f).map { it.json() })
    /** what goes in my shared shelf: the ones I set, and the ones where I posted the best result */
    fun forShelf() = toJson { it.from == PalPass.myId || it.bestBy == PalPass.myId }
    fun parseList(arr: JSONArray?): List<Ch> = if (arr == null) emptyList() else (0 until minOf(arr.length(), 120)).mapNotNull { try { read(arr.getJSONObject(it)) } catch (_: Exception) { null } }

    fun fmt(kind: Int, v: Long): String = when (kind) {
        TIME -> { val m = v / 60_000; val s = (v / 1000) % 60; val ms = v % 1000; if (m > 0) "%d:%02d.%03d".format(m, s, ms) else "%d.%03d s".format(s, ms) }
        ACH -> "$v achievement${if (v == 1L) "" else "s"}"
        else -> "%,d".format(v)
    }
    /** "1:52.33", "52.3", "1:02:03.5" for times; digits (commas allowed) for the rest */
    fun parse(kind: Int, t: String): Long? {
        val s = t.trim().replace(",", "").replace(" ", "")
        if (kind != TIME) return s.toLongOrNull()?.takeIf { it >= 0 }
        val parts = s.split(':'); if (parts.isEmpty() || parts.size > 3) return null
        val sec = parts.last().toDoubleOrNull() ?: return null
        var ms = (sec * 1000).toLong(); var mul = 60_000L
        for (x in parts.dropLast(1).reversed()) { ms += (x.toLongOrNull() ?: return null) * mul; mul *= 60 }
        return ms.takeIf { it > 0 }
    }
}
