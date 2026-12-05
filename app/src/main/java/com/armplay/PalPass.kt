package com.armplay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * PalPass: a StreetPass for ArmPlay. No server, no account: two phones that pass each other over Bluetooth LE swap a small
 * "gamer card" and a list of game fingerprints, and each keeps its own encounter log. Everything stays on the phone.
 *
 *  - the advert holds only ArmPlay's PalPass service id and a random token that changes every 15 minutes (nobody can follow you)
 *  - when a new token shows up the phones connect for a second or two (GATT) and read each other's card and fingerprints
 *  - fingerprints are 4 bytes of a hash of "console + title": the other phone can only tell which of ITS games you also have
 *  - off until you switch it on; library and favorite game are separate switches; hidden games are never shared
 */
object PalPass {
    val SERVICE: UUID = UUID.fromString("7a1b0001-9c3e-4f5a-8d21-5e7c9b3a1f00")
    val CARD: UUID = UUID.fromString("7a1b0002-9c3e-4f5a-8d21-5e7c9b3a1f00")
    val LIB: UUID = UUID.fromString("7a1b0003-9c3e-4f5a-8d21-5e7c9b3a1f00")
    val CHAL: UUID = UUID.fromString("7a1b0004-9c3e-4f5a-8d21-5e7c9b3a1f00")     // friends: written with a challenge
    val RESP: UUID = UUID.fromString("7a1b0005-9c3e-4f5a-8d21-5e7c9b3a1f00")
    val TITLES: UUID = UUID.fromString("7a1b0007-9c3e-4f5a-8d21-5e7c9b3a1f00")   // the names of their games (if they share them)
    val SHELF: UUID = UUID.fromString("7a1b0008-9c3e-4f5a-8d21-5e7c9b3a1f00")    // their whole shelf (if they share it), read a piece at a time
    val SHELFQ: UUID = UUID.fromString("7a1b0009-9c3e-4f5a-8d21-5e7c9b3a1f00")   // which piece of it to read next
    const val CHUNK = 500                           // under Bluetooth's 512-byte limit for one value
    const val MAX_SHELF = 1500                      // games on a shared shelf (about 30 KB packed)
    val RELAY: UUID = UUID.fromString("7a1b0006-9c3e-4f5a-8d21-5e7c9b3a1f00")    // friends only, sealed: the titles their friends play     // friends: read back the answer
    const val COMPANY = 0xFFFF                      // "for testing": no company id is claimed
    const val MAX_LIB = 400                         // fingerprints per card (1.6 KB)
    const val TOKEN_MS = 15 * 60_000L
    const val SAME_VISIT_MS = 30 * 60_000L          // meeting the same person again within this isn't a new encounter

    val ICONS = listOf("★", "♥", "♦", "♣", "♠", "☻", "⚑", "✿", "☀", "☾", "⚡", "♪")

    private val p get() = Prefs.p
    var on: Boolean
        get() = p.getBoolean("ppOn", false)
        set(v) = p.edit().putBoolean("ppOn", v).apply()
    var name: String
        get() = p.getString("ppName", "") ?: ""
        set(v) = p.edit().putString("ppName", clean(v, 20).takeIf { ok(it) } ?: "").apply()
    var greeting: String
        get() = p.getString("ppGreet", "") ?: ""
        set(v) = p.edit().putString("ppGreet", clean(v, 40).takeIf { ok(it) } ?: "").apply()
    var icon: Int
        get() = p.getInt("ppIcon", 0).mod(ICONS.size)
        set(v) = p.edit().putInt("ppIcon", v.mod(ICONS.size)).apply()
    var shareLib: Boolean
        get() = p.getBoolean("ppShareLib", false)
        set(v) = p.edit().putBoolean("ppShareLib", v).apply()
    var shareFav: Boolean
        get() = p.getBoolean("ppShareFav", false)
        set(v) = p.edit().putBoolean("ppShareFav", v).apply()
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile var fast = false                       // ArmPlay is on screen: look for people more often (the battery cost is small for a few minutes)
    var shareShelf: Boolean
        get() = p.getBoolean("ppShareShelf", false)
        set(v) = p.edit().putBoolean("ppShareShelf", v).apply()
    @Volatile var dir: File? = null                  // where other people's shelves are kept (set by the app and the service)
    var shareRelay: Boolean
        get() = p.getBoolean("ppRelay", false)
        set(v) = p.edit().putBoolean("ppRelay", v).apply()

    /** my random PalPass id: made once, never derived from anything about the phone */
    val myId: String get() {
        var id = p.getString("ppId", null)
        if (id == null) { id = ByteArray(8).also { SecureRandom().nextBytes(it) }.hex(); p.edit().putString("ppId", id).apply() }
        return id
    }

    // ---------- the word filter: names and greetings (yours going out, and strangers\u2019 coming in) ----------
    // matched anywhere inside the text once spaces, punctuation and look-alike symbols (f*ck, sh1t, f u c k) are stripped
    private val strong = listOf("fuck", "shit", "bitch", "cunt", "nigg", "fagg", "whore", "slut", "retard", "cocksuck", "asshole", "motherf", "dickhead",
        "pussy", "bastard", "wank", "twat", "tranny", "jizz", "blowjob", "handjob", "nazi", "hitler", "kkk", "pedophile", "molest", "faggot", "dildo")
    // short words that sit inside innocent ones (class, cockatoo, Essex): only matched as a word of their own
    private val whole = setOf("ass", "dick", "cock", "cum", "tit", "tits", "rape", "raped", "porn", "piss", "penis", "vagina", "kike", "spic", "chink", "coon", "gook",
        "sex", "sexy", "nude", "nudes", "fag", "dyke", "hoe", "milf", "anus", "crap", "damn", "hell", "pimp", "sperm", "orgy", "nsfw", "suicide", "kys", "xxx", "rapist", "pedo", "anal", "boner")
    private val looks = mapOf('0' to 'o', '1' to 'i', '!' to 'i', '|' to 'i', '3' to 'e', '4' to 'a', '@' to 'a', '5' to 's', '$' to 's', '7' to 't', '+' to 't', '8' to 'b', '9' to 'g', '(' to 'c')
    private fun squash(s: String): String {
        val b = StringBuilder()
        for (ch in s.lowercase()) { val m = looks[ch] ?: ch; if (m.isLetter()) b.append(m) }
        return b.toString().replace(Regex("(.)\\1+"), "$1")            // fuuuck -> fuck
    }
    /** true = fine to show */
    fun ok(text: String): Boolean {
        if (text.isBlank()) return true
        val sq = squash(text)
        if (strong.any { sq.contains(it) }) return false
        val words = text.lowercase().map { looks[it] ?: it }.joinToString("").split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (words.any { w -> w in whole || whole.contains(w.replace(Regex("(.)\\1+"), "$1")) }) return false
        // spaced out letters: "f u c k"
        val single = words.filter { it.length == 1 }.joinToString("")
        return !(single.length >= 3 && strong.any { single.contains(it) })
    }

    fun clean(s: String, max: Int) = s.filter { it >= ' ' && it != '\u007F' && it !in '​'..'‏' && it !in '‪'..'‮' }.trim().take(max)
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    // ---------- my library: fingerprints, and which fingerprint is which game ----------
    fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
    fun fingerprint(system: String, title: String): Int {
        val d = MessageDigest.getInstance("SHA-256").digest((system + ":" + norm(title)).toByteArray())
        return ((d[0].toInt() and 255) shl 24) or ((d[1].toInt() and 255) shl 16) or ((d[2].toInt() and 255) shl 8) or (d[3].toInt() and 255)
    }

    /** called after every scan (the service may run without the screen being open, so it keeps its own copy) */
    fun updateLibrary(games: List<Game>) {
        val shown = games.filter { !it.hidden }.distinctBy { it.system + ":" + norm(it.name) }
        val arr = JSONArray()
        for (g in shown) arr.put(JSONArray().put(fingerprint(g.system, g.name)).put(g.name).put(g.system))
        val fav = shown.filter { it.favorite }.maxByOrNull { it.minutes }                    // only a game you marked as a favorite
        val top = shown.maxByOrNull { it.minutes }?.takeIf { it.minutes > 0 }                // and, separately, the one you play most
        // plain titles for the World Library (a fingerprint can't be turned back into a name): played lately first, then most played, then the rest
        val rec = JSONArray(); var bytes = 0
        for (g in shown.sortedWith(compareByDescending<Game> { it.lastPlayed }.thenByDescending { it.minutes }.thenBy { it.name.lowercase() }).take(100)) {
            val t = clean(g.name, 30); bytes += t.length + g.system.length + 10; if (bytes > 3800) break
            rec.put(JSONArray().put(g.system).put(t))
        }
        // the whole shelf, for "View their shelf": each game's console, name, GameTDB id, the art name and case colour chosen for it, play time, last played (days)
        val sh = JSONArray(); val customs = ArrayList<Pair<Int, Game>>()
        for (g in shown.filter { it.system != "pc" }.sortedBy { it.name.lowercase() }.take(MAX_SHELF)) {          // (not My PC: that's this phone's own connection)
            val tdb = try { if (GameTdb.supports(g)) GameTdb.keyOf(g, null)?.ids?.firstOrNull() ?: "" else "" } catch (_: Throwable) { "" }
            val an = p.getString("artName:${g.id}", null)?.let { clean(it, 60) } ?: ""
            // which art they use: the cover and spine they picked (as the address it came from), trim, the SteamGridDB / libretro game they matched, and small copies of their own pictures
            val c0 = p.getString("pick0:${g.id}", "") ?: ""; val cs = p.getString("pickS:${g.id}", "") ?: ""
            sh.put(JSONArray().put(g.system).put(clean(g.name, 60)).put(tdb).put(an).put(p.getInt("caseColor:${g.id}", -1)).put(g.minutes).put(if (g.lastPlayed > 0) g.lastPlayed / 86_400_000L else 0L).put(if (g.favorite) 1 else 0)
                .put(if (c0.length <= 300) c0 else "").put(if (cs.length <= 300) cs else "").put(if (p.contains("spineTrim:${g.id}")) (if (p.getBoolean("spineTrim:${g.id}", false)) 1 else 0) else -1)
                .put(p.getInt("sgdbId:${g.id}", 0)).put(p.getString("lrName:${g.id}", "") ?: "").put("").put(""))
            if (p.getBoolean("custom0:${g.id}", false) || p.getBoolean("customS:${g.id}", false)) customs.add(sh.length() - 1 to g)
        }
        // own pictures: small copies, most played first, up to about 48 KB in all (so the shelf still comes across in seconds)
        var budget = 48_000
        for ((i, g) in customs.sortedByDescending { it.second.lastPlayed.coerceAtLeast(it.second.minutes.toLong()) }) {
            val row = sh.getJSONArray(i)
            for ((kind, col) in listOf(2 to 14, 0 to 13)) {
                val b = Art.sharedCustom(g, kind) ?: continue
                if (b.size > budget) continue
                budget -= b.size; row.put(col, android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP))
            }
        }
        val packed = gz(sh.toString().toByteArray())
        p.edit().putString("ppShelf", android.util.Base64.encodeToString(packed, android.util.Base64.NO_WRAP)).putInt("ppShelfH", sh.toString().hashCode()).apply()
        p.edit().putString("ppLib", arr.toString()).putString("ppFav", fav?.name ?: "").putString("ppTop", top?.name ?: "").putString("ppTitles", rec.toString()).apply()
    }
    fun myFingerprints(): List<Int> = myLib().map { it.first }
    private fun myLib(): List<Triple<Int, String, String>> = try {
        val a = JSONArray(p.getString("ppLib", "[]")); (0 until a.length()).map { val r = a.getJSONArray(it); Triple(r.getInt(0), r.getString(1), r.getString(2)) }
    } catch (_: Exception) { emptyList() }

    // ---------- the card other phones read ----------
    fun cardBytes(): ByteArray {
        val o = JSONObject().put("v", 1).put("id", myId).put("n", name.ifEmpty { "Player" }).put("i", icon).put("g", greeting)
        if (shareFav) {
            o.put("f", p.getString("ppFav", "") ?: "").put("t", p.getString("ppTop", "") ?: "")
        }
        o.put("c", if (shareLib) minOf(myLib().size, MAX_LIB) else 0)
        if (shareShelf) o.put("s", (p.getInt("ppShelfH", 0) * 31 + Challenges.version()).let { if (it == 0) 1 else it })          // (challenges ride along with the shelf)          // they share their shelf: a version, so it's only read again when it changed
        return o.toString().toByteArray()
    }
    private fun gz(b: ByteArray): ByteArray { val o = java.io.ByteArrayOutputStream(); GZIPOutputStream(o).use { it.write(b) }; return o.toByteArray() }
    private fun ungz(b: ByteArray, max: Int = 400_000): ByteArray? = try {
        GZIPInputStream(b.inputStream()).use { i -> val o = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); if (o.size() > max) return null }; o.toByteArray() }
    } catch (_: Exception) { null }
    @Volatile private var shelfCache: Pair<Int, ByteArray>? = null
    /** my shared shelf: the games, and (when there are any) the challenges I set or hold, packed */
    fun shelfBytes(): ByteArray {
        if (!shareShelf) return ByteArray(0)
        val stored = p.getString("ppShelf", "") ?: ""
        val tag = stored.hashCode() * 31 + Challenges.version()
        shelfCache?.let { if (it.first == tag) return it.second }
        val games = try { android.util.Base64.decode(stored, android.util.Base64.NO_WRAP) } catch (_: Exception) { return ByteArray(0) }
        val ch = Challenges.forShelf()
        val out = if (ch.length() == 0) games else try { gz(JSONObject().put("g", JSONArray(String(ungz(games) ?: return games))).put("ch", ch).toString().toByteArray()) } catch (_: Exception) { games }
        shelfCache = tag to out; return out
    }
    private fun shelfJson(id: String): Pair<JSONArray, JSONArray?>? {
        val f = shelfFile(id) ?: return null; if (!f.exists()) return null
        val t = try { String(ungz(f.readBytes()) ?: return null) } catch (_: Exception) { return null }
        return try { if (t.trimStart().startsWith("{")) JSONObject(t).let { it.getJSONArray("g") to it.optJSONArray("ch") } else JSONArray(t) to null } catch (_: Exception) { null }
    }
    /** the challenges on someone's shared shelf (theirs to take on) */
    fun shelfChallenges(id: String): List<Challenges.Ch> = Challenges.parseList(shelfJson(id)?.second)
    /** one piece of my shelf (CHUNK bytes); empty past the end */
    fun shelfChunk(i: Int): ByteArray { val all = shelfBytes(); val a = i * CHUNK; return if (i < 0 || a >= all.size) ByteArray(0) else all.copyOfRange(a, minOf(all.size, a + CHUNK)) }
    private fun shelfFile(id: String) = dir?.let { File(File(it, "palshelf").apply { mkdirs() }, "$id.gz") }
    /** do I already have this version of their shelf? */
    fun haveShelf(id: String, ver: Int) = ver != 0 && p.getInt("ppShelfV:$id", 0) == ver && shelfFile(id)?.exists() == true
    fun saveShelf(card: ByteArray, packed: ByteArray) {
        val o = try { JSONObject(String(card)) } catch (_: Exception) { return }
        val id = o.optString("id"); if (!Regex("[0-9a-f]{16}").matches(id) || id in blocked() || packed.isEmpty() || ungz(packed) == null) return
        val f = shelfFile(id) ?: return
        try { f.writeBytes(packed); p.edit().putInt("ppShelfV:$id", o.optInt("s")).apply() } catch (_: Exception) { }
        Challenges.merge(shelfJson(id)?.second, owner = id)          // challenges they set me, and their results on mine
    }
    class ShelfGame(val system: String, val name: String, val tdb: String, val artName: String, val caseColor: Int, val minutes: Int, val lastDay: Long, val fav: Boolean,
                    val cover: String = "", val spine: String = "", val trim: Int = -1, val sgdbId: Int = 0, val lrName: String = "", val coverImg: ByteArray? = null, val spineImg: ByteArray? = null)
    private fun b64(s: String, max: Int): ByteArray? = if (s.isEmpty() || s.length > max * 4 / 3 + 8) null else try { android.util.Base64.decode(s, android.util.Base64.NO_WRAP) } catch (_: Exception) { null }
    private fun safeUrl(s: String) = s.takeIf { (it.startsWith("https://") || it == "generated:") && it.length <= 300 && it.none { c -> c <= ' ' } } ?: ""
    /** the shelf someone shared, or null if they didn't (or it hasn't been read yet) */
    fun shelfOf(id: String): List<ShelfGame>? {
        val a = shelfJson(id)?.first ?: return null
        return (0 until minOf(a.length(), MAX_SHELF)).mapNotNull { i -> try { val r = a.getJSONArray(i)
            val sys = clean(r.getString(0), 16); val n = clean(r.getString(1), 60)
            if (n.isEmpty() || !ok(n) || Systems.byId(sys) == null) null
            else ShelfGame(sys, n, clean(r.optString(2), 12).filter { it.isLetterOrDigit() || it == '-' }, clean(r.optString(3), 60).takeIf { ok(it) } ?: "", r.optInt(4, -1), r.optInt(5).coerceAtLeast(0), r.optLong(6), r.optInt(7) == 1,
                safeUrl(r.optString(8)), safeUrl(r.optString(9)), r.optInt(10, -1), r.optInt(11).coerceAtLeast(0), clean(r.optString(12), 120), b64(r.optString(13), 60_000), b64(r.optString(14), 60_000))
        } catch (_: Exception) { null } }
    }
    private fun dropShelf(id: String?) { try { if (id == null) dir?.let { File(it, "palshelf").deleteRecursively() } else shelfFile(id)?.delete() } catch (_: Exception) { } }
    fun titlesBytes(): ByteArray = if (shareFav) (p.getString("ppTitles", "[]") ?: "[]").toByteArray() else ByteArray(0)
    fun libBytes(): ByteArray {
        if (!shareLib) return ByteArray(0)
        val l = myLib().take(MAX_LIB); val b = ByteArray(l.size * 4)
        l.forEachIndexed { i, t -> for (k in 0..3) b[i * 4 + k] = (t.first ushr (24 - 8 * k)).toByte() }
        return b
    }

    // ---------- the encounter log ----------
    class Pal(val id: String, var name: String, var icon: Int, var greeting: String, var fav: String,
              var first: Long, var last: Long, var count: Int, var mutual: List<String>, var theirGames: Int, var recent: List<Pair<String, String>> = emptyList(), var top: String = "")

    fun encounters(): List<Pal> = try {
        val a = JSONArray(p.getString("ppEnc", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            Pal(o.getString("id"), o.optString("n"), o.optInt("i"), o.optString("g"), o.optString("f"), o.optLong("a"), o.optLong("l"), o.optInt("k", 1),
                o.optJSONArray("m")?.let { m -> (0 until m.length()).map { m.getString(it) } } ?: emptyList(), o.optInt("c"),
                o.optJSONArray("r")?.let { m -> (0 until m.length()).map { val t = m.getJSONArray(it); t.getString(0) to t.getString(1) } } ?: emptyList(), o.optString("t"))
        }.sortedByDescending { it.last }
    } catch (_: Exception) { emptyList() }
    private fun save(l: List<Pal>) {
        val a = JSONArray()
        for (e in l.sortedByDescending { it.last }.take(120)) a.put(JSONObject().put("id", e.id).put("n", e.name).put("i", e.icon).put("g", e.greeting).put("f", e.fav)
            .put("a", e.first).put("l", e.last).put("k", e.count).put("m", JSONArray(e.mutual)).put("c", e.theirGames)
            .put("t", e.top).put("r", JSONArray().also { r -> e.recent.forEach { r.put(JSONArray().put(it.first).put(it.second)) } }))
        p.edit().putString("ppEnc", a.toString()).apply()
    }
    /** every title the people you passed play: title -> (console, players) */
    class Seen(val system: String, val title: String, val players: List<String>)
    /** relay = false: only people I passed myself (what I hand on: never what friends handed me, so it stays one hop) */
    fun world(relay: Boolean = true): List<Seen> {
        val m = LinkedHashMap<String, Triple<String, String, MutableList<String>>>()
        for (e in encounters()) for ((sys, t) in e.recent) m.getOrPut(sys + ":" + norm(t)) { Triple(sys, t, ArrayList()) }.third.add(e.name)
        if (relay) for ((sys, t, via) in relayed()) m.getOrPut(sys + ":" + norm(t)) { Triple(sys, t, ArrayList()) }.third.let { if ("via $via" !in it) it.add("via $via") }
        return m.values.map { Seen(it.first, it.second, it.third) }.sortedWith(compareByDescending<Seen> { it.players.size }.thenBy { it.title.lowercase() })
    }
    // ---------- friends of friends ----------
    // A friend who switched it on passes along, sealed, the titles in THEIR World Library: no names, no ids. Only friends (people whose
    // code you scanned and who scanned yours) ever get or give this. Per friend: one list at most every 6 hours, 40 titles, kept 14 days.
    private const val RELAY_EVERY = 6 * 3600_000L; private const val RELAY_KEEP = 14 * 86_400_000L; private const val RELAY_MAX = 40
    /** my World Library, as titles only (what I give a friend) */
    fun relayBytes(): ByteArray {
        val a = JSONArray()
        for (s in world(false).take(RELAY_MAX)) a.put(JSONArray().put(s.system).put(s.title))
        return a.toString().toByteArray()
    }
    private fun relayStore(): JSONObject = try { JSONObject(p.getString("ppRelayIn", "{}")) } catch (_: Exception) { JSONObject() }
    fun relayDue(kid: String, now: Long = System.currentTimeMillis()): Boolean { val t = relayStore().optJSONObject(kid)?.optLong("t", 0L) ?: 0L; return now - t > RELAY_EVERY }
    fun addRelay(kid: String, plain: ByteArray, now: Long = System.currentTimeMillis()) {
        if (!relayDue(kid, now) || plain.size > 4096) return
        val arr = try { JSONArray(String(plain)) } catch (_: Exception) { return }
        val keep = JSONArray()
        for (i in 0 until minOf(arr.length(), RELAY_MAX)) try {
            val t = arr.getJSONArray(i); val sys = t.getString(0).lowercase().filter { it.isLetterOrDigit() }.take(16); val title = clean(t.getString(1), 30)
            if (sys.isNotEmpty() && title.isNotEmpty() && ok(title)) keep.put(JSONArray().put(sys).put(title))
        } catch (_: Exception) {}
        val all = relayStore(); all.put(kid, JSONObject().put("t", now).put("i", keep))
        p.edit().putString("ppRelayIn", all.toString()).apply(); onChange?.invoke()
    }
    /** titles passed on by friends: (console, title, friend's name) */
    fun relayed(now: Long = System.currentTimeMillis()): List<Triple<String, String, String>> {
        val all = relayStore(); val out = ArrayList<Triple<String, String, String>>()
        for (f in PalFriends.friends()) {
            val o = all.optJSONObject(f.kid) ?: continue
            if (now - o.optLong("t") > RELAY_KEEP) continue
            val a = o.optJSONArray("i") ?: continue
            for (i in 0 until a.length()) { val t = a.getJSONArray(i); out.add(Triple(t.getString(0), t.getString(1), f.name)) }
        }
        return out
    }

    fun forgetAll() { p.edit().remove("ppEnc").apply(); dropShelf(null); onChange?.invoke() }
    fun blocked(): Set<String> = (p.getString("ppBlock", "") ?: "").split(',').filter { it.isNotEmpty() }.toSet()
    fun block(id: String) {
        p.edit().putString("ppBlock", (blocked() + id).joinToString(",")).apply()
        save(encounters().filter { it.id != id }); dropShelf(id); onChange?.invoke()
    }
    fun unblockAll() { p.edit().remove("ppBlock").apply() }

    /** a card and fingerprints came in from a phone: keep them (cleaned: this is text from a stranger) */
    fun record(card: ByteArray, lib: ByteArray, titles: ByteArray = ByteArray(0), now: Long = System.currentTimeMillis()): Pal? {
        if (card.isEmpty() || card.size > 2048) return null
        val o = try { JSONObject(String(card)) } catch (_: Exception) { return null }
        if (o.optInt("v") != 1) return null
        val id = o.optString("id"); if (!Regex("[0-9a-f]{16}").matches(id) || id == myId || id in blocked()) return null
        val theirs = HashSet<Int>()
        for (i in 0 until minOf(lib.size / 4, MAX_LIB)) theirs.add(((lib[i * 4].toInt() and 255) shl 24) or ((lib[i * 4 + 1].toInt() and 255) shl 16) or ((lib[i * 4 + 2].toInt() and 255) shl 8) or (lib[i * 4 + 3].toInt() and 255))
        val mutual = myLib().filter { it.first in theirs }.map { it.second }.take(40)
        val all = encounters().toMutableList()
        val old = all.firstOrNull { it.id == id }
        val pal = if (old != null) old else Pal(id, "", 0, "", "", now, now, 0, emptyList(), 0).also { all.add(it) }
        pal.name = clean(o.optString("n"), 20).takeIf { ok(it) }?.ifEmpty { null } ?: "Player"; pal.icon = o.optInt("i").mod(ICONS.size)
        pal.greeting = clean(o.optString("g"), 40).takeIf { ok(it) } ?: ""; pal.fav = clean(o.optString("f"), 40).takeIf { ok(it) } ?: ""; pal.top = clean(o.optString("t"), 40).takeIf { ok(it) } ?: ""
        pal.theirGames = o.optInt("c").coerceIn(0, MAX_LIB)
        pal.recent = try { val a = (if (titles.isNotEmpty() && titles.size <= 6000) try { JSONArray(String(titles)) } catch (_: Exception) { null } else null) ?: o.optJSONArray("r"); if (a == null) emptyList() else (0 until minOf(a.length(), 80)).map { val t = a.getJSONArray(it)
            clean(t.getString(0), 16) to clean(t.getString(1), 30) }.filter { it.second.isNotEmpty() && ok(it.second) } } catch (_: Exception) { emptyList() }
        if (theirs.isNotEmpty() || old == null) pal.mutual = mutual
        if (old == null || now - old.last > SAME_VISIT_MS) pal.count += 1
        pal.last = now
        save(all); onChange?.invoke()
        return pal
    }

    // ---------- permissions and switching on ----------
    fun needed(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_ADVERTISE, android.Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
    fun allowed(ctx: Context) = needed().all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** start or stop PalPass to match the switch. It runs bound to ArmPlay itself (not as a foreground service), so there is no notification:
        as your home screen, ArmPlay stays running, and PalPass with it. */
    private var conn: android.content.ServiceConnection? = null
    fun sync(ctx: Context) {
        try {
            val app = ctx.applicationContext
            val i = Intent(app, PalPassService::class.java)
            try { app.stopService(i) } catch (_: Exception) {}          // (an older, foreground copy)
            val want = on && allowed(ctx) && BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
            if (want && conn == null) {
                val c = object : android.content.ServiceConnection {
                    override fun onServiceConnected(n: android.content.ComponentName?, b: IBinder?) {}
                    override fun onServiceDisconnected(n: android.content.ComponentName?) {}
                }
                if (app.bindService(i, c, Context.BIND_AUTO_CREATE)) conn = c
            } else if (!want) conn?.let { try { app.unbindService(it) } catch (_: Exception) {}; conn = null }
        } catch (_: Exception) {}
    }
}

/** keeps PalPass advertising and listening while ArmPlay runs (bound to it: no notification) */
@SuppressLint("MissingPermission")
class PalPassService : Service() {
    private val h = Handler(Looper.getMainLooper())
    private var adv: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var server: BluetoothGattServer? = null
    private val seen = HashMap<String, Long>()           // token -> when it was read (a token is only read once)
    private val queue = ArrayDeque<BluetoothDevice>()
    private val queuedTokens = HashMap<String, String>()  // device address -> token
    private var busy = false
    private var gatt: BluetoothGatt? = null
    private val tried = HashMap<String, Long>()          // token -> when a connection was last tried (a failed one is retried after 15 s, not never)
    private val relayFor = HashMap<String, ByteArray>()  // device address -> the friends-of-friends list, sealed for that friend only

    companion object { @Volatile var instance: PalPassService? = null }
    private val answers = HashMap<String, ByteArray>()    // device address -> the answer to its challenge
    private val friendQueued = HashMap<String, String>()  // device address -> the friend's key id (found by their token)
    private var strangerToken = ByteArray(5); private var strangerBucket = -1L; private var adIndex = 0; private var curToken: ByteArray? = null

    override fun onBind(i: Intent?): IBinder = android.os.Binder()

    override fun onCreate() {
        super.onCreate()
        instance = this
        Prefs.init(this); PalPass.dir = filesDir
        // no notification at all: the old "PalPass is on" notice and its channels are removed
        val nm = getSystemService(NotificationManager::class.java)
        try { nm.cancel(77); nm.deleteNotificationChannel("palpass"); nm.deleteNotificationChannel("palpass2") } catch (_: Exception) {}
        startAll()
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onDestroy() {
        if (instance === this) instance = null
        h.removeCallbacksAndMessages(null)
        try { scanner?.stopScan(scanCb) } catch (_: Exception) {}
        try { adv?.stopAdvertising(advCb) } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun startAll() {
        val bm = getSystemService(BluetoothManager::class.java); val ad = bm.adapter ?: return stopSelf()
        try {
            server = bm.openGattServer(this, serverCb)
            val svc = BluetoothGattService(PalPass.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.CARD, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.LIB, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.TITLES, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.CHAL, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.RELAY, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.SHELF, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.SHELFQ, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
            svc.addCharacteristic(BluetoothGattCharacteristic(PalPass.RESP, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            server?.addService(svc)
        } catch (_: Exception) {}
        adv = ad.bluetoothLeAdvertiser; scanner = ad.bluetoothLeScanner
        advertise()
        startScan()
    }

    private fun startScan() {
        try {
            scanner?.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(PalPass.SERVICE)).build()),
                ScanSettings.Builder().setScanMode(if (PalPass.fast) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER).build(), scanCb)
        } catch (_: Exception) {}
    }
    /** ArmPlay came on screen or went away: change how often it looks */
    fun restartScan() { try { scanner?.stopScan(scanCb) } catch (_: Exception) {}; startScan() }

    // --- advertising: the service id and a token. Strangers see a random token that changes every 15 minutes; with friends added the phone also
    //     takes turns (every 10 s) advertising a token made for each friend, which only that friend can recognise ---
    private val advCb = object : AdvertiseCallback() {}
    private fun advertise() {
        val b = System.currentTimeMillis() / PalPass.TOKEN_MS
        if (b != strangerBucket) { strangerBucket = b; strangerToken = ByteArray(5).also { SecureRandom().nextBytes(it) }; strangerToken[0] = 1 }   // [0] = 1: a stranger token
        val list = listOf(strangerToken) + PalFriends.myTokens(b).take(8)
        val token = list[adIndex++ % list.size]
        if (curToken?.contentEquals(token) != true) {
            try { adv?.stopAdvertising(advCb) } catch (_: Exception) {}
            try {
                adv?.startAdvertising(
                    AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                        .setConnectable(true).setTimeout(0).build(),
                    AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(PalPass.SERVICE)).build(),
                    AdvertiseData.Builder().setIncludeDeviceName(false).addManufacturerData(PalPass.COMPANY, token).build(), advCb)
                curToken = token
            } catch (_: Exception) {}
        }
        h.postDelayed({ advertise() }, 10_000)
    }

    // --- being read by another phone ---
    private val shelfAt = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onCharacteristicReadRequest(d: BluetoothDevice, id: Int, offset: Int, c: BluetoothGattCharacteristic) {
            val all = when (c.uuid) {
                PalPass.CARD -> PalPass.cardBytes(); PalPass.LIB -> PalPass.libBytes(); PalPass.TITLES -> PalPass.titlesBytes()
                PalPass.SHELF -> PalPass.shelfChunk(shelfAt[d.address] ?: 0)
                PalPass.RESP -> answers[d.address] ?: ByteArray(0); PalPass.RELAY -> relayFor[d.address] ?: ByteArray(0); else -> null }
            if (all == null) { server?.sendResponse(d, id, BluetoothGatt.GATT_FAILURE, offset, null); return }
            server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, offset, if (offset >= all.size) ByteArray(0) else all.copyOfRange(offset, all.size))
        }
        // a friend asks "prove you know our secret": the answer waits for them to read it (nothing is answered to strangers)
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic, prepared: Boolean, needResp: Boolean, offset: Int, value: ByteArray?) {
            if (c.uuid == PalPass.SHELFQ) {          // which piece of my shelf they want next
                val ok2 = !prepared && offset == 0 && value != null && value.size == 2 && PalPass.shareShelf
                if (ok2) { if (shelfAt.size > 40) shelfAt.clear(); shelfAt[d.address] = ((value!![0].toInt() and 255) shl 8) or (value[1].toInt() and 255) }
                if (needResp) server?.sendResponse(d, id, if (ok2) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
                return
            }
            val ok = c.uuid == PalPass.CHAL && !prepared && offset == 0 && value != null && value.size == 24
            if (ok) {
                if (answers.size > 20) { answers.clear(); relayFor.clear() }
                val ans = PalFriends.answer(value!!); answers[d.address] = ans
                // friends of friends: only if I switched it on and this really is one of my friends; sealed so only that friend can open it
                relayFor[d.address] = if (PalPass.shareRelay && ans.isNotEmpty()) PalFriends.seal(PalFriends.hexOf(value.copyOfRange(16, 24)), PalPass.relayBytes()) else ByteArray(0)
            }
            if (needResp) server?.sendResponse(d, id, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
        }
    }

    // --- finding another phone ---
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val data = r.scanRecord?.getManufacturerSpecificData(PalPass.COMPANY)?.takeIf { it.size == 5 } ?: return
            val now = System.currentTimeMillis()
            if (data[0].toInt() == 2) {
                // a friend's token (only a friend can tell whose): they are here, no connection needed
                val f = PalFriends.matchToken(data) ?: return
                PalFriends.seen(f.kid)
                if (PalPass.shareRelay && PalPass.relayDue(f.kid) && now - (tried[f.kid] ?: 0L) > 30_000 && !friendQueued.containsValue(f.kid)) {
                    friendQueued[r.device.address] = f.kid; queue.add(r.device); next()          // only to swap friends-of-friends lists
                }
                return
            }
            if (data[0].toInt() != 1) return
            val key = data.joinToString("") { "%02x".format(it) }
            seen.entries.removeAll { now - it.value > 2 * PalPass.TOKEN_MS }
            if (seen.containsKey(key) || queuedTokens.containsValue(key) || now - (tried[key] ?: 0L) < 15_000) return
            queuedTokens[r.device.address] = key
            queue.add(r.device); next()
        }
    }

    private fun next() {
        if (busy) return
        val d = queue.removeFirstOrNull() ?: return
        busy = true
        val fk = friendQueued.remove(d.address)                                   // a friend (swap lists) or a stranger (swap cards)
        val token = queuedTokens.remove(d.address)
        tried[fk ?: token ?: ""] = System.currentTimeMillis()
        val got = HashMap<UUID, ByteArray>()
        val shelfBuf = java.io.ByteArrayOutputStream(); var shelfDone = false; var shelfI = 0
        val finish = Runnable { try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}; gatt = null; busy = false; h.post { next() } }
        val timeout = Runnable { finish.run() }
        h.postDelayed(timeout, 15_000)
        fun done() {
            h.removeCallbacks(timeout)
            val card = got[PalPass.CARD]
            if (card != null) {
                PalPass.record(card, got[PalPass.LIB] ?: ByteArray(0), got[PalPass.TITLES] ?: ByteArray(0)); if (token != null) seen[token] = System.currentTimeMillis()
                if (shelfDone && shelfBuf.size() > 0) PalPass.saveShelf(card, shelfBuf.toByteArray())
            }
            finish.run()
        }
        var challenge: ByteArray? = null
        val cb = object : BluetoothGattCallback() {
            private var stage = 0            // strangers: 0 card, 1 games, 5 titles, 6 their shelf (a piece at a time).  friends: 2 ask, 3 read the answer, 4 read the list
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) { if (!g.requestMtu(247)) g.discoverServices() }
                else if (state == BluetoothProfile.STATE_DISCONNECTED && busy) { h.post { if (busy && gatt === g) { h.removeCallbacks(timeout); if (got.containsKey(PalPass.CARD)) done() else finish.run() } } }
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { g.discoverServices() }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (g.getService(PalPass.SERVICE) == null) { h.post { done() }; return }
                if (fk != null) { stage = 2; ask(g) } else readNext(g)
            }
            private fun readNext(g: BluetoothGatt) {
                val uuid = when (stage) { 0 -> PalPass.CARD; 1 -> PalPass.LIB; 5 -> PalPass.TITLES; 3 -> PalPass.RESP; 4 -> PalPass.RELAY; else -> null }
                val c = uuid?.let { g.getService(PalPass.SERVICE)?.getCharacteristic(it) }
                if (c == null) { h.post { done() }; return }
                if (!g.readCharacteristic(c)) h.post { done() }
            }
            @Suppress("DEPRECATION")
            private fun ask(g: BluetoothGatt) {
                val c = g.getService(PalPass.SERVICE)?.getCharacteristic(PalPass.CHAL)
                val ch = PalFriends.makeChallenge(); challenge = ch
                val ok = c != null && (if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, ch, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                         else { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = ch; g.writeCharacteristic(c) })
                if (!ok) h.post { done() }
            }
            @Suppress("DEPRECATION")
            private fun askShelf(g: BluetoothGatt) {
                val c = g.getService(PalPass.SERVICE)?.getCharacteristic(PalPass.SHELFQ); val q = byteArrayOf((shelfI shr 8).toByte(), shelfI.toByte())
                val ok = c != null && (if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, q, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                         else { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = q; g.writeCharacteristic(c) })
                if (!ok) h.post { done() }
            }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                if (c.uuid == PalPass.SHELFQ) {
                    val r = g.getService(PalPass.SERVICE)?.getCharacteristic(PalPass.SHELF)
                    if (status != BluetoothGatt.GATT_SUCCESS || r == null || !g.readCharacteristic(r)) h.post { done() }
                    return
                }
                if (status == BluetoothGatt.GATT_SUCCESS) { stage = 3; readNext(g) } else h.post { done() }
            }
            private fun gotValue(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray?, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS || v == null) { h.post { done() }; return }
                when (c.uuid) {
                    PalPass.RESP -> {
                        val ch = challenge
                        if (fk != null && ch != null && v.size == 16 && PalFriends.verify(ch, v, fk)) {
                            PalFriends.proven(null, fk)
                            if (PalPass.shareRelay) { stage = 4; readNext(g); return }
                        }
                        h.post { done() }
                    }
                    PalPass.RELAY -> {
                        if (fk != null && v.isNotEmpty()) PalFriends.open(fk, v)?.let { PalPass.addRelay(fk, it) }
                        h.post { done() }
                    }
                    PalPass.CARD -> { got[c.uuid] = v; stage = 1; readNext(g) }
                    PalPass.LIB -> { got[c.uuid] = v; stage = 5; readNext(g) }
                    PalPass.TITLES -> {
                        got[c.uuid] = v
                        // they share their shelf, and it's new or changed since I last read it: read it piece by piece (more time allowed for it)
                        val card = try { JSONObject(String(got[PalPass.CARD] ?: ByteArray(0))) } catch (_: Exception) { null }
                        val ver = card?.optInt("s") ?: 0; val pid = card?.optString("id") ?: ""
                        if (ver != 0 && !PalPass.haveShelf(pid, ver) && g.getService(PalPass.SERVICE)?.getCharacteristic(PalPass.SHELFQ) != null) {
                            h.removeCallbacks(timeout); h.postDelayed(timeout, 40_000); stage = 6; shelfI = 0; askShelf(g)
                        } else h.post { done() }
                    }
                    PalPass.SHELF -> {
                        shelfBuf.write(v); shelfI++
                        if (v.size < PalPass.CHUNK || shelfI * PalPass.CHUNK >= 120_000) { shelfDone = v.size < PalPass.CHUNK; h.post { done() } } else askShelf(g)
                    }
                    else -> { got[c.uuid] = v; h.post { done() } }
                }
            }
            @Deprecated("old callback (Android 12 and older)")
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { @Suppress("DEPRECATION") gotValue(g, c, c.value, status) }
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) { gotValue(g, c, value, status) }
        }
        try { gatt = d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE) } catch (_: Exception) { finish.run() }
    }
}
