package com.armplay

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Real wraparound case art (back, spine, front in one picture) from GameTDB, no account or key needed:
 *   https://art.gametdb.com/<platform>/coverfullHQ/<region>/<id>.png   (then coverfull, then the front alone)
 * The game's ID is read from the file itself (disc / card header, Wii U meta.xml, PS3 PARAM.SFO, Switch ticket name).
 * Switch art is named by serial, which switchtdb.txt maps from the 16-digit title ID.
 * The result is cut into a front (kept as the pulled-out cover) and a spine (the shelf), both cached on disk.
 */
object GameTdb {
    class Key(val platform: String, val ids: List<String>, val regions: List<String>)
    /** how one fetch ended: found, or a clean "not there" (don't ask again), or no network (ask again later) */
    enum class Result { FOUND, MISSING, OFFLINE }

    private const val ART = "https://art.gametdb.com/"
    val systems = setOf("wii", "gc", "wiiu", "3ds", "ds", "ps3", "switch")

    fun supports(g: Game) = g.system in systems && (g.path != null || g.id.startsWith("world:"))

    // ---------------- reading the ID out of the game ----------------
    private fun regionOf(c: Char): String? = when (c.uppercaseChar()) {
        'E' -> "US"; 'P', 'X', 'Y', 'Z', 'D', 'F', 'I', 'S', 'H', 'U' -> "EN"; 'J' -> "JA"; 'K' -> "KO"; 'A' -> "AU"; else -> null
    }
    private fun order(first: String?): List<String> = listOfNotNull(first, "US", "EN", "JA").distinct()

    fun keyOf(g: Game, dir: File? = null): Key? = try {
        if (g.path == null) noFile(g, dir) else keyOfFile(g, dir)
    } catch (_: Throwable) { null }
    /** a game that isn't on this phone (someone else's shelf, the World Library): the GameTDB id they sent, else looked up by name */
    private fun noFile(g: Game, dir: File?): Key? {
        val plat = when (g.system) { "gc" -> "wii"; else -> g.system }
        if (plat !in setOf("wii", "wiiu", "3ds", "ds", "ps3", "switch")) return null
        val ids = g.titleId?.removePrefix("tdb:")?.takeIf { it.length >= 4 }?.let { listOf(it) } ?: byName(dir, plat, LaunchBox.nameOf(g)) ?: return null
        val rc = when (plat) { "switch" -> null; "ps3" -> ids[0].getOrNull(2); else -> ids[0].getOrNull(3) }
        return Key(plat, ids, order(rc?.let { regionOf(it) }))
    }
    private fun keyOfFile(g: Game, dir: File? = null): Key? = try {
        val f = File(g.path ?: return null)
        when (g.system) {
            "wii", "gc" -> discId(f)?.let { Key("wii", listOf(it), order(regionOf(it[3]))) }
            "wiiu" -> (wiiuId(f)?.let { listOf(it) } ?: byName(dir, "wiiu", LaunchBox.nameOf(g)))?.let { Key("wiiu", it, order(regionOf(it[0][3]))) }
            "3ds" -> (n3dsId(f)?.let { listOf(it) } ?: byName(dir, "3ds", LaunchBox.nameOf(g)))?.let { Key("3ds", it, order(regionOf(it[0][3]))) }
            "ds" -> (ndsId(f)?.let { listOf(it) } ?: byName(dir, "ds", LaunchBox.nameOf(g)))?.let { Key("ds", it, order(regionOf(it[0][3]))) }
            "ps3" -> (g.titleId?.takeIf { it.length >= 9 }?.let { listOf(it) } ?: byName(dir, "ps3", LaunchBox.nameOf(g)))?.let { Key("ps3", it, order(regionOf(it[0][2]))) }
            "switch" -> switchId(f)?.let { Key("switch", listOf(it), order(null)) }
            else -> null
        }
    } catch (_: Throwable) { null }

    private fun RandomAccessFile.at(off: Long, n: Int): ByteArray? {
        if (off < 0 || off + n > length()) return null
        seek(off); val b = ByteArray(n); readFully(b); return b
    }
    private fun ascii(b: ByteArray?) = b?.let { String(it, Charsets.ISO_8859_1).trim { c -> c == '\u0000' || c == ' ' } }
    private fun alnum(s: String?, n: Int) = s != null && s.length == n && s.all { it in 'A'..'Z' || it in '0'..'9' }

    /** Wii / GameCube: the 6-letter game ID at the start of the disc (inside the container for wbfs / rvz / ciso) */
    private fun discId(f: File): String? {
        val name = f.name.lowercase()
        val id = try {
            RandomAccessFile(f, "r").use { r ->
                when {
                    name.endsWith(".rvz") || name.endsWith(".wia") -> ascii(r.at(0x58, 6))
                    name.endsWith(".wbfs") -> { val sh = r.at(8, 1)?.get(0)?.toInt()?.and(0xFF) ?: 9; ascii(r.at((1L shl sh.coerceIn(8, 14)), 6)) }
                    name.endsWith(".ciso") -> ascii(r.at(0x8000, 6))
                    else -> ascii(r.at(0, 6))
                }
            }
        } catch (_: Exception) { null }
        if (alnum(id, 6)) return id
        return Regex("""[\[(\s]([A-Z0-9]{3}[A-Z][A-Z0-9]{2})[\])\s.]""").find(" ${f.name} ")?.groupValues?.get(1)?.takeIf { alnum(it, 6) }
    }

    /** Wii U: meta/meta.xml has the product code (WUP-P-ALCE) and company code (0001) -> ALCE01 */
    private fun wiiuId(f: File): String? {
        val dirs = generateSequence(f.parentFile) { it.parentFile }.take(3).toList()
        for (d in dirs) {
            val m = File(d, "meta/meta.xml"); if (!m.isFile) continue
            val t = m.readText()
            val pc = Regex("""<product_code[^>]*>\s*(?:WUP-)?[A-Z]-([A-Z0-9]{4})""").find(t)?.groupValues?.get(1) ?: continue
            val cc = Regex("""<company_code[^>]*>\s*(\d+)""").find(t)?.groupValues?.get(1)?.takeLast(2)?.padStart(2, '0') ?: "01"
            return pc + cc
        }
        return Regex("""\[([A-Z0-9]{4}\d{2})]""").find(f.name)?.groupValues?.get(1)
    }

    /** 3DS: product code (CTR-P-AREE) in the NCCH header; a .3ds / .cci has it after the NCSD header, a .cxi at the start */
    private fun n3dsId(f: File): String? {
        val ext = f.extension.lowercase()
        if (ext == "3ds" || ext == "cci" || ext == "cxi" || ext == "app") try {
            RandomAccessFile(f, "r").use { r ->
                var off = 0L
                if (ascii(r.at(0x100, 4)) == "NCSD") {
                    val p = r.at(0x120, 4) ?: return@use
                    off = ((p[0].toLong() and 0xFF) or ((p[1].toLong() and 0xFF) shl 8) or ((p[2].toLong() and 0xFF) shl 16) or ((p[3].toLong() and 0xFF) shl 24)) * 0x200
                }
                if (ascii(r.at(off + 0x100, 4)) == "NCCH") {
                    val code = ascii(r.at(off + 0x150, 10))
                    if (code != null && code.length >= 4) { val id = code.takeLast(4); if (alnum(id, 4)) return id }
                }
            }
        } catch (_: Exception) { }
        return Regex("""CTR-[A-Z]-([A-Z0-9]{4})""").find(f.name)?.groupValues?.get(1) ?: Regex("""\[([A-Z0-9]{4})]""").find(f.name)?.groupValues?.get(1)
    }

    /** DS: 4-letter game code at 0x0C of the header */
    private fun ndsId(f: File): String? {
        try { RandomAccessFile(f, "r").use { r -> val id = ascii(r.at(0x0C, 4)); if (alnum(id, 4) && f.extension.lowercase() in setOf("nds", "dsi", "ids")) return id } } catch (_: Exception) { }
        return Regex("""\[([A-Z0-9]{4})]""").find(f.name)?.groupValues?.get(1)
    }

    /** Switch: the 16-digit title ID in the file name, else the ticket's name inside an .nsp (its first 16 digits) */
    private fun switchId(f: File): String? {
        var id = Regex("""\[([0-9A-Fa-f]{16})]""").find(f.name)?.groupValues?.get(1)
        if (id == null && f.extension.equals("nsp", true)) try {
            RandomAccessFile(f, "r").use { r ->
                if (ascii(r.at(0, 4)) != "PFS0") return@use
                val h = r.at(4, 8) ?: return@use
                val n = (h[0].toInt() and 0xFF) or ((h[1].toInt() and 0xFF) shl 8)
                val sz = (h[4].toInt() and 0xFF) or ((h[5].toInt() and 0xFF) shl 8) or ((h[6].toInt() and 0xFF) shl 16)
                val tab = r.at(16L + n * 24L, sz.coerceAtMost(1 shl 20)) ?: return@use
                val names = String(tab, Charsets.ISO_8859_1).split('\u0000')
                id = names.firstOrNull { it.endsWith(".tik", true) && it.length >= 20 }?.take(16)?.takeIf { s -> s.all { it.isDigit() || it.uppercaseChar() in 'A'..'F' } }
            }
        } catch (_: Exception) { }
        id = id?.uppercase() ?: return null
        if (id.endsWith("800")) id = id.dropLast(3) + "000"              // an update file: the game is the same ID with 000
        return id
    }

    // ---------------- name -> game ID, from GameTDB's title lists (wiiutdb.txt, 3dstdb.txt, dstdb.txt, ps3tdb.txt; kept a month) ----------------
    // Used when the ID can't be read from the file itself (a packed Wii U .wua, say). Only an exact title match counts.
    private val nameMaps = HashMap<String, Map<String, List<String>>>()
    private val nameTitles = HashMap<String, List<Pair<String, List<String>>>>()      // the titles as written, for the closest-match search
    private fun byName(dir: File?, plat: String, name: String): List<String>? {
        if (dir == null) return null
        val m = synchronized(nameMaps) { nameMaps[plat] } ?: run {
            val f = File(dir, "${plat}tdb.txt")
            if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 30L * 24 * 3600 * 1000) {
                val (code, b) = http("https://www.gametdb.com/${plat}tdb.txt?LANG=EN")
                if (code == 200 && b != null && b.size > 1024) try { f.writeBytes(b) } catch (_: Exception) { }
            }
            val mm = HashMap<String, MutableList<String>>(); val titles = HashMap<String, Pair<String, MutableList<String>>>()
            if (f.exists()) try {
                f.forEachLine { line ->
                    val i = line.indexOf(" = "); if (i <= 0) return@forEachLine
                    val id = line.substring(0, i).trim(); if (id == "TITLES" || id.length < 4) return@forEachLine
                    val t = line.substring(i + 3).trim(); val l = mm.getOrPut(tnorm(t)) { ArrayList() }; l.add(id); titles.getOrPut(tnorm(t)) { t to l }
                }
            } catch (_: Exception) { }
            if (mm.isNotEmpty()) { synchronized(nameMaps) { nameMaps[plat] = mm }; synchronized(nameTitles) { nameTitles[plat] = titles.values.map { it.first to it.second } } }
            mm
        }
        // the exact title first; else the closest one that has every word of yours ("Lego Pirates" -> "LEGO Pirates of the Caribbean: The Video Game")
        val ids = m[tnorm(name)] ?: run {
            val mw = LaunchBox.words(name); if (mw.size < 2) return null
            synchronized(nameTitles) { nameTitles[plat] }.orEmpty().mapNotNull { (t, ids) -> LaunchBox.fit(name, t, mw)?.let { it to ids } }.minByOrNull { it.first }?.second
        } ?: return null
        // the US release first (its 4th letter is E), then the rest
        return ids.sortedBy { if (it.length > 3 && it[3] == 'E') 0 else 1 }.take(3).ifEmpty { null }
    }
    private fun tnorm(s: String) = java.text.Normalizer.normalize(Scanner.cleanName("$s.x"), java.text.Normalizer.Form.NFD).lowercase().replace("&", "and").replace(Regex("[^a-z0-9]"), "")

    // ---------------- Switch: title ID -> serial (switchtdb.txt, kept a month) ----------------
    private var swMap: HashMap<String, List<String>>? = null
    private fun serials(dir: File, id: String): List<String> {
        var m = swMap
        if (m == null) {
            val f = File(dir, "switchtdb.txt")
            if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 30L * 24 * 3600 * 1000) {
                val (code, b) = http("https://www.gametdb.com/switchtdb.txt")
                if (code == 200 && b != null && b.size > 1024) try { f.writeBytes(b) } catch (_: Exception) { }
            }
            m = HashMap()
            if (f.exists()) try {
                val idRe = Regex("""\b[0-9A-Fa-f]{16}\b"""); val serRe = Regex("""^(?:HAC-[A-Z]-)?([A-Z0-9]{4,10})$""")
                f.forEachLine { line ->
                    val tid = idRe.find(line)?.value?.uppercase() ?: return@forEachLine
                    val cands = line.split('=', '\t', ';', '|', ',').map { it.trim() }
                        .filter { it.isNotEmpty() && !it.equals(tid, true) }
                        .mapNotNull { serRe.find(it)?.groupValues?.get(1) }.filter { s -> s.any { it.isDigit() } || s.length <= 5 }.take(3)
                    if (cands.isNotEmpty()) m[tid] = cands
                }
            } catch (_: Exception) { }
            swMap = m
        }
        return m[id] ?: emptyList()
    }

    // ---------------- downloading ----------------
    private fun http(url: String): Pair<Int, ByteArray?> = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 20000
        c.setRequestProperty("User-Agent", "ArmPlay/1.0")
        val code = c.responseCode
        if (code == 200) code to c.inputStream.use { it.readBytes() } else code to null
    } catch (_: Exception) { -1 to null }

    /** try each size / region in turn and save the first picture found to `out` */
    fun fetch(dir: File, g: Game, key: Key, out: File, only: List<Pair<String, String>>? = null): Result {
        // (type, extension) in the order we'd like them: the big full wrap first, then the small one, then the front alone
        val types = only ?: if (key.platform == "switch") listOf("coverHQ" to "jpg", "cover" to "jpg", "coverHQ" to "png", "cover" to "png")      // Switch: the front of the box, with its logo top left
            else listOf("coverfullHQ" to "png", "coverfull" to "png", "coverHQ" to "png", "coverHQ" to "jpg", "cover" to "png", "cover" to "jpg")
        val ids = if (key.platform == "switch") (serials(dir, key.ids[0]) + key.ids[0]).distinct() else key.ids
        var offline = 0; var tries = 0
        for (typ in types) for (id in ids) for (rg in key.regions) {
            if (++tries > 36) return Result.MISSING
            val (code, b) = http("$ART${key.platform}/${typ.first}/$rg/$id.${typ.second}")
            if (code == -1) { if (++offline >= 2) return Result.OFFLINE; continue }
            if (code == 200 && b != null && b.size > 2048) {
                val tmp = File(out.path + ".tmp"); tmp.writeBytes(b)
                if (tmp.renameTo(out)) {
                    if (only == null) Prefs.p.edit().putString("tdbArt:${g.id}", "${key.platform}/$rg/$id").apply()          // (where its art is: Discord shows the front from there)
                    return Result.FOUND
                }
            }
        }
        return if (offline > 0) Result.OFFLINE else Result.MISSING
    }

    /** the picture of the disc (Wii, Wii U, GameCube, PS3) or the card / cartridge (DS, 3DS, Switch) itself */
    fun fetchDisc(dir: File, g: Game, key: Key, out: File): Result =
        fetch(dir, g, key, out, if (key.platform in setOf("3ds", "ds", "switch")) listOf("cart" to "png") else listOf("disc" to "png"))

    // ---------------- cutting the wrap up ----------------
    class Parts(val front: Bitmap, val spine: Bitmap?, val back: Bitmap? = null)

    /** front is the right-hand panel, the spine the strip left of it, the back the rest. A picture that isn't wide is just a front. */
    fun slice(src: Bitmap, sys: String): Parts {
        val cs = Cases.of(sys)
        val W = src.width; val H = src.height
        if (W.toFloat() / H < 1.3f) return Parts(src, null)
        val fw = (H * cs.w / cs.h).toInt().coerceIn(H / 4, W / 2)
        var sw = W - 2 * fw
        val expect = (H * cs.d / cs.h)
        if (sw < expect * 0.5f || sw > expect * 2f) sw = expect.toInt().coerceIn(2, W / 4)       // not the proportions we thought: trust the case's thickness
        var cx = W / 2
        // where the spine really is: a wrap isn't always centred, nor the spine the width we'd guess (a few pixels off and the front
        // keeps a strip of the spine down its left side: "a case inside the case"). Its two long edges are the straightest vertical
        // lines near the middle, where the spine's printing meets the back's and the front's: found, and used when they're clear
        if (sys == "gc") edges(src, cx, expect)?.let { (a, b) -> sw = b - a; cx = (a + b) / 2 }          // (GameCube: the others were checked and cut right)
        val front = Bitmap.createBitmap(src, (cx + sw / 2).coerceAtMost(W - 2), 0, (W - (cx + sw / 2)).coerceAtLeast(2), H)
        val spine = Bitmap.createBitmap(src, (cx - sw / 2).coerceAtLeast(0), 0, sw.coerceAtMost(W - (cx - sw / 2)).coerceAtLeast(2), H)
        val bw = (cx - sw / 2).coerceAtLeast(2)
        val back = try { Bitmap.createBitmap(src, 0, 0, bw.coerceAtMost(W), H) } catch (_: Exception) { null }          // the back: everything left of the spine
        return Parts(front, spine, back)
    }

    /** the spine's left and right edges in a wrap (in its pixels), or null when they aren't clear: the columns, near the middle, down which
     *  the picture changes sharply in most rows */
    private fun edges(src: Bitmap, cx: Int, expect: Float): Pair<Int, Int>? = try {
        val k = 600f / src.width; val sw = 600; val sh = (src.height * k).toInt().coerceIn(80, 900)
        val s = Bitmap.createScaledBitmap(src, sw, sh, true)
        val px = IntArray(sw * sh); s.getPixels(px, 0, sw, 0, 0, sw, sh)
        fun d(a: Int, c: Int) = kotlin.math.abs((a shr 16 and 255) - (c shr 16 and 255)) + kotlin.math.abs((a shr 8 and 255) - (c shr 8 and 255)) + kotlin.math.abs((a and 255) - (c and 255))
        fun edge(x: Int): Float { var n = 0; var hit = 0; var y = sh / 20; while (y < sh - sh / 20) { if (d(px[y * sw + x], px[y * sw + x - 2]) > 55) hit++; n++; y += 2 }; return hit.toFloat() / n }
        val c = (cx * k).toInt(); val e = (expect * k).coerceAtLeast(4f)
        fun best(from: Int, to: Int): Pair<Int, Float> { var bx = -1; var be = 0f; for (x in from.coerceAtLeast(2)..to.coerceAtMost(sw - 1)) { val v = edge(x); if (v > be) { be = v; bx = x } }; return bx to be }
        val (l, le) = best((c - e * 1.5f).toInt(), (c - e * 0.15f).toInt())
        val (r, re) = best((c + e * 0.15f).toInt(), (c + e * 1.5f).toInt())
        val w = r - l
        // only a clear, spine-shaped pair (about the spine's width, about the middle): anything less and the usual cut stands, so a wrap
        // that was already cut right is cut the same way again
        if (l > 0 && r > 0 && le >= 0.45f && re >= 0.45f && w >= e * 0.7f && w <= e * 1.4f && kotlin.math.abs((l + r) / 2 - c) <= e * 0.6f)
            ((l - 1) / k).toInt() to ((r + 1) / k).toInt() else null
    } catch (_: Throwable) { null }

    fun png(b: Bitmap, q: Int = 100): ByteArray = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, q, it) }.toByteArray()
}
