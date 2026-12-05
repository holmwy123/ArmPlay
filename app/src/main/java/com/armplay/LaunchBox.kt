package com.armplay

import android.content.Context
import android.net.ConnectivityManager
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * The LaunchBox Games Database: no key, no account. Its whole catalogue is one public download (Metadata.zip, updated daily),
 * which lists every game's pictures by file name; the pictures themselves are at images.launchbox-app.com/{FileName}.
 *
 * The download is big, so it is read as it streams in (never saved whole), and only what this library needs is kept:
 * for each of your games, the file names of its "Box - Front" and "Box - Spine" pictures. That small index is
 * rebuilt at most once a month, only on Wi-Fi (or another unmetered network), or sooner when you add games it hasn't looked for.
 */
object LaunchBox {
    /** ArmPlay console -> LaunchBox platform name */
    private val PLATFORMS = mapOf(
        "psx" to "Sony Playstation", "ps2" to "Sony Playstation 2", "ps3" to "Sony Playstation 3", "psp" to "Sony PSP", "vita" to "Sony Playstation Vita",
        "nes" to "Nintendo Entertainment System", "snes" to "Super Nintendo Entertainment System", "n64" to "Nintendo 64",
        "gb" to "Nintendo Game Boy", "gbc" to "Nintendo Game Boy Color", "gba" to "Nintendo Game Boy Advance",
        "ds" to "Nintendo DS", "3ds" to "Nintendo 3DS", "gc" to "Nintendo GameCube", "wii" to "Nintendo Wii", "wiiu" to "Nintendo Wii U",
        "switch" to "Nintendo Switch", "steam" to "Windows",          // ("pc" is My PC, the Moonlight tile: not a game to look up)
        "xbox" to "Microsoft Xbox", "x360" to "Microsoft Xbox 360", "dc" to "Sega Dreamcast",
        "genesis" to "Sega Genesis", "sms" to "Sega Master System", "gg" to "Sega Game Gear", "segacd" to "Sega CD", "pce" to "NEC TurboGrafx-16",
        "atari2600" to "Atari 2600", "atari7800" to "Atari 7800", "lynx" to "Atari Lynx", "ngp" to "SNK Neo Geo Pocket Color", "wswan" to "WonderSwan Color", "arcade" to "Arcade",
    )
    private val SYS_OF: Map<String, List<String>> = PLATFORMS.entries.groupBy({ it.value }, { it.key })

    class Hit(val front: String?, val spine: String?, val digital: String? = null, val back: String? = null, val disc: String? = null, val players: Int = 0)          // digital: a clean "Box - Front - Reconstructed" (not a photo or scan)
    @Volatile private var idx: Map<String, Hit>? = null
    @Volatile private var running = false
    var onReady: (() -> Unit)? = null

    fun supports(g: Game) = g.system in PLATFORMS
    /** the name to look a game up by: the one you searched and picked ("Wrong picture?"), else its own */
    fun nameOf(g: Game): String = Prefs.p.getString("artName:${g.id}", null) ?: g.name
    private fun key(sys: String, name: String) = sys + "|" + norm(name)
    fun norm(s: String) = java.text.Normalizer.normalize(Scanner.cleanName("$s.x"), java.text.Normalizer.Form.NFD)
        .lowercase().replace("&", "and").replace(Regex("[^a-z0-9]"), "")

    private val STOP = setOf("the", "a", "an")
    fun words(s: String): Set<String> = java.text.Normalizer.normalize(Scanner.cleanName("$s.x"), java.text.Normalizer.Form.NFD)
        .lowercase().replace("&", "and").split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it !in STOP }.toSet()
    /** how well a catalogue's title fits your game's name: 0 = the same; 1 + n = every word of yours is in it, with n more
        ("Lego Pirates" -> "LEGO Pirates of the Caribbean: The Video Game", "The Chase Begins" -> "LEGO City Undercover: The Chase Begins"); null = no */
    fun fit(mine: String, theirs: String, mineWords: Set<String> = words(mine)): Int? {
        if (norm(mine) == norm(theirs)) return 0
        // a short name only matches a longer title when it is specific enough: two or more real words (3+ letters each), in the same order,
        // and the title adds no more than a few words of its own
        val real = mineWords.filter { it.length >= 3 }
        if (real.size < 2 || mineWords.sumOf { it.length } < 8) return null
        val b = order(theirs)
        if (!b.containsAll(mineWords)) return null
        var at = -1
        for (w in order(mine)) { val i = b.indexOf(w); if (i <= at) return null; at = i }
        val extra = b.size - mineWords.size
        if (extra > maxOf(4, mineWords.size * 2)) return null
        return 1 + extra
    }
    private fun order(s: String): List<String> = java.text.Normalizer.normalize(Scanner.cleanName("$s.x"), java.text.Normalizer.Form.NFD)
        .lowercase().replace("&", "and").split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it !in STOP }

    private fun indexFile(dir: File) = File(dir, "lb_index.tsv")
    private fun askedFile(dir: File) = File(dir, "lb_asked.txt")

    /** what LaunchBox has for this game, or null (not in the index, or the index isn't built yet) */
    fun lookup(dir: File, g: Game): Hit? {
        val m = idx ?: load(dir) ?: return null
        return m[key(g.system, nameOf(g))]
    }
    /** let the index go from memory (it is read back from disk when next needed) */
    fun release() { idx = null }
    /** true once there is an index to ask (so a game it doesn't have can be marked as a miss) */
    fun ready(dir: File) = (idx ?: load(dir)) != null

    private fun load(dir: File): Map<String, Hit>? {
        val f = indexFile(dir); if (!f.exists()) return null
        val m = HashMap<String, Hit>()
        try { f.forEachLine { l -> val p = l.split('\t'); if (p.size >= 3) m[p[0]] = Hit(p[1].ifEmpty { null }, p.getOrNull(2)?.ifEmpty { null }, p.getOrNull(3)?.ifEmpty { null }, p.getOrNull(4)?.ifEmpty { null }, p.getOrNull(5)?.ifEmpty { null }, p.getOrNull(6)?.toIntOrNull() ?: 0) } } catch (_: Exception) { return null }
        idx = m; return m
    }

    /** build (or refresh) the index in the background when it's due and the network is unmetered */
    fun refresh(ctx: Context, dir: File, games: List<Game>) {
        if (running) return
        val want = games.filter { supports(it) }.map { key(it.system, nameOf(it)) }.toSortedSet()
        if (want.isEmpty()) return
        val f = indexFile(dir); val asked = askedFile(dir)
        val old = if (asked.exists()) asked.readLines().toSet() else emptySet()
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < 30L * 24 * 3600 * 1000
        if (fresh && old.containsAll(want) && Prefs.p.getInt("lbIndexV", 0) >= 6) return          // (v2: titles not written out in full are matched too)
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        if (cm == null || cm.activeNetwork == null || cm.isActiveNetworkMetered) return          // a big download: Wi-Fi only
        running = true
        Thread({
            try { if (build(dir, games.filter { supports(it) })) { asked.writeText(want.joinToString("\n")); Prefs.p.edit().putInt("lbIndexV", 6).apply(); onReady?.invoke() } } catch (_: Throwable) { }
            finally { running = false }
        }, "launchbox").apply { priority = Thread.MIN_PRIORITY }.start()
    }

    private fun build(dir: File, games: List<Game>): Boolean {
        val want = games.map { key(it.system, nameOf(it)) }.toSet()
        // your games by console, with their words (for titles that aren't written out in full)
        val mineBySys = games.groupBy { it.system }.mapValues { (_, l) -> l.map { Triple(key(it.system, nameOf(it)), words(nameOf(it)), nameOf(it)) }.distinctBy { it.first } }
        val cands = HashMap<String, MutableList<Pair<String, Int>>>()       // DatabaseID -> (our key, how good a match)
        fun consider(id: String, sys: String, title: String) {
            val k = key(sys, title)
            if (k in want) { cands.getOrPut(id) { ArrayList() }.add(k to 0); return }
            var tw: Set<String>? = null
            for ((mk, mw, mname) in mineBySys[sys].orEmpty()) {
                if (mw.size < 2) continue
                val w = tw ?: words(title).also { tw = it }
                if (w.containsAll(mw)) fit(mname, title, mw)?.let { sc -> cands.getOrPut(id) { ArrayList() }.add(mk to sc) }
            }
        }
        val c = URL("https://gamesdb.launchbox-app.com/Metadata.zip").openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 60000; c.setRequestProperty("User-Agent", "ArmPlay/1.0")
        if (c.responseCode != 200) return false
        val platOf = HashMap<String, String>(); val maxP = HashMap<String, Int>()          // (and how many can play it: for the party's Game Night shelf)              // every game's platform (for matching its other names)
        val best = HashMap<String, Array<String?>>()        // "key\u0000id" -> [front, spine, frontRegionRank, spineRegionRank]
        ZipInputStream(c.inputStream.buffered(1 shl 16)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (!e.name.equals("Metadata.xml", true)) continue
                val p = Xml.newPullParser(); p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false); p.setInput(zip, "UTF-8")
                val rec = HashMap<String, String>(); var depth = 0; var recName: String? = null; var field: String? = null
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    when (ev) {
                        XmlPullParser.START_TAG -> { depth++; if (depth == 2) { recName = p.name; rec.clear() } else if (depth == 3) field = p.name }
                        XmlPullParser.TEXT -> if (depth == 3 && field != null) rec[field] = (rec[field] ?: "") + p.text
                        XmlPullParser.END_TAG -> {
                            if (depth == 3) field = null
                            if (depth == 2) when (recName) {
                                "Game" -> {
                                    val id = rec["DatabaseID"]; val name = rec["Name"]; val plat = rec["Platform"]
                                    if (id != null && plat != null && plat in SYS_OF) platOf[id] = plat
                                    if (id != null) rec["MaxPlayers"]?.trim()?.toIntOrNull()?.let { if (it > 1) maxP[id] = it }
                                    if (id != null && name != null && plat != null) for (sys in SYS_OF[plat].orEmpty()) consider(id, sys, name)
                                }
                                "GameAlternateName" -> {
                                    val id = rec["DatabaseID"]; val alt = rec["AlternateName"]
                                    // another name the game is known by (a region's title, say): matched on the game's own platform
                                    val plat = id?.let { platOf[it] }
                                    if (id != null && alt != null && plat != null) for (sys in SYS_OF[plat].orEmpty()) consider(id, sys, alt)
                                }
                                "GameImage" -> {
                                    val id = rec["DatabaseID"]; val type = rec["Type"]; val file = rec["FileName"]
                                    val cl = id?.let { cands[it] }
                                    if (cl != null && file != null && (type == "Box - Front" || type == "Box - Spine" || type == "Box - Front - Reconstructed" || type == "Box - Back" || type == "Disc" || type == "Cart - Front")) for ((k, _) in cl) {
                                        val slot = when (type) { "Box - Front" -> 0; "Box - Spine" -> 1; "Box - Front - Reconstructed" -> 2; "Box - Back" -> 3; else -> 4 }          // (4: the disc, or the cartridge's label)
                                        val r = rank(rec["Region"])
                                        val b = best.getOrPut(k + "\u0000" + id) { arrayOfNulls(10) }
                                        val cur = b[slot + 5]?.toIntOrNull() ?: Int.MAX_VALUE
                                        if (r < cur) { b[slot] = file; b[slot + 5] = r.toString() }
                                    }
                                }
                            }
                            depth--
                        }
                    }
                    ev = p.next()
                }
                break
            }
        }
        if (cands.isEmpty() && best.isEmpty()) return false
        // for each of your games, the closest title that has pictures (one with a spine wins a tie)
        val score = HashMap<String, Int>()
        for ((id, l) in cands) for ((k, sc) in l) { val cur = score["$k\u0000$id"]; if (cur == null || sc < cur) score["$k\u0000$id"] = sc }
        val pick = HashMap<String, Triple<Int, Array<String?>, String>>()
        for ((kid, b) in best) {
            val k = kid.substringBefore('\u0000'); val sc = (score[kid] ?: 99) * 2 + (if (b[1] == null) 1 else 0)
            val cur = pick[k]; if (cur == null || sc < cur.first) pick[k] = Triple(sc, b, kid.substringAfter('\u0000'))
        }
        val out = StringBuilder()
        for ((k, p) in pick) out.append(k).append('\t').append(p.second[0] ?: "").append('\t').append(p.second[1] ?: "").append('\t').append(p.second[2] ?: "").append('\t').append(p.second[3] ?: "").append('\t').append(p.second[4] ?: "").append('\t').append(maxP[p.third] ?: 0).append('\n')
        val tmp = File(indexFile(dir).path + ".tmp"); tmp.writeText(out.toString()); tmp.renameTo(indexFile(dir))
        idx = null; load(dir)
        return true
    }
    /** which region's scan to prefer: North American first, then worldwide, then the rest */
    private fun rank(r: String?): Int = when (r) { "North America" -> 0; "United States" -> 1; "World" -> 2; null, "" -> 3; "Canada" -> 4; "Europe" -> 5; "United Kingdom" -> 6; "Australia" -> 7; else -> 9 }

    fun url(file: String) = "https://images.launchbox-app.com/" + file.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
}
