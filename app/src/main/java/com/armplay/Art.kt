package com.armplay

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Box art: downloaded once into ArmPlay's own folder, then decoded small (only as big as it's shown)
 * into a capped memory cache that's emptied whenever a game starts.
 *
 * Where it comes from, in order:
 *   Steam games  -> Steam's own library art
 *   with a SteamGridDB key -> SteamGridDB (covers for almost everything, consoles and Android too)
 *   ROMs         -> the free libretro thumbnail sets (matched by file name)
 */
object Art {
    private lateinit var dir: File
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "art").apply { priority = Thread.MIN_PRIORITY } }
    private lateinit var mem: LruCache<String, Bitmap>
    private val accents = HashMap<String, Int>()
    private val tinies = HashMap<String, Bitmap>()   // 4x6 pixel colour grid per game: stretched, it is the blurred background
    private val pending = HashSet<String>()
    private val missing = HashSet<String>()      // looked for, nothing found (no retry until you ask)
    var onArt: (() -> Unit)? = null
    var targetH = 600

    fun init(ctx: Context) {
        if (::mem.isInitialized) return          // already set up (the banner screen can ask too)
        dir = File(ctx.filesDir, "art").apply { mkdirs() }
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val kb = (am.memoryClass * 1024 / 8).coerceAtMost(28 * 1024)          // never more than ~28 MB of pictures
        mem = object : LruCache<String, Bitmap>(kb) { override fun sizeOf(k: String, b: Bitmap) = b.byteCount / 1024 }
    }

    /** let the memory go (a game is starting, or Android asked) */
    fun trim() { mem.evictAll(); heroes.evictAll() }

    private fun base(g: Game) = g.id.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(120)
    private fun file(g: Game) = File(dir, base(g) + (if (Prefs.cardShape == 1) ".sq" else "") + (if (Prefs.boxCovers) ".bx" else "") + ".img")
    /** the card shape changed: forget the pictures in memory (the files for both shapes stay on disk) */
    fun shapeChanged() { mem.evictAll(); accents.clear(); tinies.clear(); missing.clear() }
    private fun miss(g: Game) = File(dir, file(g).name + ".miss")

    fun accent(g: Game): Int? = accents[g.id]
    fun tiny(g: Game): Bitmap? = tinies[g.id]
    private val boxScans = HashSet<String>()
    /** true when the cover is the console's real box scan (it already has its own console banner) */
    fun isBoxScan(g: Game) = g.id in boxScans
    private fun marker(f: File) = File(f.path + ".box")

    /** the cover if it's ready; otherwise starts getting it and calls onArt when it is */
    fun cover(g: Game): Bitmap? {
        if (g.system == "pc") return null                    // My PC: drawn with the Moonlight icon, no download
        mem.get(g.id)?.let { return it }
        if (g.id in missing) return null
        synchronized(pending) { if (!pending.add(g.id)) return null }
        pool.execute {
            try {
                val f = file(g)
                val mine = mineFile(g, 0)
                if (!mine.exists() && !f.exists() && !miss(g).exists()) fetch(g, f)
                val used = if (mine.exists()) mine else f
                val bm = if (used.exists()) decode(used) else null
                if (bm != null) {
                    val t = Bitmap.createScaledBitmap(bm, 4, 6, true).copy(Bitmap.Config.ARGB_8888, false)
                    val a = average(t)
                    val box = marker(used).exists()
                    main.post { mem.put(g.id, bm); accents[g.id] = a; tinies[g.id] = t; if (box) boxScans.add(g.id) else boxScans.remove(g.id); onArt?.invoke() }
                } else main.post { missing.add(g.id) }
            } catch (_: Throwable) {
            } finally { synchronized(pending) { pending.remove(g.id) } }
        }
        return null
    }

    fun refetch(g: Game) {
        mineFile(g, 0).delete(); mineFile(g, 1).delete(); dropOrig(g, 0); dropOrig(g, 1)
        file(g).delete(); miss(g).delete(); mem.remove(g.id); accents.remove(g.id); missing.remove(g.id)
        heroFile(g).delete(); File(heroFile(g).path + ".miss").delete(); heroes.remove(g.id); heroMissing.remove(g.id)
    }
    // ---------------- choosing art yourself (Options > Choose cover / Choose background), like WinPlay ----------------
    private fun mineFile(g: Game, kind: Int) = File(dir, base(g) + if (kind == 0) (if (Prefs.cardShape == 1) ".sq.cover.mine" else ".cover.mine") else ".hero.mine")

    class Opt(val thumb: String, val full: String, val label: String)

    /** every picture you could pick for this game (runs off the main thread) */
    fun options(g: Game, kind: Int): List<Opt> {
        val out = ArrayList<Opt>()
        if (g.system == "steam" && g.steamAppId > 0) {
            val u = if (kind == 0) "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_600x900_2x.jpg"
                    else "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_hero.jpg"
            out.add(Opt(u, u, "Steam"))
        }
        // the console's real box scans: the closest few titles
        if (kind == 0) Systems.byId(g.system)?.libretro?.let { sys ->
            val safe = { s: String -> s.replace(Regex("""[&*/:`<>?\\|"]"""), "_") }
            val names = index(sys).orEmpty()
            names.map { it to similar(g.name, it) + (if (words(it).containsAll(words(g.name))) 0.15 else 0.0) }
                .filter { it.second >= 0.5 }.sortedByDescending { it.second }.take(8).forEach { (n, _) ->
                    val u = "https://thumbnails.libretro.com/${enc(sys)}/Named_Boxarts/${enc(safe(n))}.png"
                    out.add(Opt(u, u, n))
                }
        }
        val key = Prefs.sgdbKey
        if (key.isNotEmpty()) {
            var ids = sgdbIds(g, key)
            if (ids.isEmpty()) ids = get("https://www.steamgriddb.com/api/v2/search/autocomplete/" + enc(g.name), key)?.let { b ->
                JSONObject(String(b)).optJSONArray("data")?.let { d -> (0 until minOf(d.length(), 1)).map { d.getJSONObject(it).getInt("id") } }
            } ?: emptyList()
            for (id in ids) {
                val url = if (kind == 0) "https://www.steamgriddb.com/api/v2/grids/game/$id?dimensions=600x900,342x482,660x930,512x512,1024x1024&types=static&nsfw=false"
                          else "https://www.steamgriddb.com/api/v2/heroes/game/$id?types=static&nsfw=false"
                val arr = get(url, key)?.let { JSONObject(String(it)).optJSONArray("data") } ?: continue
                // pictures that already match your card shape come first
                val objs = (0 until minOf(arr.length(), 40)).map { arr.getJSONObject(it) }.sortedBy { o ->
                    val r = o.optInt("height", 1).toFloat() / maxOf(1, o.optInt("width", 1))
                    if (kind != 0) 0 else if (Prefs.cardShape == 1) (if (r in 0.82f..1.2f) 0 else 1) else (if (r >= 1.28f) 0 else 1)
                }
                for (o in objs) out.add(Opt(o.optString("thumb", o.getString("url")), o.getString("url"), "SteamGridDB"))
            }
        }
        return out
    }

    /** a small preview for the picker (not kept on disk) */
    fun thumb(url: String, h: Int): Bitmap? {
        val b = get(url) ?: return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        if (o.outHeight <= 0) return null
        var s = 1; while (o.outHeight / (s * 2) >= h) s *= 2
        return BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s; inPreferredConfig = Bitmap.Config.RGB_565 })
    }

    // the whole picture you cropped from, and where the frame was on it: "Adjust" opens this again (not the cropped result)
    private fun origFileOf(g: Game, kind: Int) = File(mineFile(g, kind).path + ".orig")
    fun origFile(g: Game, kind: Int): File? = origFileOf(g, kind).takeIf { it.exists() }
    /** frame position on the original: scale / frame width, x / frame width, y / frame height, fit (1/0) */
    fun cropParams(g: Game, kind: Int): FloatArray? = Prefs.p.getString("crop:" + origFileOf(g, kind).name, null)
        ?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 4 }?.toFloatArray()
    fun saveOrig(g: Game, kind: Int, bm: Bitmap?, params: FloatArray) {
        val f = origFileOf(g, kind)
        if (bm != null) {
            val tmp = File(f.path + ".tmp")
            try { tmp.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 94, it) }; if (!tmp.renameTo(f)) tmp.delete() } catch (_: Exception) { tmp.delete() }
        }
        Prefs.p.edit().putString("crop:" + f.name, params.joinToString(",")).apply()
    }
    private fun dropOrig(g: Game, kind: Int) { val f = origFileOf(g, kind); f.delete(); Prefs.p.edit().remove("crop:" + f.name).apply() }

    /** use this picture from now on (kept even when you get all box art again) */
    fun setMine(g: Game, kind: Int, url: String): Boolean {
        val f = mineFile(g, kind)
        if (!save(url, f)) return false
        dropOrig(g, kind)
        if (kind == 0) { if (url.contains("libretro")) marker(f).createNewFile() else marker(f).delete() }
        main.post {
            if (kind == 0) { mem.remove(g.id); accents.remove(g.id); tinies.remove(g.id); missing.remove(g.id) }
            else { heroes.remove(g.id); heroMissing.remove(g.id) }
            onArt?.invoke()
        }
        return true
    }

    /** the picture used now (your own pick, else the downloaded one), for adjusting it */
    fun currentFile(g: Game, kind: Int): File? {
        val m = mineFile(g, kind); if (m.exists()) return m
        val f = if (kind == 0) file(g) else heroFile(g)
        return if (f.exists()) f else null
    }
    fun download(url: String): ByteArray? = get(url)

    /** your own picture (already cropped to the right shape in ArmPlay's editor), kept like a picked one */
    fun setMineBitmap(g: Game, kind: Int, bm: Bitmap): Boolean {
        val f = mineFile(g, kind)
        val tmp = File(f.path + ".tmp")
        try { tmp.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 92, it) } } catch (_: Exception) { return false }
        if (!tmp.renameTo(f)) { tmp.delete(); return false }
        if (kind == 0) marker(f).delete()
        main.post {
            if (kind == 0) { mem.remove(g.id); accents.remove(g.id); tinies.remove(g.id); missing.remove(g.id); boxScans.remove(g.id) }
            else { heroes.remove(g.id); heroMissing.remove(g.id) }
            onArt?.invoke()
        }
        return true
    }

    /** once: console covers that came from SteamGridDB are fetched again as real box scans (unless you picked one) */
    /** Settings > "Get all box art again": every cover and background downloaded fresh (your own picks are kept) */
    fun redoAll() {
        dir.listFiles()?.filter { it.name.endsWith(".img") || it.name.endsWith(".miss") || it.name.endsWith(".hero") || it.name.endsWith(".img.box") || it.name.startsWith("index_") || it.name.startsWith("lrlist_") }?.forEach { it.delete() }
        mem.evictAll(); heroes.evictAll(); accents.clear(); tinies.clear(); missing.clear(); heroMissing.clear()
    }

    /** once: square covers for Android apps fetched again (square art or the app's own icon, never a tall cover) */
    fun redoAppSquares() {
        dir.listFiles()?.filter { it.name.startsWith("app_") && it.name.contains(".sq.") && (it.name.endsWith(".img") || it.name.endsWith(".miss")) }?.forEach { it.delete() }
        mem.evictAll(); missing.clear()
    }

    fun redoConsoleCovers() {
        dir.listFiles()?.filter { !it.name.startsWith("steam_") && !it.name.startsWith("app_") && (it.name.endsWith(".img") || it.name.endsWith(".miss") || it.name.endsWith(".img.box")) }?.forEach { it.delete() }
        mem.evictAll(); accents.clear(); tinies.clear(); missing.clear()
    }
    fun retryMissing() { missing.clear(); heroMissing.clear(); dir.listFiles()?.filter { it.name.endsWith(".miss") }?.forEach { it.delete() } }

    private fun decode(f: File): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outHeight <= 0) { f.delete(); return null }
        var s = 1; while (o.outHeight / (s * 2) >= targetH) s *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s; inPreferredConfig = Bitmap.Config.RGB_565 })
    }

    private fun average(t: Bitmap): Int {
        var r = 0; var gg = 0; var bb = 0
        for (y in 0 until 6) for (x in 0 until 4) { val c = t.getPixel(x, y); r += Color.red(c); gg += Color.green(c); bb += Color.blue(c) }
        return Color.rgb(r / 24, gg / 24, bb / 24)
    }

    // ---------------- downloading ----------------
    /** height / width of a downloaded picture */
    private fun ratio(f: File): Float {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        return if (o.outWidth > 0) o.outHeight.toFloat() / o.outWidth else 0f
    }
    /** does this picture already have the card's shape? (tall card: clearly taller than wide; square card: about square) */
    private fun fits(f: File) = ratio(f).let { r -> if (Prefs.cardShape == 1) r in 0.82f..1.2f else r >= 1.28f }

    private fun fetch(g: Game, f: File) {
        marker(f).delete()
        val square = Prefs.cardShape == 1
        val ok = when {
            g.system == "steam" -> (!square && (save("https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_600x900_2x.jpg", f)
                    || save("https://cdn.cloudflare.steamstatic.com/steam/apps/${g.steamAppId}/library_600x900.jpg", f)))
                    || sgdb(g, f)
                    || save("https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_600x900_2x.jpg", f)
            // "Game boxes" style: the console's real box scan first (whole box, console banner and all).
            Prefs.boxCovers && Systems.byId(g.system)?.libretro != null && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0 ->
                libretro(g, f).also { if (it) marker(f).createNewFile() } || (Prefs.sgdbKey.isNotEmpty() && sgdb(g, f))
            // default "Artwork" style: SteamGridDB's plain cover art in the card's shape; the box scan only if there's none
            Prefs.sgdbKey.isNotEmpty() && Prefs.p.getString("lrName:${g.id}", null) == null && sgdb(g, f) -> true
            Systems.byId(g.system)?.libretro != null && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0 -> {
                val scan = File(f.path + ".scan")
                val haveScan = libretro(g, scan)
                when {
                    haveScan && fits(scan) -> { marker(f).createNewFile(); scan.renameTo(f) }
                    Prefs.sgdbKey.isNotEmpty() && sgdb(g, f) -> { scan.delete(); true }
                    haveScan -> { marker(f).createNewFile(); scan.renameTo(f) }
                    else -> false
                }
            }
            Prefs.sgdbKey.isNotEmpty() && sgdb(g, f) -> true
            else -> libretro(g, f).also { if (it) marker(f).createNewFile() }
        }
        if (!ok) miss(g).createNewFile()
    }

    private fun get(url: String, auth: String? = null): ByteArray? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "ArmPlay/1.0")
        if (auth != null) c.setRequestProperty("Authorization", "Bearer $auth")
        if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
    } catch (_: Exception) { null }

    private fun save(url: String, f: File): Boolean {
        val b = get(url) ?: return false
        if (b.size < 512) return false
        val tmp = File(f.path + ".tmp"); tmp.writeBytes(b); return tmp.renameTo(f)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ---------------- wide background art (row layout) ----------------
    // Only the selected game's is loaded; at most 3 kept, and they're freed when a game starts.
    private val heroes = object : LruCache<String, Bitmap>(5) {}
    @Volatile private var heroWant: String? = null
    private val heroPending = HashSet<String>()
    private val heroMissing = HashSet<String>()
    private val heroPool = Executors.newSingleThreadExecutor { r -> Thread(r, "hero").apply { priority = Thread.MIN_PRIORITY } }
    private fun heroFile(g: Game) = File(dir, base(g) + ".hero")

    /** the game's wide art, already faded out at the bottom and left like WinPlay's; null if there isn't any (yet) */
    /** the wide art only if it's already loaded (never starts a download) */
    fun heroCached(g: Game): Bitmap? = heroes.get(g.id)
    fun hero(g: Game, w: Int, h: Int, prefetch: Boolean = false): Bitmap? {
        heroes.get(g.id)?.let { return it }
        if (!prefetch) heroWant = g.id
        if (g.id in heroMissing || w <= 0 || h <= 0) return null
        synchronized(heroPending) { if (!heroPending.add(g.id)) return null }
        heroPool.execute {
            try {
                // skipped past already (fast scroll), or a neighbour while the one you're on still isn't ready: not now
                val want = heroWant
                if (!prefetch && want != g.id) return@execute
                if (prefetch && want != null && want != g.id && heroes.get(want) == null) return@execute
                val f = heroFile(g); val miss = File(f.path + ".miss")
                if (!mineFile(g, 1).exists() && !f.exists() && !miss.exists()) {
                    val ok = when {
                        g.system == "steam" -> save("https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_hero.jpg", f)
                                || save("https://cdn.cloudflare.steamstatic.com/steam/apps/${g.steamAppId}/library_hero.jpg", f) || sgdbHero(g, f)
                        else -> sgdbHero(g, f)
                    }
                    if (!ok) miss.createNewFile()
                }
                val mine = mineFile(g, 1)
                val bm = if (mine.exists()) masked(mine, w, h) else if (f.exists()) masked(f, w, h) else null
                main.post { if (bm != null) { heroes.put(g.id, bm); onArt?.invoke() } else heroMissing.add(g.id) }
            } catch (_: Throwable) { main.post { heroMissing.add(g.id) } }
            finally { synchronized(heroPending) { heroPending.remove(g.id) } }
        }
        return null
    }

    private fun sgdbHero(g: Game, f: File): Boolean {
        val key = Prefs.sgdbKey.ifEmpty { return false }
        for (id in sgdbIds(g, key)) {
            val res = get("https://www.steamgriddb.com/api/v2/heroes/game/$id?types=static&nsfw=false", key) ?: continue
            val arr = JSONObject(String(res)).optJSONArray("data") ?: continue
            for (i in 0 until minOf(arr.length(), 3)) if (save(arr.getJSONObject(i).getString("url"), f)) return true
        }
        return false
    }

    /** decode small, crop to fill w x h, then fade: bottom 55% fades out, left side stays at 35% */
    private fun masked(f: File, w: Int, h: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0) { f.delete(); return null }
        var s = 1; while (o.outWidth / (s * 2) >= w) s *= 2
        val src = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        val sc = maxOf(w.toFloat() / src.width, h.toFloat() / src.height)
        val m = android.graphics.Matrix().apply { setScale(sc, sc); postTranslate((w - src.width * sc) / 2, (h - src.height * sc) * 0.3f) }
        c.drawBitmap(src, m, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        src.recycle()
        val p = android.graphics.Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
        p.shader = android.graphics.LinearGradient(0f, h * 0.60f, 0f, h.toFloat(), intArrayOf(0xFFFFFFFF.toInt(), 0xB3FFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.45f, 1f), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        return out
    }

    private fun words(s: String) = java.text.Normalizer.normalize(Scanner.cleanName("$s.x"), java.text.Normalizer.Form.NFD)
        .lowercase().replace("&", "and").split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it != "the" }.toSet()
    private fun similar(a: String, b: String): Double {
        val x = words(a); val y = words(b); if (x.isEmpty() || y.isEmpty()) return 0.0
        return x.intersect(y).size.toDouble() / maxOf(x.size, y.size)
    }

    /** the SteamGridDB game(s) to take art from: the one you picked in Options, or close name matches only
        (so "Amethyst" no longer grabs "Amethyst Hearth") */
    private fun sgdbIds(g: Game, key: String): List<Int> {
        Prefs.p.getInt("sgdbId:${g.id}", 0).takeIf { it > 0 }?.let { return listOf(it) }
        val search = get("https://www.steamgriddb.com/api/v2/search/autocomplete/" + enc(g.name), key) ?: return emptyList()
        val data = JSONObject(String(search)).optJSONArray("data") ?: return emptyList()
        val hits = (0 until data.length()).map { data.getJSONObject(it) }
        val want = norm(g.name)
        return (hits.filter { norm(it.getString("name")) == want } + hits.filter { similar(g.name, it.getString("name")) >= 0.6 })
            .map { it.getInt("id") }.distinct().take(2)
    }

    class Choice(val label: String, val sub: String, val sgdbId: Int = 0, val lrName: String? = null)

    /** Options > "Wrong picture?": everything that matches what you typed (runs off the main thread) */
    fun search(g: Game, term: String): List<Choice> {
        val out = ArrayList<Choice>()
        Systems.byId(g.system)?.libretro?.let { sys ->
            val w = words(term)
            val con = Systems.byId(g.system)?.name ?: ""
            if (w.isNotEmpty()) index(sys)?.filter { words(it).containsAll(w) }?.sortedBy { if (it.contains("(USA")) 0 else 1 }?.take(30)
                ?.forEach { out.add(Choice(it, "$con box art", lrName = it)) }
        }
        val key = Prefs.sgdbKey
        if (key.isNotEmpty()) {
            get("https://www.steamgriddb.com/api/v2/search/autocomplete/" + enc(term), key)?.let { b ->
                val data = JSONObject(String(b)).optJSONArray("data")
                if (data != null) for (i in 0 until data.length()) {
                    val o = data.getJSONObject(i)
                    val yr = o.optLong("release_date", 0).takeIf { it > 0 }?.let { java.util.Calendar.getInstance().apply { timeInMillis = it * 1000 }.get(java.util.Calendar.YEAR) }
                    out.add(Choice(o.getString("name"), "SteamGridDB" + (yr?.let { " \u2022 $it" } ?: ""), sgdbId = o.getInt("id")))
                }
            }
        }
        return out
    }

    /** remember the pick and get new art for it */
    fun choose(g: Game, c: Choice) {
        Prefs.p.edit().apply {
            if (c.sgdbId > 0) putInt("sgdbId:${g.id}", c.sgdbId) else remove("sgdbId:${g.id}")
            if (c.lrName != null) putString("lrName:${g.id}", c.lrName) else remove("lrName:${g.id}")
        }.apply()
        refetch(g)
    }

    private fun sgdb(g: Game, f: File): Boolean {
        val key = Prefs.sgdbKey.ifEmpty { return false }
        if (Prefs.p.getString("lrName:${g.id}", null) != null) return false      // you picked a libretro picture instead
        for (id in sgdbIds(g, key)) {
            // the card's shape first: tall 600x900 (or the smaller tall sizes), or square 512 / 1024
            // Android apps on square cards: square art only (otherwise the app's own icon is used, which is square already)
            val sizes = if (Prefs.cardShape == 1) (if (g.system == "android") listOf("512x512,1024x1024") else listOf("512x512,1024x1024", "600x900,342x482,660x930"))
                        else listOf("600x900", "342x482,660x930")
            for (dims in sizes) {
                val grids = get("https://www.steamgriddb.com/api/v2/grids/game/$id?dimensions=$dims&types=static&nsfw=false", key) ?: continue
                val arr = JSONObject(String(grids)).optJSONArray("data") ?: continue
                for (i in 0 until minOf(arr.length(), 3)) if (save(arr.getJSONObject(i).getString("url"), f)) return true
            }
        }
        return false
    }

    /** libretro thumbnails: exact file name first, then the closest name in that console's list */
    private fun libretro(g: Game, f: File): Boolean {
        val sys = Systems.byId(g.system)?.libretro ?: return false
        val base = File(g.path ?: return false).nameWithoutExtension.removeSuffix(".nkit")
        val safe = { s: String -> s.replace(Regex("""[&*/:`<>?\\|"]"""), "_") }
        val url = { n: String -> "https://thumbnails.libretro.com/${enc(sys)}/Named_Boxarts/${enc(safe(n))}.png" }
        // same pictures, mirrored on GitHub (used if the libretro server doesn't answer)
        val gh = { n: String -> "https://raw.githubusercontent.com/libretro-thumbnails/${sys.replace(" ", "_")}/master/Named_Boxarts/${enc(safe(n))}.png" }
        val grab = { n: String -> save(url(n), f) || save(gh(n), f) }
        Prefs.p.getString("lrName:${g.id}", null)?.let { return grab(it) }
        if (grab(base)) return true
        val names = index(sys) ?: return false
        val want = norm(g.name)
        val best = names.filter { norm(it) == want }.sortedBy { if (it.contains("(USA")) 0 else if (it.contains("(World")) 1 else 2 }.firstOrNull()
            ?: names.filter { want.length > 4 && norm(it).startsWith(want) }.minByOrNull { it.length }
            ?: bestWords(g.name, names)
            ?: return false
        return grab(best)
    }
    private fun norm(s: String) = java.text.Normalizer.normalize(Scanner.cleanName("$s.x"), java.text.Normalizer.Form.NFD)
        .lowercase().replace("&", "and").replace(Regex("[^a-z0-9]"), "")

    /** closest title by shared words (handles "Pokemon - Ultra Sun" vs "Pokémon Ultra Sun") */
    private fun bestWords(name: String, names: List<String>): String? {
        fun words(s: String) = java.text.Normalizer.normalize(Scanner.cleanName("$s.x"), java.text.Normalizer.Form.NFD)
            .lowercase().replace("&", "and").split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it != "the" }.toSet()
        val w = words(name); if (w.isEmpty()) return null
        var best: String? = null; var score = 0.0
        for (n in names) {
            val o = words(n); if (o.isEmpty()) continue
            val common = w.intersect(o).size.toDouble()
            var s = common / maxOf(w.size, o.size)
            if (o.containsAll(w)) s += 0.15          // every word of your title is in it ("LEGO Pirates of the Caribbean" -> "... - The Video Game")
            if (s > score || (s == score && best != null && n.contains("(USA") && !best.contains("(USA"))) { score = s; best = n }
        }
        return if (score >= 0.7) best else null
    }

    /** every box-art title for a console. The libretro server doesn't list its folders, so the list comes from
        the same set on GitHub (one download per console, kept). An empty or failed list isn't kept, so it's tried again. */
    private fun index(sys: String): List<String>? {
        val cache = File(dir, "lrlist_" + sys.replace(Regex("[^A-Za-z0-9]"), "_") + ".txt")
        if (cache.exists() && cache.length() > 0) return cache.readLines()
        val repo = sys.replace(" ", "_")
        var names: List<String> = emptyList()
        for (branch in listOf("master", "main")) {
            val b = get("https://api.github.com/repos/libretro-thumbnails/$repo/git/trees/$branch?recursive=1") ?: continue
            val tree = JSONObject(String(b)).optJSONArray("tree") ?: continue
            names = (0 until tree.length()).map { tree.getJSONObject(it).optString("path") }
                .filter { it.startsWith("Named_Boxarts/") && it.endsWith(".png") }
                .map { it.removePrefix("Named_Boxarts/").removeSuffix(".png") }
            if (names.isNotEmpty()) break
        }
        if (names.isEmpty()) {   // last try: a folder listing, in case the server ever offers one
            get("https://thumbnails.libretro.com/${enc(sys)}/Named_Boxarts/")?.let { html ->
                names = Regex("""href="([^"]+)\.png"""").findAll(String(html)).map { java.net.URLDecoder.decode(it.groupValues[1], "UTF-8") }.toList()
            }
        }
        if (names.isEmpty()) return null
        cache.writeText(names.joinToString("\n"))
        return names
    }
}
