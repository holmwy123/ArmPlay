package com.armplay

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * RetroAchievements (retroachievements.org): achievements for retro games, earned in the emulators themselves
 * (RetroArch, DuckStation, PPSSPP, Dolphin, melonDS... each signed in to RetroAchievements). ArmPlay only shows
 * your progress, using your RetroAchievements username and Web API key (Settings > Achievements).
 *
 * Which RetroAchievements game a ROM is: cartridge games (NES, SNES, N64, Game Boy, GBA) are matched exactly by
 * the file's fingerprint (MD5, the same way RetroAchievements identifies them); everything else by name.
 */
object Retro {
    class Ach(val title: String, val desc: String, val points: Int, val badge: String,
              val unlocked: Boolean, val hardcore: Boolean, val date: String, val order: Int)
    class Progress(val raId: Int, val title: String, val total: Int, val got: Int,
                   val points: Int, val gotPoints: Int, val list: List<Ach>, val at: Long)

    /** ArmPlay console -> RetroAchievements console id */
    val CONSOLES = mapOf(
        "nes" to 7, "snes" to 3, "n64" to 2, "gb" to 4, "gbc" to 6, "gba" to 5, "ds" to 18,
        "psx" to 12, "ps2" to 21, "psp" to 41, "gc" to 16, "wii" to 19, "3ds" to 62)

    private lateinit var dir: File
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "retro").apply { priority = Thread.MIN_PRIORITY } }
    private val iconPool = Executors.newFixedThreadPool(2) { r -> Thread(r, "retro-icons").apply { priority = Thread.MIN_PRIORITY } }
    var onChange: (() -> Unit)? = null

    fun init(ctx: Context) { dir = File(ctx.filesDir, "ra").apply { mkdirs() } }
    fun ready() = Prefs.raUser.isNotEmpty() && Prefs.raKey.isNotEmpty()
    fun supports(g: Game) = CONSOLES.containsKey(g.system) && g.path != null

    // ---------------------------------------------------------------- progress (main thread side)
    private val progress = HashMap<String, Progress>()
    private val busy = HashSet<String>()
    private val none = HashSet<String>()          // no RetroAchievements game matches this one

    /** what's known (or null), and starts (re)loading it when missing or older than maxAgeMs */
    fun progress(g: Game, maxAgeMs: Long = 120_000): Progress? {
        if (!ready() || !supports(g)) return null
        val p = progress[g.id]
        if ((p == null || System.currentTimeMillis() - p.at > maxAgeMs) && g.id !in none && busy.add(g.id)) {
            pool.execute {
                val r = try { load(g) } catch (_: Exception) { Result(null, false) }
                main.post {
                    busy.remove(g.id)
                    if (r.p != null) progress[g.id] = r.p else if (r.noMatch) none.add(g.id)
                    onChange?.invoke()
                }
            }
        }
        return p
    }
    fun noMatch(g: Game) = g.id in none
    /** loads the game's progress fresh, then done(progress or null) on the main thread */
    fun refresh(g: Game, done: (Progress?) -> Unit) {
        if (!ready() || !supports(g)) { done(null); return }
        pool.execute {
            val r = try { load(g) } catch (_: Exception) { Result(null, false) }
            main.post { if (r.p != null) progress[g.id] = r.p else if (r.noMatch) none.add(g.id); done(r.p); onChange?.invoke() }
        }
    }
    fun loading(g: Game) = g.id in busy

    /** new account: forget everything worked out for the old one */
    fun forget() {
        progress.clear(); none.clear()
        val e = Prefs.p.edit(); Prefs.p.all.keys.filter { it.startsWith("ra:") }.forEach { e.remove(it) }; e.apply()
    }

    /** checks the username + key; done(name or null, message) on the main thread */
    fun check(done: (String?, String) -> Unit) {
        pool.execute {
            val b = get("https://retroachievements.org/API/API_GetUserProfile.php?u=${enc(Prefs.raUser)}&y=${enc(Prefs.raKey)}")
            val o = try { b?.let { JSONObject(String(it)) } } catch (_: Exception) { null }
            val name = o?.optString("User", "")?.takeIf { it.isNotEmpty() }
            val pts = o?.optInt("TotalPoints", -1) ?: -1
            main.post {
                if (name != null) done(name, if (pts >= 0) "Signed in as $name • $pts points" else "Signed in as $name")
                else done(null, if (b == null) "Couldn’t reach RetroAchievements, or the key is wrong" else "RetroAchievements didn’t accept that username and key")
            }
        }
    }

    // ---------------------------------------------------------------- loading (background thread)
    private class Result(val p: Progress?, val noMatch: Boolean)
    private class RaGame(val id: Int, val title: String, val hashes: Set<String>)
    private val lists = HashMap<Int, List<RaGame>>()

    /** every RetroAchievements game for a console (with its ROM fingerprints), kept for a week */
    private fun list(cid: Int): List<RaGame>? {
        lists[cid]?.let { return it }
        val f = File(dir, "list_$cid.json")
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < 7L * 24 * 3600 * 1000
        if (!fresh) {
            val b = get("https://retroachievements.org/API/API_GetGameList.php?i=$cid&h=1&f=1&y=${enc(Prefs.raKey)}")
            if (b != null && b.isNotEmpty() && b[0] == '['.code.toByte()) { val t = File(dir, "list_$cid.tmp"); t.writeBytes(b); t.renameTo(f) }
        }
        if (!f.exists()) return null
        val arr = try { JSONArray(f.readText()) } catch (_: Exception) { return null }
        val out = ArrayList<RaGame>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val hs = o.optJSONArray("Hashes"); val h = HashSet<String>()
            if (hs != null) for (k in 0 until hs.length()) h.add(hs.optString(k).lowercase())
            out.add(RaGame(o.optInt("ID"), o.optString("Title"), h))
        }
        lists[cid] = out
        return out
    }

    /** the file's RetroAchievements fingerprint (cartridge consoles only), remembered per file */
    private fun romHash(g: Game): String? {
        val f = File(g.path ?: return null)
        if (!f.isFile || f.length() > 96L * 1024 * 1024) return null
        val ext = f.extension.lowercase()
        if (ext == "zip" || ext == "7z" || ext == "rar") return null
        if (g.system !in setOf("nes", "snes", "n64", "gb", "gbc", "gba")) return null
        val key = "rah:${g.id}"; val stamp = "${f.length()}:${f.lastModified()}"
        Prefs.p.getString(key, null)?.let { if (it.startsWith("$stamp|")) return it.substringAfter('|') }
        var b = f.readBytes()
        when (g.system) {
            "nes" -> if (b.size > 16 && b[0] == 'N'.code.toByte() && b[1] == 'E'.code.toByte() && b[2] == 'S'.code.toByte() && b[3] == 0x1A.toByte())
                b = b.copyOfRange(16, b.size)                                   // without the iNES header
            "snes" -> if (b.size % 1024 == 512) b = b.copyOfRange(512, b.size)  // without a copier header
            "n64" -> if (b.size >= 4) {                                         // always in big-endian (.z64) order
                val b0 = b[0].toInt() and 0xFF
                if (b0 == 0x37) { var i = 0; while (i + 1 < b.size) { val t = b[i]; b[i] = b[i + 1]; b[i + 1] = t; i += 2 } }
                else if (b0 == 0x40) { var i = 0; while (i + 3 < b.size) { val t0 = b[i]; val t1 = b[i + 1]; b[i] = b[i + 3]; b[i + 1] = b[i + 2]; b[i + 2] = t1; b[i + 3] = t0; i += 4 } }
            }
        }
        val h = MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }
        Prefs.p.edit().putString(key, "$stamp|$h").apply()
        return h
    }

    private fun norm(s: String): String {
        var t = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
        t = t.replace("&", " and ")
        t = Regex("^(.*?), the\\b").replace(t) { "the " + it.groupValues[1] }   // "Legend of Zelda, The: ..." -> "the legend of zelda: ..."
        t = t.replace(Regex("[^a-z0-9]"), "")
        return t.removePrefix("the")
    }

    /** RetroAchievements game id: >0 found, 0 none, -1 couldn't check (offline) */
    private fun match(g: Game, cid: Int): Int {
        val key = "ra:${g.id}"
        if (Prefs.p.contains(key)) return Prefs.p.getInt(key, 0)
        val l = list(cid) ?: return -1
        var id = 0
        romHash(g)?.let { h -> l.firstOrNull { h in it.hashes }?.let { id = it.id } }
        if (id == 0) {
            val want = setOf(norm(g.name), norm(Scanner.cleanName(File(g.path ?: "").name))).filter { it.length >= 2 }.toSet()
            val found = l.filter { !it.title.startsWith("~") }.firstOrNull { rg ->
                rg.title.split(" | ").any { t -> norm(Scanner.cleanName("$t.x")) in want }
            }
            if (found != null) id = found.id
        }
        Prefs.p.edit().putInt(key, id).apply()
        return id
    }

    private val inFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val outFmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())

    private fun load(g: Game): Result {
        val cid = CONSOLES[g.system] ?: return Result(null, true)
        val id = match(g, cid)
        if (id < 0) return Result(null, false)
        if (id == 0) return Result(null, true)
        val b = get("https://retroachievements.org/API/API_GetGameInfoAndUserProgress.php?g=$id&u=${enc(Prefs.raUser)}&y=${enc(Prefs.raKey)}")
            ?: return Result(null, false)
        val o = JSONObject(String(b))
        val achs = o.optJSONObject("Achievements")
        val list = ArrayList<Ach>()
        var pts = 0; var gotPts = 0
        if (achs != null) {
            val keys = achs.keys()
            while (keys.hasNext()) {
                val a = achs.optJSONObject(keys.next()) ?: continue
                val de = if (a.isNull("DateEarned")) "" else a.optString("DateEarned", "")
                val dh = if (a.isNull("DateEarnedHardcore")) "" else a.optString("DateEarnedHardcore", "")
                val whenRaw = dh.ifEmpty { de }
                val unlocked = whenRaw.isNotEmpty()
                val p = a.optInt("Points", 0)
                pts += p; if (unlocked) gotPts += p
                val shown = if (!unlocked) "" else try { synchronized(inFmt) { inFmt.parse(whenRaw) }?.let { outFmt.format(it) } ?: "" } catch (_: Exception) { "" }
                list.add(Ach(a.optString("Title"), a.optString("Description"), p, a.optString("BadgeName"),
                    unlocked, dh.isNotEmpty(), if (unlocked) whenRaw + "\u0000" + shown else "", a.optInt("DisplayOrder", 0)))
            }
        }
        list.sortWith(compareByDescending<Ach> { it.unlocked }.thenByDescending { it.date }.thenBy { it.order })
        val got = list.count { it.unlocked }
        return Result(Progress(id, o.optString("Title", g.name), list.size, got, pts, gotPts, list, System.currentTimeMillis()), false)
    }

    /** "Mar 3, 2026" for an unlocked achievement */
    fun shownDate(a: Ach) = a.date.substringAfter('\u0000', "")

    // ---------------------------------------------------------------- your whole account (Trophy Room)
    class GameAward(val title: String, val console: String, val icon: String, val got: Int, val total: Int, val award: String, val awardAt: Long)
    class Recent(val title: String, val desc: String, val points: Int, val badgePath: String, val game: String, val at: Long)
    class Summary(val points: Int, val games: List<GameAward>, val recent: List<Recent>, val at: Long)
    @Volatile private var summary: Summary? = null
    private var summaryBusy = false
    private val apiFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val apiFmt2 = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private fun time(s: String): Long = if (s.isEmpty() || s == "null") 0L else try {
        synchronized(apiFmt) { (if (s.contains('T')) apiFmt2.parse(s.take(19)) else apiFmt.parse(s.take(19)))?.time ?: 0L }
    } catch (_: Exception) { 0L }

    /** points, every game you've started with its award (beaten / mastered) and the last 30 days of unlocks.
        Null while loading (starts it); onChange fires when it's in. */
    fun summary(maxAgeMs: Long = 10 * 60_000L): Summary? {
        if (!ready()) return null
        val s = summary
        if ((s == null || System.currentTimeMillis() - s.at > maxAgeMs) && !summaryBusy) {
            summaryBusy = true
            pool.execute {
                val r = try {
                    val u = enc(Prefs.raUser); val k = enc(Prefs.raKey)
                    val prof = get("https://retroachievements.org/API/API_GetUserProfile.php?u=$u&y=$k")?.let { JSONObject(String(it)) }
                    val pts = prof?.optInt("TotalPoints", 0) ?: 0
                    val games = ArrayList<GameAward>()
                    get("https://retroachievements.org/API/API_GetUserCompletionProgress.php?u=$u&c=200&y=$k")?.let { b ->
                        val arr = JSONObject(String(b)).optJSONArray("Results")
                        if (arr != null) for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val kind = if (o.isNull("HighestAwardKind")) "" else o.optString("HighestAwardKind", "")
                            games.add(GameAward(o.optString("Title"), o.optString("ConsoleName"), o.optString("ImageIcon"),
                                o.optInt("NumAwarded"), o.optInt("MaxPossible"), kind,
                                time(if (o.isNull("HighestAwardDate")) "" else o.optString("HighestAwardDate", ""))))
                        }
                    }
                    val recent = ArrayList<Recent>()
                    get("https://retroachievements.org/API/API_GetUserRecentAchievements.php?u=$u&m=43200&y=$k")?.let { b ->
                        val arr = JSONArray(String(b))
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            recent.add(Recent(o.optString("Title"), o.optString("Description"), o.optInt("Points"), o.optString("BadgeURL"),
                                o.optString("GameTitle"), time(o.optString("Date"))))
                        }
                    }
                    if (prof == null) null else Summary(pts, games, recent, System.currentTimeMillis())
                } catch (_: Exception) { null }
                main.post { summaryBusy = false; if (r != null) summary = r; onChange?.invoke() }
            }
        }
        return s
    }

    /** any picture from RetroAchievements' site by its path ("/Images/012345.png", "/Badge/123.png"), small, cached */
    fun image(path: String, px: Int): Bitmap? {
        if (path.isEmpty()) return null
        val key = "img_" + path.replace(Regex("[^A-Za-z0-9._-]"), "_")
        icons.get(key)?.let { return it }
        if (key in iconFailed || !iconBusy.add(key)) return null
        iconPool.execute {
            val f = File(dir, key)
            if (!f.exists()) get("https://media.retroachievements.org$path")?.let { b -> if (b.size > 64) { val t = File(dir, "$key.tmp"); t.writeBytes(b); t.renameTo(f) } }
            val bm = if (f.exists()) BitmapFactory.decodeFile(f.path)?.let { s -> Bitmap.createScaledBitmap(s, px.coerceAtLeast(16), px.coerceAtLeast(16), true).also { if (it !== s) s.recycle() } } else null
            main.post { iconBusy.remove(key); if (bm != null) { icons.put(key, bm); onChange?.invoke() } else iconFailed.add(key) }
        }
        return null
    }

    /** a game is starting: drop the badge pictures (they're on disk, loaded again when needed) */
    fun trim() { icons.evictAll() }

    // ---------------------------------------------------------------- badges
    private val icons = LruCache<String, Bitmap>(160)
    private val iconBusy = HashSet<String>(); private val iconFailed = HashSet<String>()
    /** the achievement's badge (grey when locked), or null while it downloads */
    fun badge(a: Ach, px: Int): Bitmap? {
        if (a.badge.isEmpty()) return null
        val key = a.badge + if (a.unlocked) "" else "_lock"
        icons.get(key)?.let { return it }
        if (key in iconFailed || !iconBusy.add(key)) return null
        iconPool.execute {
            val f = File(dir, "b_$key.png")
            if (!f.exists()) get("https://media.retroachievements.org/Badge/$key.png")?.let { b -> if (b.size > 64) { val t = File(dir, "b_$key.tmp"); t.writeBytes(b); t.renameTo(f) } }
            val bm = if (f.exists()) BitmapFactory.decodeFile(f.path)?.let { s -> Bitmap.createScaledBitmap(s, px.coerceAtLeast(16), px.coerceAtLeast(16), true).also { if (it !== s) s.recycle() } } else null
            main.post { iconBusy.remove(key); if (bm != null) { icons.put(key, bm); onChange?.invoke() } else iconFailed.add(key) }
        }
        return null
    }

    private fun get(url: String): ByteArray? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 20000
        c.setRequestProperty("User-Agent", "ArmPlay/1.5")
        if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
    } catch (_: Exception) { null }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
