package com.armplay

import kotlin.math.abs

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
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
    private val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "art").apply { priority = Thread.MIN_PRIORITY } }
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

    /** back in ArmPlay: anything that couldn't be fetched while there was no connection is looked for again (what's on disk loads straight back) */
    fun resumed() { main.post { missing.clear(); tallMissing.clear(); spineNone.clear(); spineBgNone.clear(); heroMissing.clear(); onArt?.invoke() } }
    /** let the memory go (a game is starting, or Android asked) */
    fun trim() { mem.evictAll(); heroes.evictAll(); tallMem.evictAll(); spineMem.evictAll(); discMem.evictAll(); spineBgMem.evictAll(); tinies.clear(); caseCols.clear(); LaunchBox.release() }

    private fun base(g: Game) = g.id.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(120)
    // the card shape in force on this thread: the picture-getting code asks for the tall box art on purpose in tall() below
    private val shape = ThreadLocal<Boolean?>()
    private fun isSq(): Boolean = shape.get() ?: (Prefs.cardShape == 1)
    private fun file(g: Game) = File(dir, base(g) + (if (isSq()) ".sq" else "") + (if (Prefs.boxCovers) ".bx" else "") + ".img")
    /** the card shape changed: forget the pictures in memory (the files for both shapes stay on disk) */
    fun shapeChanged() { tallMem.evictAll(); tallMissing.clear(); mem.evictAll(); accents.clear(); tinies.clear(); missing.clear() }
    private fun miss(g: Game) = File(dir, file(g).name + ".miss")

    fun accent(g: Game): Int? = accents[g.id]
    fun tiny(g: Game): Bitmap? = tinies[g.id]
    private val boxScans = HashSet<String>()
    /** true when the cover is the console's real box scan (it already has its own console banner) */
    fun isBoxScan(g: Game) = g.id in boxScans
    private fun marker(f: File) = File(f.path + ".box")

    /** the cover if it's ready; otherwise starts getting it and calls onArt when it is */
    /** the cover is loaded, or known to be missing (so there's nothing to wait for) */
    fun coverKnown(g: Game) = mem.get(g.id) != null || g.id in missing
    fun cover(g: Game): Bitmap? {
        if (g.system == "pc") return null                    // My PC: drawn with the Moonlight icon, no download
        mem.get(g.id)?.let { return it }
        if (g.id in missing) return null
        synchronized(pending) { if (!pending.add(g.id)) return null }
        pool.execute {
            offline.set(false)
            try {
                val f = file(g)
                val mine = mineFile(g, 0)
                if (!mine.exists() && !f.exists() && !miss(g).exists()) fetch(g, f)
                // "Game boxes" style, but the picture is the plain cover art (the box scan couldn't be fetched when it was first looked for: the
                // libretro server or GitHub's list didn't answer): the real box scan is looked for again, now and then at most every 6 hours
                val lr = Systems.byId(g.system)?.libretro
                if (Prefs.boxCovers && lr != null && !Prefs.p.getBoolean("artRetry6c:${g.id}", false)) {          // (as for the case front: an older SteamGridDB stand-in looks now)
                    Prefs.p.edit().putBoolean("artRetry6c:${g.id}", true).apply()
                    if (f.exists() && !marker(f).exists()) File(f.path + ".standin").let { try { it.createNewFile(); it.setLastModified(0L) } catch (_: Exception) { } }
                }
                if (Prefs.boxCovers && lr != null && !mine.exists() && f.exists() && !marker(f).exists()
                    && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0 && Prefs.p.getString("lrName:${g.id}", null) == null) {
                    val again = File(f.path + ".standin")
                    if (!again.exists() || System.currentTimeMillis() - again.lastModified() > 6 * 3600_000L) {
                        try { again.createNewFile(); again.setLastModified(System.currentTimeMillis()) } catch (_: Exception) { }
                        val tmp = File(f.path + ".retry")
                        if (libretro(g, tmp) && tmp.renameTo(f)) { marker(f).createNewFile(); again.delete() } else tmp.delete()
                    }
                }
                val used = if (mine.exists()) mine else f
                var bm = if (used.exists()) decode(used) else null
                // square cards from a tall picture (and not a box scan, and not one you cropped yourself): the square from the upper part, where the title and characters usually are
                if (bm != null && Prefs.cardShape == 1 && used === f && !marker(used).exists() && bm.height >= bm.width * 1.28f) {
                    val side = bm.width; val y0 = ((bm.height - side) * 0.3f).toInt().coerceIn(0, bm.height - side)
                    bm = Bitmap.createBitmap(bm, 0, y0, side, side)
                }
                val fin = bm
                if (fin != null) {
                    val t = Bitmap.createScaledBitmap(fin, 4, 6, true).copy(Bitmap.Config.ARGB_8888, false)
                    val a = average(t)
                    val box = marker(used).exists()
                    main.post { mem.put(g.id, fin); accents[g.id] = a; tinies[g.id] = t; if (box) boxScans.add(g.id) else boxScans.remove(g.id); onArt?.invoke(); Screens.poke() }
                } else main.post { missing.add(g.id) }
            } catch (_: Throwable) {
            } finally { synchronized(pending) { pending.remove(g.id) } }
        }
        return null
    }

    // ---------------- the tall box art, even when the cards are square (the front of a case you pulled off the shelf) ----------------
    // (as much as a sixth of what ArmPlay may use, up to 96 MB: a whole shelf of fronts stays loaded, so scrolling back never shows a front loading in again)
    private val tallMem = object : LruCache<String, Bitmap>(minOf(96 * 1024, (Runtime.getRuntime().maxMemory() / 1024 / 6).toInt()).coerceAtLeast(30 * 1024)) { override fun sizeOf(k: String, b: Bitmap) = b.byteCount / 1024 }      // by size (~30 MB): a screen of angled cases needs a few dozen fronts at once, and one dropping out and reloading every frame is what made them flicker
    private val tallPending = HashSet<String>(); private val tallMissing = HashSet<String>()
    /** true once the real case front (not just the square cover standing in) is loaded */
    fun tallReady(g: Game) = tallMem.get(g.id) != null
    fun tallRatio(g: Game): Float? = tallMem.get(g.id)?.let { it.width.toFloat() / it.height }
    fun tall(g: Game): Bitmap? {
        if (g.system == "pc") {          // My PC: your own picture if you picked one, else ArmPlay's own PC art
            tallMem.get(g.id)?.let { return it }
            val mine = mineFile(g, 0)
            val bm = (if (mine.exists()) decode(mine) else null) ?: pcArt()
            tallMem.put(g.id, bm); return bm
        }
        tallMem.get(g.id)?.let { return it }
        if (g.id in tallMissing) return cover(g)
        synchronized(tallPending) { if (!tallPending.add(g.id)) return cover(g) }
        spinePool.execute {
            offline.set(false)
            try {
                shape.set(false)
                // the front of the case: your own pick, else the console's real box scan (it has the console's banner and logo on it),
                // else the plain tall cover art
                val mine = mineFile(g, 0)
                val cf = File(dir, base(g) + ".case.img"); val cm = File(cf.path + ".miss")
                // GameTDB can now find a game by its name when the file has no readable ID: games it gave up on before look once more
                if (!Prefs.p.getBoolean("artRetry3:${g.id}", false)) {
                    File(dir, base(g) + ".wrap.miss").delete(); spineNone.remove(g.id); Prefs.p.edit().putBoolean("artRetry3:${g.id}", true).apply()
                }
                // games that found nothing earlier (before the Steam sources, or while the network or GitHub's list was unavailable): ask once more (remembered per game, so it's only once)
                // PC games now have more places to find a front: one more look for those that found none
                if (cm.exists() && g.system == "steam" && !Prefs.p.getBoolean("artRetry4:${g.id}", false)) { cm.delete(); Prefs.p.edit().putBoolean("artRetry4:${g.id}", true).apply() }
                if (cm.exists() && !Prefs.p.getBoolean("artRetry2:${g.id}", false)) {
                    cm.delete(); miss(g).delete(); Prefs.p.edit().putBoolean("artRetry2:${g.id}", true).apply()
                }
                // fronts cut from GameTDB's wraparound before the spine's edges were looked for (they could keep a strip of the spine): cut again, once
                if (!mine.exists() && g.system == "gc" && GameTdb.supports(g) && File(dir, base(g) + ".wrap.done").exists() && !Prefs.p.getBoolean("artRetry9:${g.id}", false)) {
                    Prefs.p.edit().putBoolean("artRetry9:${g.id}", true).apply()
                    File(dir, base(g) + ".wrap.done").delete(); cf.delete(); spineFile(g).delete(); spineMem.remove(g.id); spineNone.remove(g.id)
                }
                // GameTDB's art wins over an older cover cached before it existed (asked once per game: .wrap.done / .wrap.miss record the answer)
                if (!mine.exists() && GameTdb.supports(g) && !File(dir, base(g) + ".wrap.done").exists() && !File(dir, base(g) + ".wrap.miss").exists()) ensureWrap(g)
                // a case front that's only a stand-in (the plain tall cover art, because the console's box scan couldn't be fetched at that
                // moment: the libretro server or GitHub's list didn't answer): the real box scan is looked for again, at most every 6 hours
                val standIn = File(cf.path + ".standin")
                // fronts made before this check: one that's a copy of the plain cover art (same file) counts as a stand-in, looked at once now
                if (!Prefs.p.getBoolean("artRetry5:${g.id}", false)) {
                    Prefs.p.edit().putBoolean("artRetry5:${g.id}", true).apply()
                    val f0 = file(g)
                    if (!mine.exists() && cf.exists() && f0.exists() && f0.length() == cf.length() && !marker(f0).exists() && Systems.byId(g.system)?.libretro != null)
                        try { standIn.createNewFile(); standIn.setLastModified(0L) } catch (_: Exception) { }
                }
                // a front that came from SteamGridDB (its tall artwork), or from nowhere recorded, isn't the box: for a console with box
                // scans, it's a stand-in too (Donkey Kong Country kept one: it came by another way than the copy above). Checked once per game
                if (!Prefs.p.getBoolean("artRetry6:${g.id}", false)) {
                    Prefs.p.edit().putBoolean("artRetry6:${g.id}", true).apply()
                    val src = Prefs.p.getString("src:${cf.name}", null)
                    if (!mine.exists() && cf.exists() && Systems.byId(g.system)?.libretro != null && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0
                        && (src == null || "steamgriddb" in src) && !File(dir, base(g) + ".digital.done").exists())
                        try { standIn.createNewFile(); standIn.setLastModified(0L) } catch (_: Exception) { }
                }
                // a front the wrong shape for this console's case (a tall poster for a wide SNES box: it sits small in a blurred frame, as Donkey
                // Kong Country's did) isn't the box either: the console's real box scan is fetched instead, if it's a better fit. Once per game
                if (!Prefs.p.getBoolean("artRetry7b:${g.id}", false)) {
                    val lr7 = Systems.byId(g.system)?.libretro
                    if (!mine.exists() && cf.exists() && lr7 != null && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0 && !shapeFits(cf, g)) {
                        val tmp = File(cf.path + ".retry")
                        val got = libretro(g, tmp, lr7) && shapeOff(tmp, g) < shapeOff(cf, g)
                        if (got && tmp.renameTo(cf)) { standIn.delete(); try { CrashLog.note(App.ctx, "Art: ${g.name}: box scan in place of a front the wrong shape") } catch (_: Throwable) { } }
                        else tmp.delete()
                        Prefs.p.edit().putBoolean("artRetry7b:${g.id}", got || !wasOffline()).apply()          // (offline: tried again next time)
                    } else Prefs.p.edit().putBoolean("artRetry7b:${g.id}", true).apply()
                }
                if (!mine.exists() && cf.exists() && standIn.exists() && System.currentTimeMillis() - standIn.lastModified() > 6 * 3600_000L) {
                    val lr0 = Systems.byId(g.system)?.libretro
                    standIn.setLastModified(System.currentTimeMillis())
                    if (lr0 != null && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0) {
                        val tmp = File(cf.path + ".retry")
                        if (libretro(g, tmp, lr0) && tmp.renameTo(cf)) { standIn.delete(); try { CrashLog.note(App.ctx, "Art: ${g.name}: box scan found (${Prefs.p.getString("lrMatch:${g.id}", "")})") } catch (_: Throwable) { } }
                        else { tmp.delete(); try { CrashLog.note(App.ctx, "Art: ${g.name}: no box scan yet (looks again in 6 hours)") } catch (_: Throwable) { } }
                    } else standIn.delete()
                }
                // nothing found before (no case front at all: the square cover stands in, sitting small in a blurred frame): looked for again
                // now and then, at most every 6 hours, and once straight away after this version (links on GitHub's copy are followed now)
                if (cm.exists() && (!Prefs.p.getBoolean("artRetry8:${g.id}", false) || System.currentTimeMillis() - cm.lastModified() > 6 * 3600_000L)) {
                    Prefs.p.edit().putBoolean("artRetry8:${g.id}", true).apply(); cm.delete(); miss(g).delete()
                }
                if (!mine.exists() && !cf.exists() && !cm.exists()) {
                    // GameTDB's real wraparound art first (front cut out of it; the spine goes to the shelf), then the rest
                    var ok = GameTdb.supports(g) && ensureWrap(g) && cf.exists()
                    val lr = Systems.byId(g.system)?.libretro ?: (if (g.system == "switch") "Nintendo - Nintendo Switch" else null)       // (not every console has a set: a missing one just falls through)
                    if (!ok && LaunchBox.supports(g)) ok = lbFront(g, cf)          // then LaunchBox's front scan
                    if (!ok && lr != null && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0) ok = libretro(g, cf, lr)
                    // an Android game that is also sold on Steam (a port): Steam's tall library art, found by its exact name
                    if (!ok && g.system == "android") ok = steamByName(g, cf)
                    // a PC game with no Steam app id (one added to DroidDeck or GameNative yourself): Steam's store by its name, then SteamGridDB's tall covers
                    if (!ok && g.system == "steam" && g.steamAppId == 0) ok = steamByName(g, cf)
                    if (!ok && g.system == "steam") ok = sgdbTall(g, cf)
                    if (!ok) { val f = file(g); if (!f.exists() && !miss(g).exists()) fetch(g, f); if (f.exists()) ok = try { f.copyTo(cf, true); true } catch (_: Exception) { false }
                        if (ok && lr != null && Prefs.p.getInt("sgdbId:${g.id}", 0) == 0 && !marker(f).exists()) File(cf.path + ".standin").createNewFile() }          // (not the box scan: look again later)
                    if (!ok && !wasOffline()) { cm.createNewFile(); try { CrashLog.note(App.ctx, "Art: ${g.name}: no case front found (${g.path?.let { File(it).name }})") } catch (_: Throwable) { } }          // (no connection: try again next time, rather than giving up on it)
                }
                // a front that shows the case's own plastic round it (a "case inside the case": some "digital" fronts are made that way) while
                // LaunchBox has the plain cover too: the plain cover, which ArmPlay lights and frames itself. Looked at once per game
                if (!mine.exists() && cf.exists() && Cases.of(g.system).plastic && !Prefs.p.getBoolean("artRetry10b:${g.id}", false)) {
                    Prefs.p.edit().putBoolean("artRetry10b:${g.id}", true).apply()
                    if (framed(cf)) {
                        val tmp = File(cf.path + ".lb")
                        if (lbFront(g, tmp) && !framed(tmp) && tmp.renameTo(cf)) { try { CrashLog.note(App.ctx, "Art: ${g.name}: the plain cover in place of a picture of the case") } catch (_: Throwable) { } } else tmp.delete()
                    }
                }
                // a clean digital front (LaunchBox's "reconstructed" one) beats a photographed or scanned box: used when there is one, once
                if (!mine.exists()) LaunchBox.lookup(dir, g)?.digital?.let { d ->
                    val dd = File(dir, base(g) + ".digital.done")
                    if (!dd.exists() && Prefs.p.getBoolean("preferDigital", true)) {
                        val tmp = File(cf.path + ".dl")
                        // (only if it's the case's shape: a front that would sit small in a blurred frame isn't better than the scan)
                        if (save(LaunchBox.url(d), tmp) && (shapeFits(tmp, g) || !cf.exists()) && !(framed(tmp) && cf.exists() && !framed(cf)) && tmp.renameTo(cf)) { dd.createNewFile(); cm.delete() } else { tmp.delete(); dd.createNewFile() }
                    }
                }
                val used = if (mine.exists()) mine else cf
                val raw0 = if (used.exists()) decode(used) else null
                val bm = raw0?.let { if (used !== mine && Cases.of(g.system).plastic) trimCaseFront(it, g.system) else it }
                if (raw0 != null && bm != null && used !== mine && Cases.of(g.system).plastic && checked.add(g.id)) {
                    val fr = framed(raw0)
                    val cz = Cases.of(g.system); val off = kotlin.math.abs(raw0.width.toFloat() / raw0.height - cz.w / cz.h) / (cz.w / cz.h)
                    if (fr || off > 0.05f || bm.width != raw0.width || bm.height != raw0.height) try {
                        val src = Prefs.p.getString("src:${cf.name}", null)?.let { java.net.URL(it).host } ?: "?"
                        CrashLog.note(App.ctx, "Art: ${g.name}: ${raw0.width}x${raw0.height} from $src${if (fr) ", a picture of the case" else ""}, shown ${bm.width}x${bm.height} (case ${"%.2f".format(cz.w / cz.h)}, alpha ${raw0.hasAlpha()})")
                    } catch (_: Throwable) { }
                }          // (a cardboard box is printed edge to edge: nothing to cut)
                if (bm != null) main.post { tallMem.put(g.id, bm); spineBgMem.remove(g.id); spineBgNone.remove(g.id); onArt?.invoke(); Screens.poke() } else main.post { tallMissing.add(g.id) }          // (the Android spine follows the front)
            } catch (_: Throwable) {
            } finally { shape.remove(); synchronized(tallPending) { tallPending.remove(g.id) } }
        }
        return cover(g)
    }

    /** My PC's spine: the same deep blue as its cover, the little computer near the top, and its name down it */
    private var pcSpineBm: Bitmap? = null
    fun pcSpine(): Bitmap {
        pcSpineBm?.let { return it }
        val w = 64; val h = 640
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(0xFF2B3F7A.toInt(), 0xFF16204A.toInt(), 0xFF0C1230.toInt()), floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p); p.shader = null
        // the little computer
        p.color = Color.WHITE
        c.drawRoundRect(android.graphics.RectF(12f, 26f, 52f, 54f), 5f, 5f, p)
        p.color = 0xFF4F8DFF.toInt(); c.drawRoundRect(android.graphics.RectF(16f, 30f, 48f, 50f), 2f, 2f, p)
        p.color = Color.WHITE; c.drawRect(29f, 54f, 35f, 61f, p); c.drawRoundRect(android.graphics.RectF(21f, 60f, 43f, 64f), 2f, 2f, p)
        // its name, reading down the spine
        p.textSize = 30f; p.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        c.save(); c.translate(w / 2f - 10f, 96f); c.rotate(90f); c.drawText("My PC", 0f, 0f, p); c.restore()
        pcSpineBm = b; return b
    }
    /** ArmPlay's own cover for My PC: a computer screen with a stand, in white, on deep blue, and its name under it */
    private var pcArtBm: Bitmap? = null
    fun pcArt(): Bitmap {
        pcArtBm?.let { return it }
        val w = 600; val h = 900
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(0xFF2B3F7A.toInt(), 0xFF16204A.toInt(), 0xFF0C1230.toInt()), floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p); p.shader = null
        // a soft glow behind the screen
        p.shader = android.graphics.RadialGradient(w / 2f, 360f, 300f, 0x553C7BFF, 0x003C7BFF, android.graphics.Shader.TileMode.CLAMP); c.drawCircle(w / 2f, 360f, 300f, p); p.shader = null
        // the screen: a white frame, a lit glass inside
        val sx = 130f; val sy = 230f; val sw = 340f; val sh = 230f
        p.color = Color.WHITE; c.drawRoundRect(android.graphics.RectF(sx, sy, sx + sw, sy + sh), 26f, 26f, p)
        p.shader = android.graphics.LinearGradient(0f, sy, 0f, sy + sh, 0xFF4F8DFF.toInt(), 0xFF2A4FC0.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRoundRect(android.graphics.RectF(sx + 18f, sy + 18f, sx + sw - 18f, sy + sh - 18f), 12f, 12f, p); p.shader = null
        p.color = 0x33FFFFFF; val gl = android.graphics.Path(); gl.moveTo(sx + 18f, sy + 18f); gl.lineTo(sx + sw * 0.55f, sy + 18f); gl.lineTo(sx + sw * 0.3f, sy + sh - 18f); gl.lineTo(sx + 18f, sy + sh - 18f); gl.close(); c.drawPath(gl, p)
        // the stand
        p.color = Color.WHITE
        c.drawRect(w / 2f - 22f, sy + sh, w / 2f + 22f, sy + sh + 60f, p)
        c.drawRoundRect(android.graphics.RectF(w / 2f - 95f, sy + sh + 56f, w / 2f + 95f, sy + sh + 78f), 11f, 11f, p)
        // its name
        p.textAlign = android.graphics.Paint.Align.CENTER; p.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        p.textSize = 92f; c.drawText("My PC", w / 2f, 700f, p)
        p.textSize = 34f; p.color = 0xB3FFFFFF.toInt(); p.typeface = android.graphics.Typeface.DEFAULT; c.drawText("Play your computer\u2019s games", w / 2f, 760f, p)
        pcArtBm = b; return b
    }

    // ---------------- real spines + fronts from GameTDB's wraparound art ----------------
    private val spinePool = Executors.newFixedThreadPool(3) { r -> Thread(r, "spine").apply { priority = Thread.MIN_PRIORITY } }
    private val spineMem = LruCache<String, Bitmap>(160)
    private val spinePending = HashSet<String>(); private val spineNone = HashSet<String>()
    private val wrapLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun spineFile(g: Game) = File(dir, base(g) + ".spine.img")

    /** the game's real spine, if GameTDB has one (fetched in the background; null until it arrives, and for Switch, which keeps the drawn spines) */
    fun spine(g: Game): Bitmap? {
        spineMem.get(g.id)?.let { return it }
        if (g.id in spineNone) return null
        if (File(dir, base(g) + ".spine.gen").exists()) { spineNone.add(g.id); return null }          // you chose the generated spine
        synchronized(spinePending) { if (!spinePending.add(g.id)) return null }
        spinePool.execute {
            var bm: Bitmap? = null
            try {
                bm = mySpine(g)          // yours first: one you picked, or one in ArmPlay/custom_spines named after the game
                if (bm == null && GameTdb.supports(g) && ensureWrap(g)) { val f = spineFile(g); if (f.exists()) bm = BitmapFactory.decodeFile(f.path) }
                // a cardboard box has two narrow sides: the title spine, and the plain one with the small legal print. A spine picture that turns out
                // to be the legal side is passed over (the next source is tried, else the generated spine)
                val card = !Cases.of(g.system).plastic
                // a found spine must be roughly the case's own shape: one that would have to be stretched (much wider or thinner than this case's spine) is passed over
                val cz = Cases.of(g.system); val fz = Cases.frame(g.system); val want = cz.d / (cz.h - fz[1] - fz[3])
                fun fits(b: Bitmap) = (b.width.toFloat() / b.height / want) in 0.6f..1.65f
                if (bm == null) bm = lbSpine(g)?.takeUnless { (card && legalSide(it)) || !fits(it) }          // no GameTDB spine: LaunchBox's pre-cut one
                // then a sleeve from The Cover Project, its spine cut out (not for Steam games: those are home-made PC DVD sleeves, and cut badly)
                if (bm == null && g.system != "steam") bm = tcpSpine(g)?.takeUnless { (card && legalSide(it)) || !fits(it) }
                if (bm != null && spineTrim(g)) bm = cutEnds(bm!!, g)          // a spine picture that has the case's plastic ends in it: those come off
            } catch (_: Throwable) {
            } finally {
                main.post {
                    if (bm != null) { spineMem.put(g.id, bm!!); onArt?.invoke(); Screens.poke() } else spineNone.add(g.id)
                    synchronized(spinePending) { spinePending.remove(g.id) }
                }
            }
        }
        return null
    }

    // ---------------- Android spines: the game's wide background art (no title text on it) behind the generated spine ----------------
    private val spineBgMem = LruCache<String, Bitmap>(40); private val spineBgPending = HashSet<String>(); private val spineBgNone = HashSet<String>()
    fun spineBg(g: Game): Bitmap? {
        spineBgMem.get(g.id)?.let { return it }
        if (g.id in spineBgNone) return null
        synchronized(spineBgPending) { if (!spineBgPending.add(g.id)) return null }
        spinePool.execute {
            var bm: Bitmap? = null
            try {
                fun soft(full: Bitmap, div: Int): Bitmap {          // a strong, smooth blur: shrunk right down, then grown back in two steps (no blocky edges)
                    val sw2 = maxOf(3, full.width / div); val sh2 = maxOf(3, full.height / div)
                    val tiny = Bitmap.createScaledBitmap(full, sw2, sh2, true)
                    val mid = Bitmap.createScaledBitmap(tiny, sw2 * 4, sh2 * 4, true)
                    return Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(mid, sw2 * 2, sh2 * 2, true), maxOf(6, full.width / 2), maxOf(6, full.height / 2), true)
                }
                fun load(f: File, maxH: Int): Bitmap? {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
                    if (o.outHeight <= 0) return null
                    var sm = 1; while (o.outHeight / (sm * 2) >= maxH) sm *= 2
                    return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sm })
                }
                // 1. the very picture on the case's front (so the spine always matches it): its calmest upright stretch, the part with the least lettering, blurred
                val front = tallMem.get(g.id) ?: listOf(mineFile(g, 0), File(dir, base(g) + ".case.img")).firstOrNull { it.exists() }?.let { load(it, 600) }
                if (front != null) bm = soft(quietStrip(front), 20)
                // 2. no picture on the front yet: the game's wide background art
                if (bm == null) {
                    val hf = heroFile(g); val miss = File(hf.path + ".miss")
                    if (!hf.exists() && !mineFile(g, 1).exists() && !miss.exists()) {
                        val id = Prefs.p.getInt("steamGuess:${g.id}", 0)
                        val ok = (id > 0 && (save("https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$id/library_hero.jpg", hf)
                                || save("https://cdn.cloudflare.steamstatic.com/steam/apps/$id/library_hero.jpg", hf))) || sgdbHero(g, hf)
                        if (!ok) miss.createNewFile()
                    }
                    listOf(mineFile(g, 1), hf).firstOrNull { it.exists() }?.let { f -> bm = load(f, 400)?.let { soft(it, 30) } }
                }
                // 4. the app's icon, heavily blurred: at least it carries its colours
                if (bm == null) {
                    val cf = file(g)
                    val ic = if (cf.exists()) BitmapFactory.decodeFile(cf.path) else null
                    if (ic != null) bm = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(ic, 6, 18, true), 60, 180, true)
                }
            } catch (_: Throwable) { }
            main.post {
                if (bm != null) { spineBgMem.put(g.id, bm!!); onArt?.invoke(); Screens.poke() } else spineBgNone.add(g.id)
                synchronized(spineBgPending) { spineBgPending.remove(g.id) }
            }
        }
        return null
    }

    /** the narrow upright stretch of a picture with the least fine detail in it (lettering is all edges; open artwork is smooth) */
    private fun quietStrip(b: Bitmap): Bitmap {
        val sw = 48; val sh = maxOf(16, (48f * b.height / b.width).toInt().coerceAtMost(200))
        val s = Bitmap.createScaledBitmap(b, sw, sh, true)
        val px = IntArray(sw * sh); s.getPixels(px, 0, sw, 0, 0, sw, sh)
        fun lum(p: Int) = ((p shr 16 and 255) + (p shr 8 and 255) + (p and 255)) / 3
        val col = FloatArray(sw)
        for (y in 1 until sh) for (x in 1 until sw) { val l = lum(px[y * sw + x]); col[x] += (kotlin.math.abs(l - lum(px[y * sw + x - 1])) + kotlin.math.abs(l - lum(px[(y - 1) * sw + x]))).toFloat() }
        val win = 8; var best = 0; var bestE = Float.MAX_VALUE
        for (x0 in 1..sw - win) { var e = 0f; for (x in x0 until x0 + win) e += col[x]; if (e < bestE) { bestE = e; best = x0 } }
        val fx = (best.toFloat() / sw * b.width).toInt(); val fw = maxOf(2, (win.toFloat() / sw * b.width).toInt())
        return try { Bitmap.createBitmap(b, fx.coerceIn(0, b.width - fw), 0, fw.coerceAtMost(b.width), b.height) } catch (_: Exception) { b }
    }

    // ---------------- a special edition's own case colour (New Super Mario Bros. Wii came in a red case, say) ----------------
    private val caseCols = HashMap<String, Pair<Bitmap, Int?>>()
    /** the colour of this game's case plastic, if it isn't the console's usual one: yours (Customize > Case colour), else worked out
        from its real spine: a Wii spine is normally white at the top; a strongly coloured one means the case is that colour too */
    fun caseColor(g: Game): Int? {
        val mine = Prefs.p.getInt("caseColor:${g.id}", -1)
        if (mine == 0) return null                          // you chose the console's usual colour
        if (mine != -1) return mine
        if (g.system != "wii") return null
        val sp = spineMem.get(g.id) ?: return null
        caseCols[g.id]?.let { if (it.first === sp) return it.second }
        var col: Int? = null
        try {
            val h = sp.height; val w = sp.width; val y1 = (h * 0.08f).toInt().coerceAtLeast(2)
            var n = 0; var sat = 0; var r = 0L; var gg = 0L; var b = 0L
            val row = IntArray(w)
            for (y in 0 until y1) { sp.getPixels(row, 0, w, 0, y, w, 1); for (x in w / 6 until w - w / 6) {
                val p = row[x]; val pr = p shr 16 and 255; val pg = p shr 8 and 255; val pb = p and 255; n++
                if (maxOf(pr, pg, pb) - minOf(pr, pg, pb) > 90) { sat++; r += pr; gg += pg; b += pb }
            } }
            if (n > 0 && sat > n * 0.6f) col = android.graphics.Color.rgb((r / sat).toInt(), (gg / sat).toInt(), (b / sat).toInt())
        } catch (_: Throwable) { }
        caseCols[g.id] = sp to col
        return col
    }
    fun caseColorPref(g: Game) = Prefs.p.getInt("caseColor:${g.id}", -1)
    fun setCaseColor(g: Game, v: Int) { Prefs.p.edit().putInt("caseColor:${g.id}", v).apply(); onArt?.invoke(); Screens.poke() }

    // ---------------- your own spines: picked in Options, or dropped in ArmPlay/custom_spines ----------------
    private fun mySpineFile(g: Game) = File(dir, base(g) + ".spine.mine")
    val customSpineDir: File get() = File(android.os.Environment.getExternalStorageDirectory(), "ArmPlay/custom_spines")
    fun hasMySpine(g: Game) = mySpineFile(g).exists() || File(dir, base(g) + ".spine.gen").exists()
    fun setMySpine(g: Game, src: Bitmap): Boolean = try {
        val k = (640f / src.height).coerceAtMost(1f)
        val bm = if (k < 1f) Bitmap.createScaledBitmap(src, maxOf(1, (src.width * k).toInt()), 640, true) else src
        mySpineFile(g).outputStream().use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Prefs.p.edit().putBoolean("customS:${g.id}", true).remove("pickS:${g.id}").apply()
        spineMem.put(g.id, bm); spineNone.remove(g.id); onArt?.invoke(); Screens.poke(); true
    } catch (_: Throwable) { false }
    fun clearMySpine(g: Game) { Prefs.p.edit().remove("pickS:${g.id}").remove("customS:${g.id}").apply(); mySpineFile(g).delete(); File(dir, base(g) + ".spine.gen").delete(); spineMem.remove(g.id); spineNone.remove(g.id); onArt?.invoke(); Screens.poke() }
    /** your picked spine, else a picture in the custom_spines folder whose name is the game's (or its file's) name */
    private fun mySpine(g: Game): Bitmap? {
        var f: File? = mySpineFile(g).takeIf { it.exists() }
        if (f == null) try {
            val d = customSpineDir; if (!d.exists()) d.mkdirs()
            val want = LaunchBox.norm(g.name); val file = g.path?.let { File(it).nameWithoutExtension }
            f = d.listFiles()?.firstOrNull { x ->
                val e = x.extension.lowercase(); (e == "png" || e == "jpg" || e == "jpeg" || e == "webp") &&
                    (LaunchBox.norm(x.nameWithoutExtension) == want || (file != null && x.nameWithoutExtension.equals(file, true)))
            }
        } catch (_: Throwable) { }
        f ?: return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
        if (o.outHeight <= 0) return null
        var sm = 1; while (o.outHeight / (sm * 2) >= 640) sm *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sm })
    }

    // ---------------- The Cover Project: full sleeves, spine cut out of the middle ----------------
    private fun tcpSpine(g: Game): Bitmap? {
        if (!CoverProject.supports(g)) return null
        val f = File(dir, base(g) + ".tcpspine.img"); val none = File(dir, base(g) + ".tcp.miss")
        if (!f.exists() && !none.exists()) {
            val ids = CoverProject.coverIds(g) ?: return null           // offline: ask again next time
            var ok = false
            for (id in ids) { if (spineFromUrl(g, CoverProject.url(id), f)) { ok = true; break } }
            if (!ok) none.createNewFile()
        }
        return if (f.exists()) decodeSpine(f) else null
    }
    private fun decodeSpine(f: File): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
        if (o.outHeight <= 0) { f.delete(); return null }
        var sm = 1; while (o.outHeight / (sm * 2) >= 640) sm *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sm })
    }
    private fun bytesOf(url: String): ByteArray? = if (url.startsWith("file://")) try { File(url.removePrefix("file://")).readBytes() } catch (_: Exception) { null } else get(url)
    /** a picture into a spine: a whole sleeve / wraparound gets its spine cut out of the middle; a tall thin one is a spine already */
    private fun spineFromUrl(g: Game, url: String, out: File): Boolean {
        val b = bytesOf(url) ?: return false
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(b, 0, b.size, o)
        if (o.outHeight <= 0) return false
        var sm = 1; while (o.outHeight / (sm * 2) >= 1200) sm *= 2
        val bm = BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = sm }) ?: return false
        val sp = if (bm.width.toFloat() / bm.height >= 1.3f) GameTdb.slice(bm, g.system).spine else if (bm.width.toFloat() / bm.height < 0.35f) bm else null
        sp ?: return false
        val k = (640f / sp.height).coerceAtMost(1f)
        val s2 = if (k < 1f) Bitmap.createScaledBitmap(sp, maxOf(1, (sp.width * k).toInt()), 640, true) else sp
        return try { out.outputStream().use { s2.compress(Bitmap.CompressFormat.PNG, 100, it) }; true } catch (_: Exception) { false }
    }

    /** every spine you could choose for this game (runs off the main thread): yours in custom_spines, LaunchBox's, GameTDB's wraps, The Cover Project's sleeves, and the generated one */
    fun spineOptions(g: Game): List<Opt> {
        val (mine, tdb, tcp) = par(
            {   // your folder, and LaunchBox's (both already on the phone)
                val out = ArrayList<Opt>()
                try {
                    val want = LaunchBox.norm(g.name)
                    customSpineDir.listFiles()?.filter { x -> x.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp") && LaunchBox.norm(x.nameWithoutExtension).contains(want) }
                        ?.forEach { out.add(Opt("file://" + it.path, "file://" + it.path, "Your folder")) }
                } catch (_: Throwable) { }
                LaunchBox.lookup(dir, g)?.spine?.let { val u = LaunchBox.url(it); out.add(Opt(u, u, "LaunchBox")) }
                out
            },
            {   // GameTDB's wraparounds
                val out = ArrayList<Opt>()
                if (GameTdb.supports(g)) GameTdb.keyOf(g, dir)?.let { key ->
                    for (id in key.ids.take(1)) for (r in key.regions.take(2)) for (t in listOf("coverfullHQ", "coverfull")) {
                        val u = "https://art.gametdb.com/${key.platform}/$t/$r/$id.png"; out.add(Opt(u, u, "GameTDB"))
                    }
                }
                out
            },
            {   // The Cover Project's sleeves
                if (CoverProject.supports(g)) CoverProject.coverIds(g, 4).orEmpty().map { Opt(CoverProject.url(it), CoverProject.url(it), "Cover Project") } else emptyList()
            },
        )
        return listOf(Opt("generated:", "generated:", "Generated (blurred cover art)")) + mine + tdb + tcp          // the generated one first: always there to go back to
    }
    /** use this one as the game's spine (a sleeve is cut down to its spine) */
    fun setSpineFrom(g: Game, url: String): Boolean {
        val gen = File(dir, base(g) + ".spine.gen")
        val web = url.startsWith("http")
        Prefs.p.edit().apply { if (web || url == "generated:") putString("pickS:${g.id}", url).remove("customS:${g.id}") else putBoolean("customS:${g.id}", true).remove("pickS:${g.id}") }.apply()          // (a file from your custom_spines folder is shared as a small copy)
        if (url == "generated:") { mySpineFile(g).delete(); gen.createNewFile(); spineMem.remove(g.id); spineNone.add(g.id); main.post { onArt?.invoke(); Screens.poke() }; return true }
        val tmp = File(dir, base(g) + ".spine.pick")
        if (!spineFromUrl(g, url, tmp)) return false
        gen.delete(); tmp.renameTo(mySpineFile(g))
        val bm = decodeSpine(mySpineFile(g)) ?: return false
        main.post { spineMem.put(g.id, bm); spineNone.remove(g.id); onArt?.invoke(); Screens.poke() }
        return true
    }

    /** once per update of the spine sources: games that found no spine before look again (GameTDB by name, LaunchBox, The Cover Project) */
    private fun spineResync() {
        if (Prefs.p.getInt("spineSyncV", 0) >= 6) return
        // (v6: the looser title matching could pick the wrong game: spines and digital fronts found that way are fetched again with the stricter rules)
        dir.listFiles()?.filter { val n = it.name; n.endsWith(".wrap.miss") || n.contains(".lbspine.img") || n.endsWith(".tcpspine.img") || n.endsWith(".tcp.miss") || n.endsWith(".digital.done") }?.forEach { it.delete() }
        spineNone.clear(); spineMem.evictAll(); Prefs.p.edit().putInt("spineSyncV", 6).apply()
    }

    // ---------------- LaunchBox: real spines (and fronts) for the consoles GameTDB doesn't cover ----------------
    private fun lbSpine(g: Game): Bitmap? {
        if (!LaunchBox.supports(g)) return null
        val f = File(dir, base(g) + ".lbspine.img"); val none = File(f.path + ".miss")
        if (!f.exists() && !none.exists()) {
            val hit = LaunchBox.lookup(dir, g)
            if (hit?.spine != null) save(LaunchBox.url(hit.spine), f)          // (a failed download is tried again next time)
            else if (LaunchBox.ready(dir)) none.createNewFile()              // the index is built and has no spine for it
        }
        if (!f.exists()) return null
        return decodeSpine(f)
    }
    /** A "front" that is really a picture of the whole case (Switch, Vita, PS3, Wii...: the case's plastic all round it, often its spine showing down
        the left): cut away the plastic and the spine strip, leaving only the printed cover, which ArmPlay puts in its own case.
        It only counts as a case picture when an even border runs round at least three sides; a plain flat cover is left as it is. */
    /** a picture of a case rather than its cover: the case's plastic as an even band (one colour) along at least three of its edges: the top,
     *  the right and the bottom (the left often carries the spine's printing). Transparent corners (rendered cases are cut out with rounded
     *  corners) and the outermost pixels (shading, antialiasing) are left out */
    private fun framed(f: File): Boolean = try { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 2 })?.let { framed(it) } ?: false } catch (_: Throwable) { false }
    fun framed(b0: Bitmap): Boolean = try {
        val b = opaque(b0)
        val w = b.width; val h = b.height
        if (w < 40 || h < 40) false else {
            val inset = maxOf(2, minOf(w, h) / 120)
            fun line(xs: IntRange, ys: IntRange): IntArray { val out = ArrayList<Int>(); for (y in ys) for (x in xs) { val p = b.getPixel(x, y); if ((p ushr 24) > 200) out.add(p) }; return out.toIntArray() }
            fun band(px: IntArray): Int? {
                if (px.size < 20) return null
                var r = 0L; var g = 0L; var bl = 0L
                for (p in px) { r += p shr 16 and 255; g += p shr 8 and 255; bl += p and 255 }
                val n = px.size; val ar = (r / n).toInt(); val ag = (g / n).toInt(); val ab = (bl / n).toInt()
                var v = 0L; for (p in px) { val dr = (p shr 16 and 255) - ar; val dg = (p shr 8 and 255) - ag; val db = (p and 255) - ab; v += (dr * dr + dg * dg + db * db).toLong() }
                return if (v / n < 650) Color.rgb(ar, ag, ab) else null
            }
            val mx = (w * 0.12f).toInt()..(w * 0.88f).toInt(); val my = (h * 0.12f).toInt()..(h * 0.88f).toInt()
            val top = band(line(mx, inset..inset + 1)); val bot = band(line(mx, h - inset - 2..h - inset - 1)); val right = band(line(w - inset - 2..w - inset - 1, my))
            fun near(x: Int, y: Int) = kotlin.math.abs(Color.red(x) - Color.red(y)) + kotlin.math.abs(Color.green(x) - Color.green(y)) + kotlin.math.abs(Color.blue(x) - Color.blue(y)) < 70
            top != null && bot != null && right != null && near(top, right) && near(bot, right)
        }
    } catch (_: Throwable) { false }
    /** a picture with its see-through edges taken off: fully clear margins, and partly clear ones (a photographed case's clear plastic edge),
     *  in to where the picture is solid: each edge row or column goes while most of it isn't fully opaque (up to 15% from each side) */
    private fun opaque(b: Bitmap): Bitmap = try {
        if (!b.hasAlpha()) b else {
            val w = b.width; val h = b.height; val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
            fun colSolid(x: Int): Boolean { var n = 0; for (y in h / 10 until h - h / 10) if ((px[y * w + x] ushr 24) >= 250) n++; return n > (h * 0.8f) * 0.6f }
            fun rowSolid(y: Int): Boolean { var n = 0; for (x in w / 10 until w - w / 10) if ((px[y * w + x] ushr 24) >= 250) n++; return n > (w * 0.8f) * 0.6f }
            var l = 0; var r = w; var t = 0; var bt = h
            while (l < w * 0.15f && !colSolid(l)) l++
            while (r > w * 0.85f && !colSolid(r - 1)) r--
            while (t < h * 0.15f && !rowSolid(t)) t++
            while (bt > h * 0.85f && !rowSolid(bt - 1)) bt--
            if (l == 0 && t == 0 && r == w && bt == h) b else Bitmap.createBitmap(b, l, t, r - l, bt - t)
        }
    } catch (_: Throwable) { b }
    /** how far a picture's shape is from the console's case front (0: the same; 0.3: 30% off) */
    private val checked = java.util.Collections.synchronizedSet(HashSet<String>())
    private fun shapeOff(f: File, g: Game): Float = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
        val cz = Cases.of(g.system); val want = cz.w / cz.h
        if (o.outWidth <= 0 || o.outHeight <= 0) 9f else kotlin.math.abs(o.outWidth.toFloat() / o.outHeight - want) / want
    } catch (_: Exception) { 9f }
    private fun shapeFits(f: File, g: Game) = shapeOff(f, g) < 0.18f
    fun trimCaseFront(b0: Bitmap, sys: String = ""): Bitmap {
        val b1 = cutSpine(opaque(b0), sys)
        // the usual trim first (a photo of a case, plastic down both sides: as it always was, so what it got right stays right)
        val main = trimPlastic(b1, sys)
        if (main !== b1) return main
        // only when it found nothing: clear plastic photographed over the cover (a paler strip down the right, then across the top and bottom)
        val b2 = clearStrip(b1)?.let { x -> if (x > b1.width * 0.8f) try { Bitmap.createBitmap(b1, 0, 0, x, b1.height) } catch (_: Exception) { b1 } else b1 } ?: b1
        if (b2.width < b1.width || b1.width < b0.width) {
            val t0 = clearBand(b2, true) ?: 0; val bb = clearBand(b2, false) ?: b2.height
            if (t0 > 0 || bb < b2.height) return try { Bitmap.createBitmap(b2, 0, t0, b2.width, bb - t0) } catch (_: Exception) { b2 }
        }
        return b2
    }
    private fun trimPlastic(b: Bitmap, sys: String): Bitmap {
        val w = b.width; val h = b.height; if (w < 40 || h < 40) return b
        val px = IntArray(maxOf(w, h))
        fun col(x: Int): IntArray { b.getPixels(px, 0, 1, x, 0, 1, h); return px.copyOf(h) }
        fun row(y: Int): IntArray { b.getPixels(px, 0, w, 0, y, w, 1); return px.copyOf(w) }
        /** an even line (any colour: white, black, blue or clear plastic): its middle 80% hardly changes */
        fun even(a: IntArray): Boolean {
            var n = 0; var rs = 0f; var gs = 0f; var bs = 0f; var v = 0f
            val from = a.size / 10; val to = a.size - a.size / 10
            for (i in from until to) { val p = a[i]; rs += (p shr 16 and 255); gs += (p shr 8 and 255); bs += (p and 255); n++ }
            rs /= n; gs /= n; bs /= n
            for (i in from until to) { val p = a[i]; val dr = (p shr 16 and 255) - rs; val dg = (p shr 8 and 255) - gs; val db = (p and 255) - bs; v += dr * dr + dg * dg + db * db }
            return v / n < 700f
        }
        /** see-through plastic: a column most of whose pixels are partly transparent (a clear case edge photographed on a clear background) */
        fun clear(a: IntArray): Boolean { val from = a.size / 10; val to = a.size - a.size / 10; var n = 0; for (i in from until to) if ((a[i] ushr 24) < 245) n++; return n > (to - from) * 0.7f }
        // a photo of a whole case has the case's plastic down BOTH long sides (a printed cover never does: its art or banner runs to the edges)
        var l = 0; var r = w
        while (r > w * 0.88f && clear(col(r - 1))) r--          // (clear plastic down the right first: it's never part of the cover)
        val clearR = r
        while (l < w * 0.08f && even(col(l))) l++
        while (r > w * 0.92f && even(col(r - 1))) r--
        if (l == 0 && r == clearR && clearR < w) return try { Bitmap.createBitmap(b, 0, 0, clearR, h) } catch (_: Exception) { b }
        // plastic down the right side but not the left: the left is either the printed cover's own edge, or the case's spine printed down it
        // (a picture of the whole case, spine and all). A clear straight edge near the left (where the spine meets the cover) is the cut;
        // without one, only the strip of plastic on the right goes
        if (l == 0 && r < w) {
            spineEdge(b)?.let { x -> l = x; while (l < w * 0.3f && even(col(l))) l++ }
            if (l == 0) return if (r >= w * 0.9f) try { Bitmap.createBitmap(b, 0, 0, r, h) } catch (_: Exception) { b } else b
        }
        if (l == 0 || r == w) return b                                     // not a picture of a case: left as it is
        // how thick the plastic is in this photo, from its side; the top and bottom are cut by the same plastic, scaled to this console's own case
        // (so a Wii cover's white banner, or a PS3's printed header, which look even too, are never cut into)
        val side = (w - r).toFloat()
        val fz = Cases.frame(sys); val sideMm = if (fz[2] > 0f) fz[2] else 3f
        val tMax = (side * maxOf(fz[1], 2f) / sideMm * 1.35f + 2f).toInt(); val bMax = (side * maxOf(fz[3], 2f) / sideMm * 1.35f + 2f).toInt()
        var t = 0; var bt = h
        while (t < tMax && t < h * 0.12f && even(row(t))) t++
        while (h - bt < bMax && bt > h * 0.88f && even(row(bt - 1))) bt--
        // the spine strip down the left (a band of one colour), then any plastic between it and the cover
        var sl = l; while (sl < w * 0.16f && even(col(sl))) sl++
        l = sl
        if (r - l < w * 0.6f || bt - t < h * 0.6f) return b          // that cut too much: not what we thought it was
        return try { Bitmap.createBitmap(b, l, t, r - l, bt - t) } catch (_: Exception) { b }
    }
    /** a front that still has the case's spine down its left side (a wraparound cover cut a little wide, or a scan of front and spine
     *  together: "a case inside the case", the title printed sideways on a strip at the left). ArmPlay draws the spine itself, so that strip
     *  is cut off: only when the picture is wider than this console's front by about a spine's width, and a clear straight edge runs down
     *  it there (where the spine's printing meets the cover's) */
    /** clear plastic photographed over the right edge of a cover (the file is solid, but that strip is paler and greyer than the cover, and
     *  ends in a straight line): where it starts, as an x in the picture; null if there's no such strip */
    private fun clearStrip(b: Bitmap): Int? = try {
        val sw = 300; val sh = (300f * b.height / b.width).toInt().coerceIn(60, 900)
        val s = Bitmap.createScaledBitmap(b, sw, sh, true)
        val px = IntArray(sw * sh); s.getPixels(px, 0, sw, 0, 0, sw, sh)
        fun d(a: Int, c: Int) = abs((a shr 16 and 255) - (c shr 16 and 255)) + abs((a shr 8 and 255) - (c shr 8 and 255)) + abs((a and 255) - (c and 255))
        fun edge(x: Int): Float { var n = 0; var hit = 0; var y = sh / 10; while (y < sh - sh / 10) { if (d(px[y * sw + x], px[y * sw + x - 2]) > 40) hit++; n++; y += 2 }; return hit.toFloat() / n }
        fun sat(x0: Int, x1: Int): Float { var t = 0f; var n = 0; for (x in x0 until x1) { var y = sh / 10; while (y < sh - sh / 10) { val p = px[y * sw + x]; val r = p shr 16 and 255; val g = p shr 8 and 255; val bl = p and 255; t += (maxOf(r, g, bl) - minOf(r, g, bl)); n++; y += 3 } }; return if (n > 0) t / n else 0f }
        var best = -1; var bestE = 0f
        for (x in (sw * 0.86f).toInt()..(sw - 3)) { val e = edge(x); if (e > bestE) { bestE = e; best = x } }
        var rest = 0f; var rn = 0; for (x in (sw * 0.6f).toInt() until (sw * 0.84f).toInt()) { rest += edge(x); rn++ }
        rest /= rn
        if (best > 0 && bestE >= 0.45f && bestE >= rest * 2.2f && sat(best + 1, sw) < sat((best - 30).coerceAtLeast(0), best - 2) * 0.75f) (best.toFloat() / sw * b.width).toInt() - 1 else null
    } catch (_: Throwable) { null }
    /** the same clear plastic across the top or the bottom (top: true): a pale, grey band at the very edge, ending in a straight line, paler
     *  and less colourful than what's just inside it (a printed header, even a grey one like the PSP's, is darker than the plastic over the
     *  white case). Where the cover starts (top) or ends (bottom), as a y in the picture; null if there's no such band */
    private fun clearBand(b: Bitmap, top: Boolean): Int? = try {
        val sw = 300; val sh = (300f * b.height / b.width).toInt().coerceIn(60, 900)
        val s = Bitmap.createScaledBitmap(b, sw, sh, true)
        val px = IntArray(sw * sh); s.getPixels(px, 0, sw, 0, 0, sw, sh)
        fun d(a: Int, c: Int) = abs((a shr 16 and 255) - (c shr 16 and 255)) + abs((a shr 8 and 255) - (c shr 8 and 255)) + abs((a and 255) - (c and 255))
        fun edge(y: Int): Float { var n = 0; var hit = 0; var x = sw / 10; while (x < sw - sw / 10) { if (d(px[y * sw + x], px[(y - 1) * sw + x]) > 40) hit++; n++; x += 2 }; return hit.toFloat() / n }
        fun lum(y0: Int, y1: Int): Pair<Float, Float> { var l = 0f; var sa = 0f; var n = 0; for (y in y0 until y1) { var x = sw / 10; while (x < sw - sw / 10) { val p = px[y * sw + x]; val r = p shr 16 and 255; val g = p shr 8 and 255; val bl = p and 255; l += (r + g + bl) / 3f; sa += maxOf(r, g, bl) - minOf(r, g, bl); n++; x += 3 } }; return if (n > 0) (l / n) to (sa / n) else 0f to 0f }
        val reach = (sh * 0.06f).toInt().coerceAtLeast(3)
        val ys = if (top) 1..reach else (sh - reach)..(sh - 1)
        var best = -1; var bestE = 0f
        for (y in ys) { val e = edge(y); if (e > bestE) { bestE = e; best = y } }
        if (best < 1 || bestE < 0.55f) null else {
            val out = if (top) lum(0, best) else lum(best, sh); val inn = if (top) lum(best, (best + reach).coerceAtMost(sh)) else lum((best - reach).coerceAtLeast(0), best)
            if (out.first > inn.first + 18f && out.second < inn.second + 6f) (best.toFloat() / sh * b.height).toInt().let { if (top) it + 1 else it - 1 } else null
        }
    } catch (_: Throwable) { null }
    /** a straight vertical edge in the left fifth of a picture (where a case's spine meets its cover), as an x in the picture; null if none is clear */
    private fun spineEdge(b: Bitmap): Int? = try {
        val sw = 300; val sh = (300f * b.height / b.width).toInt().coerceIn(60, 900)
        val s = Bitmap.createScaledBitmap(b, sw, sh, true)
        val px = IntArray(sw * sh); s.getPixels(px, 0, sw, 0, 0, sw, sh)
        fun d(a: Int, c: Int) = abs((a shr 16 and 255) - (c shr 16 and 255)) + abs((a shr 8 and 255) - (c shr 8 and 255)) + abs((a and 255) - (c and 255))
        fun edge(x: Int): Float { var n = 0; var hit = 0; var y = sh / 10; while (y < sh - sh / 10) { if (d(px[y * sw + x], px[y * sw + x - 2]) > 55) hit++; n++; y += 2 }; return hit.toFloat() / n }
        var best = -1; var bestE = 0f
        for (x in 6..(sw / 5)) { val e = edge(x); if (e > bestE) { bestE = e; best = x } }
        var rest = 0f; var rn = 0; for (x in (sw / 5 + 4) until (sw / 5 + 40)) { rest += edge(x); rn++ }
        rest /= rn
        if (best > 0 && bestE >= 0.5f && bestE >= rest * 2.5f) (best.toFloat() / sw * b.width).toInt() + 1 else null
    } catch (_: Throwable) { null }
    private fun cutSpine(b: Bitmap, sys: String): Bitmap = try {
        val cz = Cases.of(sys); val expected = cz.w / cz.h; val actual = b.width.toFloat() / b.height
        val extra = 1f - expected / actual
        if (sys.isEmpty() || actual < expected * 1.04f || extra > 0.3f || b.width < 60) b else {
            val sw = 300; val sh = (300f * b.height / b.width).toInt().coerceIn(60, 900)
            val s = Bitmap.createScaledBitmap(b, sw, sh, true)
            val px = IntArray(sw * sh); s.getPixels(px, 0, sw, 0, 0, sw, sh)
            fun d(a: Int, c: Int) = abs((a shr 16 and 255) - (c shr 16 and 255)) + abs((a shr 8 and 255) - (c shr 8 and 255)) + abs((a and 255) - (c and 255))
            // how straight an edge runs down column x: the share of rows where it changes sharply from the column before it
            fun edge(x: Int): Float { var n = 0; var hit = 0; var y = sh / 20; while (y < sh - sh / 20) { if (d(px[y * sw + x], px[y * sw + x - 2]) > 60) hit++; n++; y += 2 }; return hit.toFloat() / n }
            val lo = (sw * extra * 0.5f).toInt().coerceAtLeast(3); val hi = (sw * extra * 1.6f + 3).toInt().coerceAtMost((sw * 0.3f).toInt())
            var best = -1; var bestE = 0f
            for (x in lo..hi) { val e = edge(x); if (e > bestE) { bestE = e; best = x } }
            var rest = 0f; var rn = 0; for (x in (hi + 3) until minOf(sw - 3, hi + 40)) { rest += edge(x); rn++ }
            rest = if (rn > 0) rest / rn else 1f
            if (best > 0 && bestE >= 0.45f && bestE >= rest * 2.5f) {
                val cut = (best.toFloat() / sw * b.width).toInt() + 1
                Bitmap.createBitmap(b, cut, 0, b.width - cut, b.height)
            } else b
        }
    } catch (_: Throwable) { b }
    /** the legal side of a cardboard box rather than its title spine: mostly plain white or pale card, almost no colour, covered in fine dark print
        (the title spine carries the game's colours and big lettering) */
    fun legalSide(b: Bitmap): Boolean = try {
        val s = Bitmap.createScaledBitmap(b, 24, maxOf(24, (24f * b.height / b.width).toInt().coerceAtMost(400)), true)
        val n = s.width * s.height; val px = IntArray(n); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        var pale = 0; var colour = 0; var dark = 0
        for (p in px) {
            val r = p shr 16 and 255; val g = p shr 8 and 255; val bl = p and 255
            val sat = maxOf(r, g, bl) - minOf(r, g, bl); val l = (r + g + bl) / 3
            if (l > 190 && sat < 40) pale++
            if (sat > 70 && l > 50) colour++
            if (l < 90) dark++
        }
        pale > n * 0.5f && colour < n * 0.15f && dark > n * 0.03f
    } catch (_: Throwable) { false }
    /** "Trim plastic ends" (Customize): this game's spine picture shows the case's own plastic at the top and bottom, which ArmPlay draws itself */
    fun spineTrim(g: Game) = Prefs.p.getBoolean("spineTrim:${g.id}", LaunchBox.norm(g.name) == "supersmashbrosultimate" && g.system == "switch")
    fun setSpineTrim(g: Game, on: Boolean) { Prefs.p.edit().putBoolean("spineTrim:${g.id}", on).apply(); spineMem.remove(g.id); spineNone.remove(g.id); onArt?.invoke(); Screens.poke() }
    /** cut off exactly as much as the case's plastic takes at each end (the same amount ArmPlay draws), so nothing shows twice */
    private fun cutEnds(b: Bitmap, g: Game): Bitmap {
        val cs = Cases.of(g.system); val fr = Cases.frame(g.system)
        val t = (b.height * (fr[1] + 0.6f) / cs.h).toInt(); val bt = (b.height * (fr[3] + 0.6f) / cs.h).toInt()
        if (t + bt >= b.height - 4) return b
        return try { Bitmap.createBitmap(b, 0, t, b.width, b.height - t - bt) } catch (_: Exception) { b }
    }
    /** a spine photographed on its case has the case's plastic at the top and bottom: a plain band, then a clear edge where the printed
        spine starts. Cut those off (ArmPlay draws the case's plastic itself, so it would be there twice). Printed art has no such band and is left alone. */
    fun trimCaps(b: Bitmap): Bitmap {
        val w = b.width; val h = b.height; if (h < 60 || w < 4) return b
        val row = IntArray(w)
        fun stat(y: Int): FloatArray {
            b.getPixels(row, 0, w, 0, y, w, 1)
            var r = 0f; var g = 0f; var bl = 0f; var l2 = 0f
            val x0 = w / 6; val x1 = w - w / 6; val n = (x1 - x0).coerceAtLeast(1)
            for (x in x0 until x1) { val p = row[x]; val rr = (p shr 16 and 255).toFloat(); val gg = (p shr 8 and 255).toFloat(); val bb = (p and 255).toFloat(); r += rr; g += gg; bl += bb; val l = (rr + gg + bb) / 3; l2 += l * l }
            r /= n; g /= n; bl /= n; val lm = (r + g + bl) / 3
            return floatArrayOf(r, g, bl, kotlin.math.sqrt(maxOf(0f, l2 / n - lm * lm)))
        }
        fun near(a: FloatArray, c: FloatArray, t: Float) = kotlin.math.abs(a[0] - c[0]) < t && kotlin.math.abs(a[1] - c[1]) < t && kotlin.math.abs(a[2] - c[2]) < t
        fun band(fromTop: Boolean): Int {
            val y0 = if (fromTop) 0 else h - 1; val dir = if (fromTop) 1 else -1
            val base = stat(y0); if (base[3] > 16) return 0
            var n = 0
            while (n < h * 0.09f) { val s = stat(y0 + dir * n); if (!near(s, base, 18f) || s[3] > 16) break; n++ }
            if (n < h * 0.012f || n >= h * 0.09f) return 0
            val after = stat((y0 + dir * (n + 2)).coerceIn(0, h - 1))
            return if (!near(after, base, 30f)) n else 0          // only with a clear edge after it
        }
        val t = band(true); val bt = band(false)
        if (t == 0 && bt == 0) return b
        return try { Bitmap.createBitmap(b, 0, t, w, h - t - bt) } catch (_: Exception) { b }
    }
    private fun lbFront(g: Game, out: File): Boolean {
        val hit = LaunchBox.lookup(dir, g) ?: return false
        return hit.front != null && save(LaunchBox.url(hit.front), out)
    }
    /** start (or refresh) the LaunchBox index for these games; when it's ready, games that found nothing before look again */
    fun launchBox(ctx: Context, games: List<Game>) {
        spineResync()
        LaunchBox.onReady = {
            main.post {
                for (g in games) if (LaunchBox.lookup(dir, g) != null) {
                    File(dir, base(g) + ".lbspine.img.miss").delete(); File(dir, base(g) + ".case.img.miss").delete()
                    spineNone.remove(g.id); tallMissing.remove(g.id); tallMem.remove(g.id)          // (a clean digital front may be there now)
                } else if (LaunchBox.supports(g)) spineNone.remove(g.id)
                onArt?.invoke(); Screens.poke()
            }
        }
        LaunchBox.refresh(ctx, dir, games)
    }

    /** make sure GameTDB's art for this game is on disk: front in .case.img, spine in .spine.img. Remembers a clean "they don't have it". */
    private fun ensureWrap(g: Game): Boolean = synchronized(wrapLocks.getOrPut(g.id) { Any() }) {
        val b = base(g)
        val cf = File(dir, "$b.case.img"); val sf = spineFile(g)
        val done = File(dir, "$b.wrap.done"); val none = File(dir, "$b.wrap.miss")
        if (none.exists()) return@synchronized false
        if (done.exists() && (cf.exists() || sf.exists())) return@synchronized true
        done.delete()
        val key = GameTdb.keyOf(g, dir) ?: run { none.createNewFile(); return@synchronized false }
        val raw = File(dir, "$b.wrap.raw")
        when (GameTdb.fetch(dir, g, key, raw)) {
            GameTdb.Result.OFFLINE -> return@synchronized false               // no network now: try again next time
            GameTdb.Result.MISSING -> { none.createNewFile(); return@synchronized false }
            GameTdb.Result.FOUND -> { }
        }
        try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(raw.path, o)
            var s = 1; while (o.outHeight / (s * 2) >= 1400) s *= 2
            val src = BitmapFactory.decodeFile(raw.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: run { none.createNewFile(); return@synchronized false }
            val parts = GameTdb.slice(src, g.system)
            File(cf.path + ".tmp").outputStream().use { if (parts.front.hasAlpha()) parts.front.compress(Bitmap.CompressFormat.PNG, 100, it) else parts.front.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            File(cf.path + ".tmp").renameTo(cf); File(cf.path + ".miss").delete()
            parts.spine?.let { sp ->
                val k = 640f / sp.height
                val small = if (k < 1f) Bitmap.createScaledBitmap(sp, (sp.width * k).toInt().coerceAtLeast(2), 640, true) else sp
                File(sf.path + ".tmp").outputStream().use { small.compress(Bitmap.CompressFormat.PNG, 100, it) }
                File(sf.path + ".tmp").renameTo(sf)
            }
            parts.back?.let { bk -> saveBack(g, bk) }
            done.createNewFile(); tallMissing.remove(g.id)
            true
        } catch (_: Throwable) { false } finally { raw.delete() }
    }

    // ---------------- the back of the case (the 3D view turns the case round) ----------------
    private fun backFile(g: Game) = File(dir, base(g) + ".back.img")
    private val backMem = LruCache<String, Bitmap>(4); private val backPending = HashSet<String>(); private val backNone = HashSet<String>()
    private fun saveBack(g: Game, bk: Bitmap) = try {
        val k = (900f / bk.height).coerceAtMost(1f)
        val small = if (k < 1f) Bitmap.createScaledBitmap(bk, maxOf(2, (bk.width * k).toInt()), 900, true) else bk
        val f = backFile(g); File(f.path + ".tmp").outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 90, it) }; File(f.path + ".tmp").renameTo(f)
    } catch (_: Throwable) { false }
    /** the back of the box: from GameTDB's wraparound, LaunchBox's "Box - Back", or The Cover Project's sleeve; null until found (or if none) */
    fun back(g: Game): Bitmap? {
        backMem.get(g.id)?.let { return it }
        if (g.id in backNone || g.system == "pc") return null
        synchronized(backPending) { if (!backPending.add(g.id)) return null }
        spinePool.execute {
            offline.set(false)
            var bm: Bitmap? = null
            try {
                val f = backFile(g)
                fetchBack(g)
                if (f.exists()) bm = BitmapFactory.decodeFile(f.path)
            } catch (_: Throwable) { }
            main.post { if (bm != null) { backMem.put(g.id, bm!!); onArt?.invoke(); Screens.poke() } else backNone.add(g.id); synchronized(backPending) { backPending.remove(g.id) } }
        }
        return null
    }
    /** gets the back's picture onto the phone if it isn't there yet (and nobody has said it doesn't exist). Off the main thread */
    private fun fetchBack(g: Game) {
                val f = backFile(g); val none = File(f.path + ".miss")
                if (!f.exists() && !none.exists()) {
                    var ok = false
                    // GameTDB's wraparound (asked again just for its back when the front and spine were cut from it before backs were kept)
                    if (GameTdb.supports(g)) GameTdb.keyOf(g, dir)?.let { key ->
                        val raw = File(dir, base(g) + ".back.raw")
                        if (GameTdb.fetch(dir, g, key, raw) == GameTdb.Result.FOUND) try {
                            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(raw.path, o)
                            var s = 1; while (o.outHeight / (s * 2) >= 1400) s *= 2
                            BitmapFactory.decodeFile(raw.path, BitmapFactory.Options().apply { inSampleSize = s })?.let { src -> GameTdb.slice(src, g.system).back?.let { saveBack(g, it); ok = f.exists() } }
                        } finally { raw.delete() }
                    }
                    if (!ok) LaunchBox.lookup(dir, g)?.back?.let { ok = save(LaunchBox.url(it), f) }
                    if (!ok && CoverProject.supports(g)) CoverProject.coverIds(g, 1)?.firstOrNull()?.let { id ->
                        get(CoverProject.url(id))?.let { b -> BitmapFactory.decodeByteArray(b, 0, b.size)?.let { src -> GameTdb.slice(src, g.system).back?.let { saveBack(g, it); ok = f.exists() } } }
                    }
                    if (!ok && !wasOffline()) none.createNewFile()
                }
    }
    // every game's back, fetched quietly in the background while ArmPlay is open (one at a time, slowest priority), so turning a case round
    // in the 3D view shows its back straight away instead of it popping in while you look
    private val backQueue = Executors.newSingleThreadExecutor { r -> Thread(r, "backs").apply { priority = Thread.MIN_PRIORITY } }
    private val backQueued = HashSet<String>()
    // every game's cover, spine and case front, fetched in the background once ArmPlay has its list (one game at a time, slowest priority, and
    // only while nothing you're looking at is waiting), so scrolling the library shows them already there instead of loading in as you go
    private val warmQueued = HashSet<String>()
    fun prefetchArt(games: List<Game>) {
        val todo = synchronized(warmQueued) { games.filter { it.system != "pc" && warmQueued.add(it.id) } }
        if (todo.isEmpty()) return
        Thread({
            for (g in todo) try {
                var waited = 0
                while (waited < 200 && synchronized(pending) { pending.size } + synchronized(spinePending) { spinePending.size } + synchronized(tallPending) { tallPending.size } > 1) { Thread.sleep(60); waited++ }
                val done = java.util.concurrent.CountDownLatch(1)
                main.post { try { cover(g); spine(g); if (Prefs.libShelf) tall(g) } catch (_: Throwable) { }; done.countDown() }
                done.await(); Thread.sleep(40)
            } catch (_: Throwable) { }
        }, "art-warm").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }.start()
    }
    fun prefetchBacks(games: List<Game>) {
        for (g in games) {
            if (g.system == "pc" || g.system == "android" || g.system == "steam") continue
            val fresh = synchronized(backQueued) { backQueued.add(g.id) }
            if (!fresh) continue
            backQueue.execute { try { offline.set(false); fetchBack(g); if (wasOffline()) synchronized(backQueued) { backQueued.remove(g.id) } } catch (_: Throwable) { } }
        }
    }

    // ---------------- the disc / cartridge picture (shown when a game is opened) ----------------
    private val discMem = LruCache<String, Bitmap>(3)
    private val discPending = HashSet<String>(); private val discNone = HashSet<String>()
    /** GameTDB's picture of the game's disc or card, if it has one (fetched in the background; null until it arrives) */
    fun disc(g: Game): Bitmap? {
        discMem.get(g.id)?.let { return it }
        if ((!GameTdb.supports(g) && !LaunchBox.supports(g)) || g.id in discNone) return null
        synchronized(discPending) { if (!discPending.add(g.id)) return null }
        spinePool.execute {
            var bm: Bitmap? = null
            try {
                val f = File(dir, base(g) + ".disc.img"); val none = File(f.path + ".miss")
                if (!f.exists() && !none.exists()) {
                    // GameTDB's disc / cartridge picture, else LaunchBox's ("Disc", or a cartridge's "Cart - Front" label)
                    val key = if (GameTdb.supports(g)) GameTdb.keyOf(g, dir) else null
                    val r = if (key != null) GameTdb.fetchDisc(dir, g, key, f) else GameTdb.Result.MISSING
                    if (!f.exists() && r != GameTdb.Result.OFFLINE) LaunchBox.lookup(dir, g)?.disc?.let { save(LaunchBox.url(it), f) }
                    if (!f.exists() && r == GameTdb.Result.MISSING && LaunchBox.ready(dir)) none.createNewFile()
                }
                if (f.exists()) {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
                    var sm = 1; while (o.outHeight / (sm * 2) >= 700) sm *= 2
                    bm = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sm })
                }
            } catch (_: Throwable) {
            } finally {
                main.post {
                    if (bm != null) { discMem.put(g.id, bm!!); onArt?.invoke(); Screens.poke() } else discNone.add(g.id)
                    synchronized(discPending) { discPending.remove(g.id) }
                }
            }
        }
        return null
    }

    fun refetch(g: Game) {
        File(dir, base(g)+".disc.img").delete(); File(dir, base(g)+".disc.img.miss").delete(); discMem.remove(g.id); discNone.remove(g.id)
        spineFile(g).delete(); File(dir, base(g)+".wrap.done").delete(); File(dir, base(g)+".wrap.miss").delete(); File(dir, base(g)+".case.img").delete(); spineMem.remove(g.id); spineNone.remove(g.id)
        // (the case front's own "found nothing" marker too: without this, a game that had no case front never looked again)
        for (x in listOf(".case.img.miss", ".digital.done", ".lbspine.img", ".lbspine.img.miss", ".tcpspine.img", ".tcp.miss", ".spinebg.img", ".spinebg.img.miss")) File(dir, base(g) + x).delete()
        spineBgMem.remove(g.id); spineBgNone.remove(g.id); Prefs.p.edit().remove("steamGuess:${g.id}").apply()
        mineFile(g, 0).delete(); mineFile(g, 1).delete(); dropOrig(g, 0); dropOrig(g, 1)
        tallMem.remove(g.id); tallMissing.remove(g.id)
        file(g).delete(); miss(g).delete(); mem.remove(g.id); accents.remove(g.id); missing.remove(g.id)
        heroFile(g).delete(); File(heroFile(g).path + ".miss").delete(); heroes.remove(g.id); heroMissing.remove(g.id)
    }
    // ---------------- choosing art yourself (Options > Choose cover / Choose background), like WinPlay ----------------
    private fun mineFile(g: Game, kind: Int) = File(dir, base(g) + if (kind == 0) (if (isSq()) ".sq.cover.mine" else ".cover.mine") else ".hero.mine")

    class Opt(val thumb: String, val full: String, val label: String)

    /** every picture you could pick for this game (runs off the main thread) */
    private val optPool = Executors.newFixedThreadPool(6) { r -> Thread(r, "artopts").apply { priority = Thread.MIN_PRIORITY } }
    /** run the lookups side by side (not one after another), each given at most ~9 s, so the picker opens as soon as they're back */
    private fun par(vararg jobs: () -> List<Opt>): List<List<Opt>> {
        val fs = jobs.map { j -> optPool.submit<List<Opt>> { try { j() } catch (_: Throwable) { emptyList() } } }
        val end = System.currentTimeMillis() + 9000
        return fs.map { f -> try { f.get(maxOf(1L, end - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) { f.cancel(true); emptyList() } }
    }

    /** every place pictures come from, each its own job (so the picker can show each as soon as it answers), with where its pictures go in the list */
    private fun optionJobs(g: Game, kind: Int): List<Pair<Int, () -> List<Opt>>> {
        val safe = { s: String -> s.replace(Regex("""[&*/:`<>?\\|"]"""), "_") }
        val lr = Systems.byId(g.system)?.libretro
        val appId = if (g.system == "steam") g.steamAppId else if (g.system == "android") Prefs.p.getInt("steamGuess:${g.id}", 0) else 0
        val jobs = listOf<() -> List<Opt>>(
            {   // Steam's own art
                if (g.system == "steam" && g.steamAppId > 0) {
                    val u = if (kind == 0) "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_600x900_2x.jpg"
                            else "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_hero.jpg"
                    listOf(Opt(u, u, "Steam"))
                } else emptyList()
            },
            {   // LaunchBox's fronts: the clean digital one first, then its box scan
                val h = if (kind == 0) LaunchBox.lookup(dir, g) else null
                listOfNotNull(h?.digital?.let { val u = LaunchBox.url(it); Opt(u, u, "Digital") }, h?.front?.let { val u = LaunchBox.url(it); Opt(u, u, "LaunchBox") })
            },
            {   // the console's real box scans: the closest few titles
                if (kind != 0 || lr == null) emptyList() else index(lr).orEmpty()
                    .map { it to similar(g.name, it) + (if (words(it).containsAll(words(g.name))) 0.15 else 0.0) }
                    .filter { it.second >= 0.5 }.sortedByDescending { it.second }.take(8).map { (n, _) ->
                        val u = "https://thumbnails.libretro.com/${enc(lr)}/Named_Boxarts/${enc(safe(n))}.png"; Opt(u, u, n)
                    }
            },
            {   // screenshots (libretro): good backgrounds, and croppable as covers
                if (lr == null) emptyList() else lrShots(g, lr, "Named_Snaps", "Screenshot", safe)
            },
            {   // title screens (libretro)
                if (lr == null) emptyList() else lrShots(g, lr, "Named_Titles", "Title screen", safe)
            },
            {   // Steam's store screenshots (Steam games, and Android ports found on Steam)
                val out = ArrayList<Opt>()
                if (appId > 0) get("https://store.steampowered.com/api/appdetails?appids=$appId&filters=screenshots")?.let { b ->
                    val arr = JSONObject(String(b)).optJSONObject("$appId")?.optJSONObject("data")?.optJSONArray("screenshots")
                    if (arr != null) for (i in 0 until minOf(arr.length(), 12)) { val o = arr.getJSONObject(i); out.add(Opt(o.optString("path_thumbnail"), o.optString("path_full"), "Screenshot")) }
                }
                out
            },
            {   // SteamGridDB (only with your key)
                val out = ArrayList<Opt>(); val key = Prefs.sgdbKey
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
                out
            },
        )
        // jobs: 0 Steam, 1 LaunchBox, 2 box scans, 3 screenshots, 4 title screens, 5 Steam screenshots, 6 SteamGridDB
        // a background: screenshots near the top; a cover: after the real covers (you can crop one to the card)
        val rank = if (kind == 1) intArrayOf(0, 9, 4, 1, 2, 3, 5) else intArrayOf(0, 1, 2, 4, 5, 6, 3)
        return jobs.mapIndexed { i, j -> rank[i] to j }
    }
    private fun lrShots(g: Game, lr: String, folder: String, label: String, safe: (String) -> String): List<Opt> =
        indexOf(lr, folder).map { it to similar(g.name, it) + (if (words(it).containsAll(words(g.name))) 0.15 else 0.0) }
            .filter { it.second >= 0.6 }.sortedByDescending { it.second }.take(2).map { (n, _) ->
                val u = "https://thumbnails.libretro.com/${enc(lr)}/$folder/${enc(safe(n))}.png"; Opt(u, u, label)
            }
    /** every picture found, in order (waits for all the places, up to 9 seconds) */
    fun options(g: Game, kind: Int): List<Opt> {
        val jobs = optionJobs(g, kind)
        val r = par(*jobs.map { it.second }.toTypedArray())
        return jobs.indices.sortedBy { jobs[it].first }.flatMap { r[it] }
    }
    /** the same, handed over a few at a time as each place answers (the picker opens with the first, the rest slot in where they belong) */
    fun optionsLive(g: Game, kind: Int, each: (rank: Int, opts: List<Opt>) -> Unit, done: () -> Unit) {
        val jobs = optionJobs(g, kind)
        val left = java.util.concurrent.atomic.AtomicInteger(jobs.size)
        for ((rank, j) in jobs) optPool.execute {
            val l = try { j() } catch (_: Throwable) { emptyList() }
            try { if (l.isNotEmpty()) each(rank, l) } finally { if (left.decrementAndGet() == 0) done() }
        }
    }

    /** a small preview for the picker (not kept on disk) */
    fun thumb(url: String, h: Int): Bitmap? {
        if (url == "generated:") return null
        val b = bytesOf(url) ?: return null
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
        if (kind == 0) Prefs.p.edit().putString("pick0:${g.id}", url).remove("custom0:${g.id}").apply()          // remembered as text, so a shared shelf can show the same pick
        dropOrig(g, kind)
        if (kind == 0) { if (url.contains("libretro")) marker(f).createNewFile() else marker(f).delete() }
        main.post {
            if (kind == 0) { mem.remove(g.id); accents.remove(g.id); tinies.remove(g.id); missing.remove(g.id) }
            else { heroes.remove(g.id); heroMissing.remove(g.id) }
            onArt?.invoke()
        }
        return true
    }

    /** how many can play it at once (LaunchBox), 0 when unknown */
    fun players(g: Game): Int = try { if (LaunchBox.supports(g)) LaunchBox.lookup(dir, g)?.players ?: 0 else 0 } catch (_: Throwable) { 0 }

    // ---------------- sharing my picks (PalPass "View their shelf") ----------------
    /** a small copy of my own cover (0) or spine (2) picture, for a shared shelf; null if it isn't one of my own */
    fun sharedCustom(g: Game, kind: Int): ByteArray? = try {
        val f = if (kind == 0) mineFile(g, 0).takeIf { Prefs.p.getBoolean("custom0:${g.id}", false) } else mySpineFile(g).takeIf { Prefs.p.getBoolean("customS:${g.id}", false) }
        if (f == null || !f.exists()) null else {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
            val target = if (kind == 0) 220 else 360          // a cover this wide, a spine this tall
            val side = if (kind == 0) o.outWidth else o.outHeight
            var ss = 1; while (side / (ss * 2) >= target) ss *= 2
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = ss })?.let { b ->
                val k = target.toFloat() / (if (kind == 0) b.width else b.height)
                val sm = if (k < 1f) Bitmap.createScaledBitmap(b, maxOf(1, (b.width * k).toInt()), maxOf(1, (b.height * k).toInt()), true) else b
                java.io.ByteArrayOutputStream().also { sm.compress(Bitmap.CompressFormat.JPEG, 68, it) }.toByteArray()
            }
        }
    } catch (_: Throwable) { null }
    /** someone else's picks for a game on their shelf: the same cover and spine they chose (got from the same place), or the small copy of their own picture */
    fun applyShared(g: Game, cover: String, spine: String, coverImg: ByteArray?, spineImg: ByteArray?) {
        val sig = (cover + "|" + spine + "|" + (coverImg?.size ?: 0) + "|" + (spineImg?.size ?: 0)).hashCode()
        if (Prefs.p.getInt("shared:${g.id}", 0) == sig) return          // already done
        var ok = true
        try {
            if (coverImg != null) BitmapFactory.decodeByteArray(coverImg, 0, coverImg.size)?.let { setMineBitmap(g, 0, it) } ?: run { ok = false }
            else if (cover.startsWith("http")) ok = setMine(g, 0, cover) && ok
            if (spineImg != null) BitmapFactory.decodeByteArray(spineImg, 0, spineImg.size)?.let { b -> ok = setMySpine(g, b) && ok } ?: run { ok = false }
            else if (spine.startsWith("http") || spine == "generated:") ok = setSpineFrom(g, spine) && ok
        } catch (_: Throwable) { ok = false }
        if (ok) Prefs.p.edit().putInt("shared:${g.id}", sig).apply()          // (else it tries again next visit)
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
        if (kind == 0) Prefs.p.edit().putBoolean("custom0:${g.id}", true).remove("pick0:${g.id}").apply()          // your own picture: shared as a small copy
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
        dir.listFiles()?.filter { it.name.contains(".wrap.") }?.forEach { it.delete() }; spineMem.evictAll(); spineNone.clear(); discMem.evictAll(); discNone.clear()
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
    fun retryMissing() { missing.clear(); heroMissing.clear(); spineNone.clear(); discNone.clear(); dir.listFiles()?.filter { it.name.endsWith(".miss") }?.forEach { it.delete() } }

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
    private fun fits(f: File) = ratio(f).let { r -> if (isSq()) r in 0.82f..1.2f else r >= 1.28f }

    private fun fetch(g: Game, f: File) {
        marker(f).delete()
        val square = isSq()
        val ok = when {
            g.system == "steam" -> (!square && steamTall(g.steamAppId.toString(), f))
                    || sgdb(g, f)
                    || save("https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${g.steamAppId}/library_600x900_2x.jpg", f)
                    || save("https://cdn.akamai.steamstatic.com/steam/apps/${g.steamAppId}/header.jpg", f)          // the wide store banner: last resort (shown at its own shape, never stretched)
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
        if (!ok && !wasOffline()) miss(g).createNewFile()
    }

    /** set when a download failed because there was no connection at all (not "they don't have it"): then nothing is marked as missing for good */
    private val offline = ThreadLocal<Boolean>()
    private fun wasOffline() = offline.get() == true
    private fun get(url: String, auth: String? = null): ByteArray? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "ArmPlay/1.0")
        if (auth != null) c.setRequestProperty("Authorization", "Bearer $auth")
        if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
    } catch (e: Exception) { if (e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.NoRouteToHostException) offline.set(true); null }

    private fun save(url: String, f: File): Boolean {
        val b = get(url) ?: return false
        if (b.size < 512) return false
        val tmp = File(f.path + ".tmp"); tmp.writeBytes(b)
        return tmp.renameTo(f).also { if (it && url.startsWith("http")) Prefs.p.edit().putString("src:${f.name}", url).apply() }          // (where it came from: Discord's picture is a link)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ---------------- wide background art (row layout) ----------------
    // Only the selected game's is loaded; at most 3 kept, and they're freed when a game starts.
    private val heroes = object : LruCache<String, Bitmap>(8) {}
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
                main.post { if (bm != null) { heroes.put(g.id, bm); onArt?.invoke(); Screens.poke() } else heroMissing.add(g.id) }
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
        val search = get("https://www.steamgriddb.com/api/v2/search/autocomplete/" + enc(LaunchBox.nameOf(g)), key) ?: return emptyList()
        val data = JSONObject(String(search)).optJSONArray("data") ?: return emptyList()
        val hits = (0 until data.length()).map { data.getJSONObject(it) }
        val want = norm(LaunchBox.nameOf(g))
        // the exact name wins on its own: a near match is only tried when there's no exact one, so "A Link to the Past" never
        // falls back to the Game Boy Advance "A Link to the Past & Four Swords" when the SNES one has no picture in the card's shape
        val exact = hits.filter { norm(it.getString("name")) == want }
        if (exact.isNotEmpty()) return exact.map { it.getInt("id") }.distinct().take(2)
        // a near match must also come from the console's own years (SteamGridDB doesn't say which console a game is for, but it gives the year)
        val years = ERA[g.system]
        return hits.filter { similar(LaunchBox.nameOf(g), it.getString("name")) >= 0.6 }
            .filter { h -> val y = yearOf(h); years == null || y == null || y in (years.first - 1)..(years.last + 1) }
            .map { it.getInt("id") }.distinct().take(2)
    }
    private fun yearOf(o: JSONObject): Int? = o.optLong("release_date", 0).takeIf { it > 0 }?.let { java.util.Calendar.getInstance().apply { timeInMillis = it * 1000 }.get(java.util.Calendar.YEAR) }
    /** the years each console's games came out in (roughly), to keep a near match on the right console */
    private val ERA = mapOf("nes" to 1983..1995, "snes" to 1990..1999, "n64" to 1996..2002, "gb" to 1989..2001, "gbc" to 1998..2003, "gba" to 2001..2008,
        "ds" to 2004..2014, "3ds" to 2011..2020, "gc" to 2001..2007, "wii" to 2006..2014, "wiiu" to 2012..2017, "psx" to 1994..2006, "ps2" to 2000..2013,
        "psp" to 2004..2014, "vita" to 2011..2020, "genesis" to 1988..1998, "sms" to 1985..1996, "gg" to 1990..1997, "segacd" to 1991..1996,
        "saturn" to 1994..2000, "dc" to 1998..2003, "atari2600" to 1977..1992, "atari7800" to 1986..1991, "lynx" to 1989..1996, "ngp" to 1998..2001,
        "wswan" to 1999..2003, "pce" to 1987..1999)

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
            putString("artName:${g.id}", c.label.substringBefore(" (").trim())          // every other source looks it up by this name from now on
        }.apply()
        refetch(g)
    }

    /** SteamGridDB's tall covers only (the case front is always tall, whatever shape the Home cards are), for the game you picked or found by name */
    private fun sgdbTall(g: Game, f: File): Boolean {
        val key = Prefs.sgdbKey.ifEmpty { return false }
        for (id in sgdbIds(g, key)) {
            val grids = get("https://www.steamgriddb.com/api/v2/grids/game/$id?dimensions=600x900,342x482,660x930&types=static&nsfw=false", key) ?: continue
            val arr = JSONObject(String(grids)).optJSONArray("data") ?: continue
            for (i in 0 until minOf(arr.length(), 3)) if (save(arr.getJSONObject(i).getString("url"), f)) return true
        }
        return false
    }
    private fun sgdb(g: Game, f: File): Boolean {
        val key = Prefs.sgdbKey.ifEmpty { return false }
        if (Prefs.p.getString("lrName:${g.id}", null) != null) return false      // you picked a libretro picture instead
        for (id in sgdbIds(g, key)) {
            // the card's shape first: tall 600x900 (or the smaller tall sizes), or square 512 / 1024
            // Android apps on square cards: square art only (otherwise the app's own icon is used, which is square already)
            val sizes = if (isSq()) (if (g.system == "android") listOf("512x512,1024x1024") else listOf("512x512,1024x1024", "600x900,342x482,660x930"))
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
    /** Steam's tall library art from its public CDN: 600x900 at 2x, then 1x, on two CDNs */
    private fun steamTall(appId: String, f: File): Boolean =
        save("https://cdn.akamai.steamstatic.com/steam/apps/$appId/library_600x900_2x.jpg", f)
            || save("https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/library_600x900_2x.jpg", f)
            || save("https://cdn.akamai.steamstatic.com/steam/apps/$appId/library_600x900.jpg", f)
            || save("https://cdn.cloudflare.steamstatic.com/steam/apps/$appId/library_600x900.jpg", f)

    /** Steam's public store search (no key): only an exact name match counts, so a wrong game never ends up on the case. The answer is remembered (0 = none). */
    private fun steamByName(g: Game, f: File): Boolean {
        val key = "steamGuess:${g.id}"
        var id = Prefs.p.getInt(key, -1)
        if (id == -1) {
            id = 0
            try {
                val b = get("https://store.steampowered.com/api/storesearch/?term=${enc(LaunchBox.nameOf(g))}&l=english&cc=US")
                if (b != null) {
                    val items = org.json.JSONObject(String(b)).optJSONArray("items")
                    val want = norm(LaunchBox.nameOf(g))
                    if (items != null) for (i in 0 until items.length()) {
                        val o = items.getJSONObject(i)
                        if (want.length >= 3 && norm(o.optString("name")) == want) { id = o.optInt("id"); break }
                    }
                }
                if (b != null) Prefs.p.edit().putInt(key, id).apply()          // (offline: ask again next time)
            } catch (_: Exception) {}
        }
        return id > 0 && steamTall(id.toString(), f)
    }

    private fun libretro(g: Game, f: File, sysOverride: String? = null): Boolean {
        val sys = sysOverride ?: Systems.byId(g.system)?.libretro ?: return false
        val base = File(g.path ?: return false).nameWithoutExtension.removeSuffix(".nkit")
        val safe = { s: String -> s.replace(Regex("""[&*/:`<>?\\|"]"""), "_") }
        val url = { n: String -> "https://thumbnails.libretro.com/${enc(sys)}/Named_Boxarts/${enc(safe(n))}.png" }
        // same pictures, mirrored on GitHub (used if the libretro server doesn't answer)
        val gh = { n: String -> "https://raw.githubusercontent.com/libretro-thumbnails/${sys.replace(" ", "_")}/master/Named_Boxarts/${enc(safe(n))}.png" }
        // (GitHub's copy keeps a duplicate as a link: the file is then just the other picture's name, "Donkey Kong Country (USA).png", which is followed)
        val ghSave = { n: String -> save(gh(n), f) || (get(gh(n))?.takeIf { it.size in 5..300 }?.let { String(it).trim().substringAfterLast('/') }
            ?.takeIf { it.endsWith(".png") && '\n' !in it }?.let { save("https://raw.githubusercontent.com/libretro-thumbnails/${sys.replace(" ", "_")}/master/Named_Boxarts/${enc(it)}", f) } ?: false) }
        val grab = { n: String -> (save(url(n), f) || ghSave(n)).also { if (it) Prefs.p.edit().putString("lrMatch:${g.id}", n).apply() } }          // (the name that worked: Discord's picture uses it too)
        Prefs.p.getString("lrName:${g.id}", null)?.let { return grab(it) }
        if (grab(base)) return true
        // the usual names in the set, tried straight away (so a game doesn't depend on GitHub's list answering: it's rate-limited)
        val names = index(sys)
        if (names == null) {
            val clean = Scanner.cleanName("${g.name}.x").trim()
            if (clean.length >= 3) for (suffix in listOf(" (USA)", " (USA, Europe)", " (World)", " (USA) (Rev 1)", " (USA) (Rev 2)", " (Europe)", " (Japan)"))
                if (grab(clean + suffix)) return true
            return false
        }
        val want = norm(g.name)
        val best = names.filter { norm(it) == want }.sortedBy { if (it.contains("(USA")) 0 else if (it.contains("(World")) 1 else 2 }.firstOrNull()
            ?: names.filter { want.length > 4 && norm(it).startsWith(want) }.minByOrNull { it.length }
            ?: bestWords(g.name, names)
            ?: return false
        return grab(best)
    }
    /** Discord's picture: the game's square art (as on square home cards) from SteamGridDB, as a link. Only pictures SteamGridDB marks as
     *  not NSFW, not a joke and not flashing, and never one you set yourself (it shows publicly on your profile). Big ones first (sharper
     *  in Discord). Asked once per game (the answer, or "none", is kept); null without a SteamGridDB key or when there's none */
    fun squareArtUrl(g: Game): String? {
        p0("sqUrl2:${g.id}")?.let { return it.ifEmpty { null } }
        val key = Prefs.sgdbKey.ifEmpty { return null }
        var found = ""
        val safe = "types=static&nsfw=false&humor=false&epilepsy=false"
        try {
            // without text first (it reads better that small): square art with no logo, then the game's icon, then any square art
            val tries = listOf("grids" to "dimensions=1024x1024,512x512&styles=no_logo&$safe", "icons" to safe, "grids" to "dimensions=1024x1024,512x512&$safe")
            outer@ for (id in sgdbIds(g, key)) for ((kind, q) in tries) {
                val b = get("https://www.steamgriddb.com/api/v2/$kind/game/$id?$q", key) ?: continue
                val arr = JSONObject(String(b)).optJSONArray("data") ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val u = o.optString("url")
                    if (kind == "icons" && (o.optInt("width") < 128 || u.endsWith(".ico"))) continue          // (tiny or .ico icons: Discord can't show them well)
                    if (u.isNotEmpty()) { found = u; break@outer }
                }
            }
        } catch (_: Exception) { return null }          // (offline: asked again next time)
        Prefs.p.edit().putString("sqUrl2:${g.id}", found).apply()
        return found.ifEmpty { null }
    }
    private fun p0(k: String): String? = Prefs.p.getString(k, null)

    /** web links to the game's box art, best first, for Discord's picture (which must be a link): the clean front from GameTDB, then
     *  wherever ArmPlay's own case front or cover came from, then libretro's set. Not all of them exist; the caller checks */
    fun boxArtUrls(g: Game): List<String> {
        val out = ArrayList<String>()
        fun tdb(plat: String, rg: String, id: String) { for (t in listOf("coverHQ", "cover")) for (x in listOf("jpg", "png")) out.add("https://art.gametdb.com/$plat/$t/$rg/$id.$x") }
        val k = Prefs.p.getString("tdbArt:${g.id}", null)?.split('/')
        if (k != null && k.size == 3) tdb(k[0], k[1], k[2])
        else if (GameTdb.supports(g)) try {          // (art fetched before this was remembered: the game's GameTDB ID, first region)
            GameTdb.keyOf(g, dir)?.let { key -> key.ids.firstOrNull()?.let { id -> key.regions.take(2).forEach { rg -> tdb(key.platform, rg, id) } } }
        } catch (_: Exception) { }
        for (f in listOf(File(dir, base(g) + ".case.img"), file(g))) Prefs.p.getString("src:${f.name}", null)?.let { u ->
            if (!u.contains("gametdb.com") || !u.contains("coverfull")) out.add(u)          // (a GameTDB wrap is the whole box: its front alone is above)
        }
        boxArtUrl(g)?.let { out.add(it) }
        return out.distinct()
    }
    /** a web link to the game's box art in libretro's set: your pick if you chose one, else the closest title; null if the console has no set */
    fun boxArtUrl(g: Game): String? {
        val sys = Systems.byId(g.system)?.libretro ?: return null
        val name = Prefs.p.getString("lrName:${g.id}", null) ?: Prefs.p.getString("lrMatch:${g.id}", null) ?: bestLrName(g, sys)
            ?: g.path?.let { File(it).nameWithoutExtension.removeSuffix(".nkit") } ?: return null
        val safe = name.replace(Regex("""[&*/:`<>?\\|"]"""), "_")
        return "https://thumbnails.libretro.com/${enc(sys)}/Named_Boxarts/${enc(safe)}.png"
    }
    /** the closest title in libretro's set (from its list, when it's already been fetched): as libretro() picks it, without downloading anything */
    private fun bestLrName(g: Game, sys: String): String? {
        val cache = listFile(sys, "Named_Boxarts")
        if (!cache.exists() || cache.length() == 0L) return null
        val names = try { cache.readLines() } catch (_: Exception) { return null }
        val base = g.path?.let { File(it).nameWithoutExtension.removeSuffix(".nkit") }
        if (base != null && base in names) return base
        val want = norm(g.name)
        return names.filter { norm(it) == want }.sortedBy { if (it.contains("(USA")) 0 else if (it.contains("(World")) 1 else 2 }.firstOrNull()
            ?: names.filter { want.length > 4 && norm(it).startsWith(want) }.minByOrNull { it.length }
            ?: bestWords(g.name, names)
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
    private fun listFile(sys: String, folder: String) = File(dir, "lrlist_" + (if (folder == "Named_Boxarts") "" else folder + "_") + sys.replace(Regex("[^A-Za-z0-9]"), "_") + ".txt")
    private val LR_EXTRA = listOf("Named_Snaps", "Named_Titles", "Named_Logos")
    /** the screenshots / title screens / logos libretro has for a console (the same download as the box art list; kept, even when empty) */
    private fun indexOf(sys: String, folder: String): List<String> {
        if (folder == "Named_Boxarts") return index(sys).orEmpty()
        val f = listFile(sys, folder)
        if (!f.exists()) { listFile(sys, "Named_Boxarts").delete(); index(sys) }          // fetch the set's list again, this time keeping every folder
        return if (f.exists()) f.readLines().filter { it.isNotEmpty() && !it.startsWith("#") } else emptyList()
    }
    private fun index(sys: String): List<String>? {
        val cache = listFile(sys, "Named_Boxarts")
        if (cache.exists() && cache.length() > 0) return cache.readLines()
        val repo = sys.replace(" ", "_")
        var names: List<String> = emptyList()
        for (branch in listOf("master", "main")) {
            val b = get("https://api.github.com/repos/libretro-thumbnails/$repo/git/trees/$branch?recursive=1") ?: continue
            val tree = JSONObject(String(b)).optJSONArray("tree") ?: continue
            val paths = (0 until tree.length()).map { tree.getJSONObject(it).optString("path") }
            fun inFolder(folder: String) = paths.filter { it.startsWith("$folder/") && it.endsWith(".png") }.map { it.removePrefix("$folder/").removeSuffix(".png") }
            names = inFolder("Named_Boxarts")
            for (x in LR_EXTRA) try { listFile(sys, x).writeText((listOf("#") + inFolder(x)).joinToString("\n")) } catch (_: Exception) {}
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
