package com.armplay

import android.content.Context
import java.io.File

/**
 * Which ROM a game really is, by its contents (size + CRC of its first 4 MB, the same check Link makes before starting), never by
 * its file name: "Super Mario Kart (USA).sfc" on one phone and "smk.sfc" on another are the same game if their bytes are.
 * Worked out once per file in the background and remembered (the file's size and date tell when it changed).
 * The party uses it for its Link row: games that everyone has the very same copy of.
 *
 * Also here: "Free to share", a switch on games whose makers let them be passed around (homebrew, public domain...).
 * Only those can be sent to a friend's phone for Link. Nothing else ever is.
 */
object RomId {
    private val cache = HashMap<String, Triple<Long, Long, Int>>()          // path -> (size, modified, id)
    @Volatile private var loaded = false
    private fun file(ctx: Context) = File(ctx.filesDir, "romids.txt")

    /** the id of a ROM file (0: not worked out yet, or not a file) */
    fun cached(path: String?): Int {
        if (path == null) return 0
        val c = synchronized(cache) { cache[path] } ?: return 0
        val f = File(path)
        return if (f.length() == c.first && f.lastModified() == c.second) c.third else 0
    }

    fun of(f: File): Int {
        val (size, crc) = NetPlay.fingerprint(f)
        return (crc.toInt() xor (size * 0x9E3779B1L).toInt()).let { if (it == 0) 1 else it }
    }

    /** every ROM in the library: worked out where missing (in the background), then remembered */
    fun refresh(ctx: Context, games: List<Game>) {
        load(ctx)
        var changed = false
        for (g in games) {
            val p = g.path ?: continue
            val f = File(p); if (!f.isFile) continue
            if (cached(p) != 0) continue
            val id = try { of(f) } catch (_: Exception) { continue }
            synchronized(cache) { cache[p] = Triple(f.length(), f.lastModified(), id) }; changed = true
        }
        if (changed) save(ctx)
    }

    /** this phone's ROMs (for the party) */
    fun mine(ctx: Context): Set<Int> { load(ctx); return synchronized(cache) { cache.values.map { it.third }.toSet() } }

    private fun load(ctx: Context) {
        if (loaded) return
        try {
            file(ctx).forEachLine { l ->
                val p = l.split('\t'); if (p.size == 4) cache[p[0]] = Triple(p[1].toLong(), p[2].toLong(), p[3].toInt())
            }
        } catch (_: Exception) { }
        loaded = true
    }
    private fun save(ctx: Context) {
        try {
            val t = synchronized(cache) { cache.entries.joinToString("\n") { "${it.key}\t${it.value.first}\t${it.value.second}\t${it.value.third}" } }
            val tmp = File(file(ctx).path + ".tmp"); tmp.writeText(t); tmp.renameTo(file(ctx))
        } catch (_: Exception) { }
    }

    // ---------- Free to share ----------
    // kept as a little file per game (not only a setting), so the game's own process (where Link runs) sees it straight away
    private fun shareFile(ctx: Context, path: String) = File(ctx.filesDir, "shareable/" + Integer.toHexString(path.hashCode()))
    fun shareable(ctx: Context, path: String?): Boolean = path != null && shareFile(ctx, path).exists()
    fun setShareable(ctx: Context, path: String, on: Boolean) {
        val f = shareFile(ctx, path)
        try { if (on) { f.parentFile?.mkdirs(); f.writeText(path) } else f.delete() } catch (_: Exception) { }
    }
}
