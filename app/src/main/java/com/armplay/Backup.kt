package com.armplay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * One file with everything you've set up: your settings, play history, game names, favourites, RetroAchievements key,
 * and all your box art (including covers you cropped or picked yourself). Settings > Phone > Back up / Restore.
 * It is how you move to a new copy of ArmPlay that was signed with a different key (Android makes you uninstall first),
 * or to a new phone.
 *
 * Left out on purpose, because they only work on the phone that made them: the wireless-debugging pairing, the
 * DroidDeck folder permission and the "currently playing" state. You set those up again (a few taps).
 */
object Backup {
    @Volatile var restoring = false
    private val SKIP_PREFIX = listOf("live:", "upd")
    private val SKIP = setOf("adbPaired", "ddTree", "playing", "playingPkg", "pcLaunchAt", "ppPriv", "ppFriends")      // (PalPass: the secret key and the friends it works with stay on this phone)
    private fun skip(k: String) = k in SKIP || SKIP_PREFIX.any { k.startsWith(it) }
    private fun artDir(ctx: Context) = File(ctx.filesDir, "art")
    private fun keepArt(f: File) = f.isFile && !f.name.endsWith(".miss") && !f.name.endsWith(".tmp") && !f.name.startsWith("lrlist_") && !f.name.startsWith("world_")      // (pictures for the PalPass World Library are just a cache)

    /** returns how many art files went in */
    fun export(ctx: Context, out: OutputStream): Int {
        val arr = JSONArray()
        for ((k, v) in Prefs.p.all) {
            if (skip(k) || v == null) continue
            val o = JSONObject().put("k", k)
            when (v) {
                is String -> o.put("t", "s").put("v", v)
                is Int -> o.put("t", "i").put("v", v)
                is Long -> o.put("t", "l").put("v", v)
                is Float -> o.put("t", "f").put("v", v.toDouble())
                is Boolean -> o.put("t", "b").put("v", v)
                is Set<*> -> o.put("t", "ss").put("v", JSONArray(v.map { it.toString() }))
                else -> continue
            }
            arr.put(o)
        }
        var n = 0
        ZipOutputStream(out.buffered()).use { z ->
            z.putNextEntry(ZipEntry("prefs.json"))
            z.write(JSONObject().put("app", "ArmPlay").put("format", 1).put("prefs", arr).toString().toByteArray()); z.closeEntry()
            artDir(ctx).listFiles()?.filter { keepArt(it) }?.forEach { f ->
                z.putNextEntry(ZipEntry("art/" + f.name))
                f.inputStream().use { it.copyTo(z) }; z.closeEntry(); n++
            }
        }
        return n
    }

    /** returns the number of settings restored, or -1 if that isn't an ArmPlay backup */
    fun import(ctx: Context, inp: InputStream): Int {
        restoring = true
        try { return importNow(ctx, inp) } catch (e: Exception) { restoring = false; throw e }
    }
    private fun importNow(ctx: Context, inp: InputStream): Int {
        val art = artDir(ctx).apply { mkdirs() }
        val root = art.canonicalPath + File.separator
        var prefs: JSONArray? = null
        ZipInputStream(inp.buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name == "prefs.json") {
                    val j = JSONObject(String(z.readBytes()))
                    if (j.optString("app") != "ArmPlay") return -1
                    prefs = j.getJSONArray("prefs")
                } else if (e.name.startsWith("art/") && !e.isDirectory) {
                    val f = File(art, e.name.removePrefix("art/")).canonicalFile
                    if (!f.path.startsWith(root)) continue                  // never write outside ArmPlay's art folder
                    val t = File(art, f.name + ".tmp"); t.outputStream().use { z.copyTo(it) }
                    f.delete(); t.renameTo(f)
                }
            }
        }
        val p = prefs ?: run { restoring = false; return -1 }
        val ed = Prefs.p.edit()
        var n = 0
        for (i in 0 until p.length()) {
            val o = p.getJSONObject(i); val k = o.getString("k")
            if (skip(k)) continue
            when (o.getString("t")) {
                "s" -> ed.putString(k, o.getString("v"))
                "i" -> ed.putInt(k, o.getInt("v"))
                "l" -> ed.putLong(k, o.getLong("v"))
                "f" -> ed.putFloat(k, o.getDouble("v").toFloat())
                "b" -> ed.putBoolean(k, o.getBoolean("v"))
                "ss" -> { val a = o.getJSONArray("v"); ed.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
                else -> continue
            }
            n++
        }
        ed.commit()
        return n
    }
}
