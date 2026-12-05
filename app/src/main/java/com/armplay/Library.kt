package com.armplay

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

class Game(
    val id: String,            // stable: "rom:<path>", "steam:<appid>", "app:<package>"
    var name: String,          // can be renamed in Options
    val system: String,        // GameSystem.id
    val path: String? = null,  // ROM file or folder
    val pkg: String? = null,   // Android app
    val steamAppId: Int = 0,
    val titleId: String? = null, // PS Vita / PS3
) {
    var lastPlayed = 0L
    var minutes = 0
    var favorite = false
    var hidden = false
}

/** Small key/value settings (SharedPreferences: nothing kept in memory beyond what Android caches). */
object Prefs {
    lateinit var p: SharedPreferences
    fun init(ctx: Context) { if (!::p.isInitialized) p = ctx.getSharedPreferences("armplay", Context.MODE_PRIVATE) }

    /** where everything that isn't a game goes (saves, states, BIOS, emulator files): laid out like the ROMs folder, one folder per console */
    var dataDir: String
        get() = p.getString("dataDir", null) ?: (Environment.getExternalStorageDirectory().absolutePath + "/Game Data")
        set(v) = p.edit().putString("dataDir", v).apply()
    var romDir: String
        get() = p.getString("romDir", null) ?: (Environment.getExternalStorageDirectory().absolutePath + "/ROMs")
        set(v) = p.edit().putString("romDir", v).apply()
    var layout: Int                 // 0 carousel, 1 row
        get() = p.getInt("layout", 1)
        set(v) = p.edit().putInt("layout", v).apply()
    var sgdbKey: String
        get() = p.getString("sgdbKey", "") ?: ""
        set(v) = p.edit().putString("sgdbKey", v.trim()).apply()
    var vibration: Boolean
        get() = p.getBoolean("vibration", true)
        set(v) = p.edit().putBoolean("vibration", v).apply()
    var handoff: Int                // 0: ArmPlay hands the file over itself; 1: emulator's own folder access
        get() = p.getInt("handoff", 0)
        set(v) = p.edit().putInt("handoff", v).apply()
    var rumbleLevel: Int            // 0 Light, 1 Medium, 2 Strong, 3 Max
        get() = p.getInt("rumbleLevel", 2)
        set(v) = p.edit().putInt("rumbleLevel", v).apply()
    var pointerSpeed: Int           // mouse mode: 0 slow, 1 normal, 2 fast
        get() = p.getInt("pointerSpeed", 1)
        set(v) = p.edit().putInt("pointerSpeed", v).apply()
    var mouseSystem: Boolean        // mouse mode as a real virtual mouse (with the wireless-debugging helper): works everywhere
        get() = p.getBoolean("mouseSystem", true)
        set(v) = p.edit().putBoolean("mouseSystem", v).apply()
    var pcComputer: Boolean         // the My PC card shows a computer picture instead of Moonlight's icon
        get() = p.getBoolean("pcComputer", false)
        set(v) = p.edit().putBoolean("pcComputer", v).apply()
    var libShelf: Boolean           // the Library as wooden shelves (one stack per console) instead of a flat grid
        get() = p.getBoolean("libShelf", false)
        set(v) = p.edit().putBoolean("libShelf", v).apply()
    var libAngle: Boolean           // spines mode, but the cases turned a little so you see the front too (like cases held in a hand)
        get() = p.getBoolean("libAngle", false)
        set(v) = p.edit().putBoolean("libAngle", v).apply()
    var libSpines: Boolean          // with shelves on: show each game by its spine (real case sizes); pick one to pull it out
        get() = p.getBoolean("libSpines", false)
        set(v) = p.edit().putBoolean("libSpines", v).apply()
    var cardShape: Int              // 0 tall (2:3), 1 square
        get() = p.getInt("cardShape", 1)
        set(v) = p.edit().putInt("cardShape", v).apply()
    var boxCovers: Boolean          // false: plain artwork covers (default); true: real game boxes (console banner and all)
        get() = p.getBoolean("boxCovers", false)
        set(v) = p.edit().putBoolean("boxCovers", v).apply()
    var pcName: String              // the PC's name in Moonlight (empty: no "My PC" card)
        get() = p.getString("pcName", "") ?: ""
        set(v) = p.edit().putString("pcName", v.trim()).apply()
    var pcApp: String               // the app to start on the PC
        get() = p.getString("pcApp", "WinPlay") ?: "WinPlay"
        set(v) = p.edit().putString("pcApp", v.trim()).apply()
    var padRumble: Boolean          // rumble the controller instead of the phone (when it has a motor)
        get() = p.getBoolean("padRumble", false)
        set(v) = p.edit().putBoolean("padRumble", v).apply()
    var showHidden: Boolean
        get() = p.getBoolean("showHidden", false)
        set(v) = p.edit().putBoolean("showHidden", v).apply()
    /** seconds ArmPlay\u2019s loading screen covers a DroidDeck game booting (its SteamOS menu and startup animation) */
    var ddLoadSecs: Int
        get() = p.getInt("ddLoadSecs", 30).coerceIn(10, 120)
        set(v) = p.edit().putInt("ddLoadSecs", v.coerceIn(10, 120)).apply()
    var autoAndroidGames: Boolean
        get() = p.getBoolean("autoAndroidGames", true)
        set(v) = p.edit().putBoolean("autoAndroidGames", v).apply()
    var sort: Int
        get() = p.getInt("sort", 0)
        set(v) = p.edit().putInt("sort", v).apply()
    var shelfTheme: Int             // the case library's shelf: 0 wood, 1 plain ArmPlay dark
        get() = p.getInt("shelfTheme", 0)
        set(v) = p.edit().putInt("shelfTheme", v).apply()
    var shelfSort: Int              // the sort for the case library (Shelves / Spines / Angled): 1 = Newest system (one stack per console) is the default
        get() = p.getInt("shelfSort", 1)
        set(v) = p.edit().putInt("shelfSort", v).apply()
    var raUser: String              // RetroAchievements username
        get() = p.getString("raUser", "") ?: ""
        set(v) = p.edit().putString("raUser", v.trim()).apply()
    var raKey: String               // RetroAchievements Web API key (retroachievements.org > Settings > Keys)
        get() = p.getString("raKey", "") ?: ""
        set(v) = p.edit().putString("raKey", v.trim()).apply()

    var achPopups: Boolean          // a banner over the game when you unlock a RetroAchievement
        get() = p.getBoolean("achPopups", true)
        set(v) = p.edit().putBoolean("achPopups", v).apply()
    var playing: String             // the one game that's running (or paused in the background); "" for none
        get() = p.getString("playing", "") ?: ""
        set(v) = p.edit().putString("playing", v).apply()

    var gamesOnOther: Boolean       // with a second screen (TV, monitor, dual-screen handheld): games open on it
        get() = p.getBoolean("gamesOnOther", true)
        set(v) = p.edit().putBoolean("gamesOnOther", v).apply()
    var remote: Boolean             // with a second screen: ArmPlay runs on the big screen and the phone becomes a remote for it
        get() = p.getBoolean("phoneRemote", false)
        set(v) = p.edit().putBoolean("phoneRemote", v).apply()
    var bannerScreen: Boolean       // ...and it shows the game you're on, big
        get() = p.getBoolean("bannerScreen", true)
        set(v) = p.edit().putBoolean("bannerScreen", v).apply()

    var wherePlay: Boolean          // "Where you play" in recaps: roughly where each session happened (off unless you turn it on)
        get() = p.getBoolean("wherePlay", false)
        set(v) = p.edit().putBoolean("wherePlay", v).apply()

    var miniNotes: Boolean          // notifications as a tiny pill while playing (needs Notification access)
        get() = p.getBoolean("miniNotes", true)
        set(v) = p.edit().putBoolean("miniNotes", v).apply()

    fun emuOverride(gameId: String): String? = p.getString("emu:$gameId", null)
    fun setEmuOverride(gameId: String, emu: String?) = p.edit().apply { if (emu == null) remove("emu:$gameId") else putString("emu:$gameId", emu) }.apply()

    fun loadStats(g: Game) {
        g.lastPlayed = p.getLong("last:${g.id}", 0)
        g.minutes = p.getInt("min:${g.id}", 0)
        // the session history knows when you last played even if the "last played" number itself went missing
        // (after a restore, say): so Home still puts what you played most recently on the left
        val ss = Sessions.list(g)
        if (ss.isNotEmpty()) {
            val newest = ss.maxOf { it.start }
            if (newest > g.lastPlayed) g.lastPlayed = newest
            if (g.minutes == 0) g.minutes = ss.sumOf { it.minutes }
        }
        g.favorite = p.getBoolean("fav:${g.id}", false)
        g.hidden = p.getBoolean("hid:${g.id}", false)
    }
    fun saveStats(g: Game) {
        if (Backup.restoring) return          // while a backup is coming in, nothing in memory may write over it
        p.edit().putLong("last:${g.id}", g.lastPlayed).putInt("min:${g.id}", g.minutes)
            .putBoolean("fav:${g.id}", g.favorite).putBoolean("hid:${g.id}", g.hidden).apply()
    }

    /** games you removed from ArmPlay (the files and apps themselves are left alone): id -> name, so they can be put back */
    fun removed(): Map<String, String> = try {
        val o = JSONObject(p.getString("removed", "{}")); o.keys().asSequence().associateWith { o.getString(it) }
    } catch (_: Exception) { emptyMap() }
    fun setRemoved(id: String, name: String?) {
        val o = try { JSONObject(p.getString("removed", "{}")) } catch (_: Exception) { JSONObject() }
        if (name == null) o.remove(id) else o.put(id, name)
        p.edit().putString("removed", o.toString()).apply()
    }

    /** games you added by hand: Steam games and Android apps */
    fun added(): JSONArray = try { JSONArray(p.getString("added", "[]")) } catch (_: Exception) { JSONArray() }
    fun addEntry(o: JSONObject) { val a = added(); a.put(o); p.edit().putString("added", a.toString()).apply() }
    fun removeEntry(id: String) {
        val a = added(); val b = JSONArray()
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("id") != id) b.put(o) }
        p.edit().putString("added", b.toString()).apply()
    }
}

/**
 * DroidDeck's games. DroidDeck keeps its Steam library inside its own app storage, which other apps can't see; it does
 * share that storage through Android's file picker. So you allow ArmPlay once (Settings > Library > DroidDeck games:
 * the picker opens on DroidDeck, tap "Use this folder"), and ArmPlay then reads:
 *   - its Steam games: files/linuxfs/root/.local/share/Steam/steamapps/appmanifest_<id>.acf (and the x64 Steam's)
 *   - the games you added to it: files/session/added-games.json, with their launch ids from .droiddeck-shortcuts.json
 *   - Steam libraries on an SD card: <card>/Android/data/com.droiddeck.launcher/files/steam/steamapps (via the helper)
 * They show as Steam games that open in DroidDeck ("Steam \u2022 DroidDeck"), with Steam's own covers and banners.
 */
object DroidDeck {
    const val AUTHORITY = "com.droiddeck.launcher.documents"
    fun connected() = Prefs.p.getString("ddTree", null) != null

    /** games chosen in DroidDeck\u2019s own game picker (its \u201Ccreate shortcut\u201D screen): launch id -> name */
    private fun parse(t: String) = t.lines().filter { it.contains('\t') }.map { it.substringBefore('\t') to it.substringAfter('\t') }
    private fun mirror(): File? = try { File(App.ctx.filesDir, "dd-picked.txt") } catch (_: Exception) { null }
    fun picked(): List<Pair<String, String>> {
        val a = parse(Prefs.p.getString("ddPicked", "") ?: "")
        val b = try { mirror()?.takeIf { it.exists() }?.readText()?.let { parse(it) } ?: emptyList() } catch (_: Exception) { emptyList() }
        return (a + b).distinctBy { it.first }.filter { !isTool(it.second) }       // (kept in two places so nothing can lose them)
    }
    /** false = that isn\u2019t a game (FEX, Proton and other tools DroidDeck lists) and was not added */
    fun addPicked(id: String, name: String): Boolean {
        if (isTool(name)) return false
        val all = picked().filter { it.first != id } + (id to name)
        val text = all.joinToString("\n") { it.first + "\t" + it.second.replace('\t', ' ').replace('\n', ' ') }
        Prefs.p.edit().putString("ddPicked", text).commit()
        try { mirror()?.writeText(text) } catch (_: Exception) {}
        return true
    }

    /** DroidDeck\u2019s Steam library also holds the translation layer and runtimes it runs games with: not games, never listed */
    private val toolRe = Regex("""(?i)^\s*(fex([\s_-]?emu)?(\s.*)?|proton([\s_-].*)?|steam\s+(linux\s+)?runtime.*|steam\s+linux.*|steamworks\s+common\s+redistributables|steamvr.*)\s*$""")
    fun isTool(name: String) = toolRe.matches(name) || name.contains("FEX-Emu", true)

    /** what the last look found (Settings > Library > "Check DroidDeck") */
    @Volatile var report: List<String> = emptyList()

    fun find(ctx: Context, out: MutableList<Game>) {
        val log = ArrayList<String>()
        val have = out.map { it.id }.toHashSet()
        var n = 0
        for ((id, name) in picked()) {                           // games you picked through DroidDeck itself (Settings > Library > Add a DroidDeck game): first, so nothing below can lose them
            val num = id.toIntOrNull()
            val gid = if (num != null) "steam:$num" else "dd:$id"
            if (have.add(gid)) {
                out.add(if (num != null) Game(gid, name, "steam", steamAppId = num) else Game(gid, name, "steam", titleId = id))
                Prefs.setEmuOverride(gid, Emus.DROIDDECK.id); n++
            }
        }
        log.add("Picked in DroidDeck: ${picked().size}" + picked().take(6).joinToString("") { "\n  \u2022 " + it.second })
        try { findMore(ctx, out, log, have, n) } catch (e: Exception) { log.add("Couldn\u2019t read the rest of DroidDeck: $e"); report = log }
    }

    private fun findMore(ctx: Context, out: MutableList<Game>, log: ArrayList<String>, have: HashSet<String>, picked0: Int) {
        val steam = LinkedHashMap<Int, String>()                // app id -> name
        val added = ArrayList<Pair<String, String>>()           // launch id -> name
        val tree = Prefs.p.getString("ddTree", null)
        if (tree == null) log.add("Not connected (Settings > Library > DroidDeck games)")
        else try { readTree(ctx, android.net.Uri.parse(tree), steam, added, log) } catch (e: Exception) { log.add("Couldn\u2019t read DroidDeck: $e") }
        readCards(steam, log)
        var n = picked0
        for ((id, name) in steam) {
            if (id == 228980 || isTool(name)) continue           // Steamworks Common Redistributables, FEX, Proton...
            val gid = "steam:$id"
            if (have.add(gid)) {     // (a Steam game you added by hand keeps the app you chose for it)
                out.add(Game(gid, name, "steam", steamAppId = id)); n++
                if (Prefs.emuOverride(gid) == null) Prefs.setEmuOverride(gid, Emus.DROIDDECK.id)
            }
        }
        for ((id, name) in added) {
            val gid = "dd:$id"
            if (!isTool(name) && have.add(gid)) { out.add(Game(gid, name, "steam", titleId = id)); Prefs.setEmuOverride(gid, Emus.DROIDDECK.id); n++ }
        }
        // remember what was found: when DroidDeck can't be read for a moment (it is closed, or its storage isn't answering), the games stay instead of vanishing
        val seen = LinkedHashMap<String, Pair<String, String>>()          // game id -> (kind, name)
        for ((id, name) in steam) if (id != 228980 && !isTool(name)) seen["steam:$id"] = "s" to name
        for ((id, name) in added) if (!isTool(name)) seen["dd:$id"] = "d" to name
        val old = remembered()
        var kept = 0
        for ((gid, v) in old) if (gid !in seen && !isTool(v.second)) {
            seen[gid] = v
            if (have.add(gid)) {
                out.add(if (v.first == "s") Game(gid, v.second, "steam", steamAppId = gid.removePrefix("steam:").toIntOrNull() ?: 0) else Game(gid, v.second, "steam", titleId = gid.removePrefix("dd:")))
                if (Prefs.emuOverride(gid) == null) Prefs.setEmuOverride(gid, Emus.DROIDDECK.id); kept++
            }
        }
        if (seen.isNotEmpty()) remember(seen)
        log.add("Found: ${steam.size} Steam games, ${added.size} added games ($n new to ArmPlay)" + if (kept > 0) "; $kept kept from last time (DroidDeck wasn\u2019t readable for them now)" else "")
        report = log
    }

    private fun cacheFile(): File? = try { File(App.ctx.filesDir, "dd-found.txt") } catch (_: Exception) { null }
    private fun remembered(): Map<String, Pair<String, String>> {
        val text = (Prefs.p.getString("ddFound", "") ?: "").ifEmpty { try { cacheFile()?.takeIf { it.exists() }?.readText() ?: "" } catch (_: Exception) { "" } }
        val m = LinkedHashMap<String, Pair<String, String>>()
        for (l in text.lines()) { val p = l.split('\t'); if (p.size == 3) m[p[0]] = p[1] to p[2] }
        return m
    }
    private fun remember(m: Map<String, Pair<String, String>>) {
        val text = m.entries.joinToString("\n") { it.key + "\t" + it.value.first + "\t" + it.value.second.replace('\t', ' ').replace('\n', ' ') }
        Prefs.p.edit().putString("ddFound", text).commit()
        try { cacheFile()?.writeText(text) } catch (_: Exception) {}
    }

    private val nameRe = Regex(""""name"\s+"([^"]+)"""", RegexOption.IGNORE_CASE)
    private val idRe = Regex(""""appid"\s+"(\d+)"""", RegexOption.IGNORE_CASE)
    private val pathRe = Regex(""""path"\s+"([^"]+)"""", RegexOption.IGNORE_CASE)
    private fun manifest(t: String, into: MutableMap<Int, String>) {
        val id = idRe.find(t)?.groupValues?.get(1)?.toIntOrNull() ?: return
        val name = nameRe.find(t)?.groupValues?.get(1) ?: return
        into[id] = name
    }
    /** a steamapps folder ArmPlay can read directly (shared storage) */
    private fun readDir(dir: File, steam: MutableMap<Int, String>, log: MutableList<String>) {
        val files = dir.listFiles { f -> f.name.startsWith("appmanifest_") && f.name.endsWith(".acf") }
        log.add("  ${dir.path}: " + (files?.size?.let { "$it games" } ?: "can\u2019t open"))
        files?.forEach { f -> try { manifest(f.readText(), steam) } catch (_: Exception) {} }
    }

    private fun readTree(ctx: Context, tree: android.net.Uri, steam: MutableMap<Int, String>, added: MutableList<Pair<String, String>>, log: MutableList<String>) {
        val cr = ctx.contentResolver
        val base = android.provider.DocumentsContract.getTreeDocumentId(tree)      // DroidDeck's folder (its document ids are paths)
        log.add("Connected to: $base")
        fun read(path: String): String? = try {
            cr.openInputStream(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, path))?.use { String(it.readBytes()) }
        } catch (_: Exception) { null }
        fun list(path: String): List<Pair<String, String>>? = try {     // (name, document id); null = couldn't open
            val u = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, path)
            cr.query(u, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME, android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { c ->
                val r = ArrayList<Pair<String, String>>(); while (c.moveToNext()) r.add(c.getString(0) to c.getString(1)); r
            }
        } catch (_: Exception) { null }
        fun readApps(path: String) {
            val l = list(path)
            log.add("  $path: " + (l?.count { it.first.startsWith("appmanifest_") }?.let { "$it games" } ?: "can\u2019t open"))
            l?.forEach { (name, doc) -> if (name.startsWith("appmanifest_") && name.endsWith(".acf")) read(doc)?.let { manifest(it, steam) } }
        }
        val linux = "$base/files/linuxfs"
        val roots = listOf("$linux/root/.local/share/Steam", "$linux/root/.droiddeck-x64/.local/share/Steam")
        val shortcutIds = ArrayList<String>()
        val ext = Environment.getExternalStorageDirectory().absolutePath
        for (root in roots) {
            if (list(root) == null) { log.add("No Steam at $root"); continue }
            readApps("$root/steamapps")
            // the other libraries Steam knows about (an SD card, a folder on the phone's storage...), as DroidDeck maps them
            val vdf = read("$root/steamapps/libraryfolders.vdf") ?: read("$root/config/libraryfolders.vdf") ?: ""
            for (p in pathRe.findAll(vdf).map { it.groupValues[1].replace("\\\\", "/").trimEnd('/') }.distinct()) {
                when {
                    p == "/root/.local/share/Steam" || p == "/root/.droiddeck-x64/.local/share/Steam" -> {}
                    p.startsWith("/root/Storage") -> readDir(File(ext + p.removePrefix("/root/Storage"), "steamapps"), steam, log)
                    p.startsWith("/root/") -> readApps("$linux$p/steamapps")
                    p.startsWith("/storage/") || p.startsWith("/mnt/") || p.startsWith("/sdcard") -> readDir(File(p, "steamapps"), steam, log)
                    else -> log.add("  (a library at $p: not reachable)")
                }
            }
            // the games you added: their 64-bit ids, as DroidDeck's shortcuts file has them
            for ((_, acct) in list("$root/userdata") ?: emptyList()) read("$acct/config/.droiddeck-shortcuts.json")?.let { t ->
                try { JSONObject(t).optJSONObject("games")?.keys()?.forEach { shortcutIds.add(it) } } catch (_: Exception) {}
            }
        }
        val addedTxt = read("$base/files/session/added-games.json")
        log.add("Added games list: " + if (addedTxt == null) "none" else "found")
        addedTxt?.let { t ->
            val arr = try { JSONArray(t) } catch (_: Exception) { JSONArray() }
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val a32 = o.optLong("appid") and 0xFFFFFFFFL; val name = o.optString("name"); if (name.isEmpty() || a32 == 0L) continue
                // its long id: the one in the shortcuts file that matches, else Steam's usual form (app id in the top half)
                val id = shortcutIds.firstOrNull { k -> k.toULongOrNull()?.let { (it shr 32).toLong() == a32 || it.toLong() == a32 } == true }
                    ?: java.lang.Long.toUnsignedString((a32 shl 32) or 0x02000000L)
                added.add(id to name)
                // which store it came from, from what DroidDeck keeps about it (its program's path, launcher...)
                val all = o.toString().lowercase()
                val store = when {
                    "epic games" in all || "epicgames" in all || "legendary" in all || "heroic" in all -> "Epic Games"
                    "xboxgames" in all || "windowsapps" in all || "gamepass" in all || "xbox" in all -> "Xbox"
                    "gog galaxy" in all || "gog.com" in all || "/gog" in all || "\\gog" in all -> "GOG"
                    "ea games" in all || "origin" in all || "ea app" in all -> "EA"
                    "ubisoft" in all || "uplay" in all -> "Ubisoft"
                    "battle.net" in all -> "Battle.net"
                    "itch" in all -> "itch.io"
                    else -> null
                }
                if (store != null) Prefs.p.edit().putString("store:dd:$id", store).apply()
            }
        }
    }

    /** Steam libraries DroidDeck put on an SD card (shared storage that only the helper can read) */
    private fun readCards(steam: MutableMap<Int, String>, log: MutableList<String>) {
        if (!Adb.ready()) { log.add("SD card libraries: need the wireless-debugging helper"); return }
        val out = Adb.exec("for f in /storage/*/Android/data/com.droiddeck.launcher/files/steam/steamapps/appmanifest_*.acf; do [ -f \"\$f\" ] && echo '=====' && grep -iE '\"(appid|name)\"' \"\$f\"; done", 8000) ?: return
        val before = steam.size
        for (block in out.split("=====")) manifest(block, steam)
        log.add("SD card libraries: ${steam.size - before} games")
    }
}

/** Finds every game: ROMs per console folder, Steam games you added, and Android games. */
/**
 * GameNative keeps its library (Steam, Epic, GOG, Amazon, EA, Ubisoft and your own games) in its private storage, which no other app can read.
 * What it does offer is "Export for frontend" on each game: a small file named after the game (Hades.steam, Alan Wake.epic, My Game.pcgame...)
 * holding the game's id. ArmPlay picks those files up from a GameNative folder in your games folder (or a PC folder), and starts each game in
 * GameNative with its id and store.
 */
object GameNativeLib {
    private val SOURCES = mapOf("steam" to "STEAM", "epic" to "EPIC", "gog" to "GOG", "amazon" to "AMAZON", "ea" to "EA", "ubisoft" to "UBISOFT", "pcgame" to "CUSTOM_GAME", "custom_game" to "CUSTOM_GAME")
    private val STORE = mapOf("STEAM" to "Steam", "EPIC" to "Epic Games", "GOG" to "GOG", "AMAZON" to "Amazon", "EA" to "EA", "UBISOFT" to "Ubisoft", "CUSTOM_GAME" to "PC")
    /** the folders looked in, inside your games folder */
    val FOLDERS = listOf("GameNative", "gamenative", "PC", "pc", "Windows", "windows", "Steam", "steam")
    fun find(out: MutableList<Game>) {
        val have = out.map { it.id }.toHashSet()
        val root = File(Prefs.romDir)
        for (dn in FOLDERS) {
            val d = File(root, dn); if (!d.isDirectory) continue
            for (f in d.listFiles().orEmpty()) {
                val src = SOURCES[f.extension.lowercase()] ?: continue
                val id = try { f.readText().trim() } catch (_: Exception) { continue }
                val num = id.toIntOrNull() ?: continue
                val name = f.nameWithoutExtension.trim(); if (name.isEmpty()) continue
                // a Steam game DroidDeck already brought in is the same game: kept once
                val gid = if (src == "STEAM") "steam:$num" else "gn:${src}_$num"
                if (!have.add(gid)) continue
                out.add(Game(gid, name, "steam", steamAppId = if (src == "STEAM") num else 0, titleId = "$src:$num"))
                Prefs.p.edit().putString("store:$gid", STORE[src] ?: "PC").apply()
                if (Prefs.emuOverride(gid) == null) Prefs.setEmuOverride(gid, Emus.GAMENATIVE.id)
            }
        }
    }
}

object Scanner {
    private val TAGS = Regex("""\s*[\(\[][^\)\]]*[\)\]]""")
    private val DUMP_ID = Regex("""^[0-9A-Fa-f]{16}(\.[0-9A-Fa-f]{1,8})?[\s._-]*""")
    private val RELEASE_NO = Regex("""^\d{1,5}\s*-\s+""")

    /** "Mario Kart Wii (USA) [RMCE01].rvz" -> "Mario Kart Wii" */
    fun cleanName(file: String): String {
        var n = file
        val dot = n.lastIndexOf('.'); if (dot > 0) n = n.substring(0, dot)
        if (n.endsWith(".nkit", true)) n = n.dropLast(5)
        if (n.endsWith(".dec", true)) n = n.dropLast(4)          // a decrypted PS3 disc ("Game.dec.iso")
        n = TAGS.replace(n, "").replace('_', ' ').trim()
        n = DUMP_ID.replace(n, "")                         // "0004000000041700.00000002 Metroid..." (3DS title ID + version)
        n = RELEASE_NO.replace(n, "")                      // "0479 - New Super Mario Bros." (DS/GBA release number)
        n = n.replace("\u00AE", "").replace("\u2122", "").replace("\u00A9", "").replace(Regex("\\s+"), " ").trim()
        return if (n.isEmpty()) file else n
    }

    /** a fresh ROMs folder: Internal storage > ROMs > one folder per console (and BIOS), so you know where each console's games go */
    val STARTER = listOf("NES", "SNES", "N64", "GB", "GBC", "GBA", "DS", "3DS", "GameCube", "Wii", "Wii U", "Switch", "PS1", "PS2", "PSP", "Genesis", "Arcade")          // (BIOS, saves and the rest go in Game Data)
    private fun starterFolders(root: File) {
        try {
            if (root.isDirectory && root.listFiles()?.any { it.isDirectory } == true) return          // already set up (yours stays exactly as it is)
            for (n in STARTER) File(root, n).mkdirs()
        } catch (_: Exception) { }
    }
    fun scan(ctx: Context): MutableList<Game> {
        val out = ArrayList<Game>()
        val root = File(Prefs.romDir)
        starterFolders(root)
        root.listFiles()?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            val sys = Systems.forFolder(dir.name) ?: return@forEach
            scanSystem(sys, dir, out)
        }
        // Steam games and apps you added
        val a = Prefs.added()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            when (o.optString("type")) {
                "steam" -> out.add(Game("steam:" + o.getInt("appid"), o.optString("name"), "steam", steamAppId = o.getInt("appid")))
                "app" -> if (isInstalled(ctx, o.optString("pkg"))) out.add(Game("app:" + o.optString("pkg"), o.optString("name"), "android", pkg = o.optString("pkg")))
            }
        }
        // DroidDeck's installed games (its Steam library and the games you added to it), if DroidDeck is installed
        if (Emus.DROIDDECK.installedPackage(ctx) != null) DroidDeck.find(ctx, out)
        if (Emus.GAMENATIVE.installedPackage(ctx) != null) GameNativeLib.find(out)
        // your PC (Moonlight), once you've told ArmPlay its name
        if (Prefs.pcName.isNotBlank()) out.add(Game("pc:remote", "My PC", "pc", pkg = Emus.MOONLIGHT.installedPackage(ctx)))
        // installed Android games (Play Store category "Game"), emulators left out
        if (Prefs.autoAndroidGames) {
            val have = out.mapNotNull { it.pkg }.toHashSet()
            val pm = ctx.packageManager
            val launchable = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            for (ri in launchable) {
                val ai = ri.activityInfo.applicationInfo
                val pkg = ai.packageName
                if (pkg in have || pkg in Emus.emulatorPackages) continue
                @Suppress("DEPRECATION")
                val isGame = ai.category == ApplicationInfo.CATEGORY_GAME || (ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                if (!isGame) continue
                have.add(pkg)
                out.add(Game("app:$pkg", ri.loadLabel(pm).toString(), "android", pkg = pkg))
            }
        }
        val removed = Prefs.removed()
        out.removeAll { it.id in removed || DroidDeck.isTool(it.name) }          // translation layers and runtimes are never games
        out.forEach { Prefs.loadStats(it); Prefs.p.getString("name:${it.id}", null)?.let { n -> it.name = n } }
        return out
    }

    private fun scanSystem(sys: GameSystem, dir: File, out: MutableList<Game>) {
        val files = dir.listFiles() ?: return
        // multi-disc PS1 games: if there's a .m3u, don't also list its discs
        val m3uNames = files.filter { it.extension.equals("m3u", true) }.map { cleanName(it.name).lowercase() }.toSet()
        val seen = HashSet<String>()
        for (f in files.sortedBy { it.name.lowercase() }) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                if (sys.folderGames) ps3Folder(f)?.let { out.add(it) }
                else if (sys.id == "wiiu") {
                    // unpacked Wii U game: <name>/code/*.rpx
                    File(f, "code").listFiles()?.firstOrNull { it.extension.equals("rpx", true) }?.let { out.add(romGame(sys, it, f.name)) }
                        ?: f.listFiles()?.firstOrNull { it.isFile && it.extension.lowercase() in sys.extensions }?.let { out.add(romGame(sys, it, f.name)) }
                } else if (sys.id == "switch") {
                    // one folder per game: the base game is usually the biggest file
                    f.listFiles()?.filter { it.isFile && it.extension.lowercase() in sys.extensions }?.maxByOrNull { it.length() }
                        ?.let { out.add(romGame(sys, it, null)) }
                }
                continue
            }
            val ext = f.name.substringAfterLast('.', "").lowercase()
            if (ext !in sys.extensions) continue
            if (sys.id == "psx" && ext != "m3u" && cleanName(f.name).lowercase() in m3uNames) continue
            if (sys.id == "psx" && ext == "bin" ) continue                    // .cue points at them
            if (sys.id == "switch" && ext == "nsp" && Regex("""\[[0-9A-Fa-f]{13}8\d{2}\]""").containsMatchIn(f.name)) continue // updates / DLC files
            when {
                sys.id == "vita" -> vitaGame(f)?.let { out.add(it) }
                sys.id == "ps3" -> out.add(romGame(sys, f, null))
                else -> {
                    val g = romGame(sys, f, null)
                    if (seen.add(g.name.lowercase())) out.add(g)       // same game in two formats: list it once
                }
            }
        }
    }

    private fun romGame(sys: GameSystem, f: File, nameOverride: String?) =
        Game("rom:" + f.absolutePath, nameOverride?.let { cleanName(it) } ?: cleanName(f.name), sys.id, path = f.absolutePath)

    // ---- PS Vita: started by title ID, which lives in the game's param.sfo (or a .psvita file) ----
    private fun vitaGame(f: File): Game? {
        val ext = f.extension.lowercase()
        var title: String? = null; var tid: String? = null
        if (ext == "psvita") tid = try { f.readText().trim().take(9) } catch (_: Exception) { null }
        else try {
            ZipFile(f).use { z ->
                val e = z.getEntry("sce_sys/param.sfo") ?: return@use
                val sfo = readSfo(z.getInputStream(e))
                title = sfo["TITLE"]; tid = sfo["TITLE_ID"]
            }
        } catch (_: Exception) { }
        if (tid == null) tid = Regex("""[A-Z]{4}\d{5}""").find(f.name)?.value
        if (tid == null) return null
        return Game("rom:" + f.absolutePath, title?.replace('\n', ' ') ?: cleanName(f.name), "vita", path = f.absolutePath, titleId = tid)
    }

    // ---- PS3 folder games: <name>/PS3_GAME/PARAM.SFO ----
    private fun ps3Folder(d: File): Game? {
        val sfoFile = listOf(File(d, "PS3_GAME/PARAM.SFO"), File(d, "PARAM.SFO")).firstOrNull { it.isFile } ?: return null
        val sfo = try { sfoFile.inputStream().use { readSfo(it) } } catch (_: Exception) { emptyMap() }
        return Game("rom:" + d.absolutePath, sfo["TITLE"]?.replace('\n', ' ') ?: cleanName(d.name), "ps3", path = d.absolutePath, titleId = sfo["TITLE_ID"])
    }

    /** Sony's PARAM.SFO key/value format */
    fun readSfo(ins: InputStream): Map<String, String> {
        val b = ins.readBytes()
        if (b.size < 20 || b[0].toInt() != 0 || b[1].toInt().toChar() != 'P') return emptyMap()
        fun u16(o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
        fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)
        val keys = u32(8); val data = u32(12); val n = u32(16)
        val m = HashMap<String, String>()
        for (i in 0 until n) {
            val e = 20 + i * 16
            if (e + 16 > b.size) break
            val ko = keys + u16(e); val fmt = u16(e + 2); val len = u32(e + 4); val off = data + u32(e + 12)
            var ke = ko; while (ke < b.size && b[ke].toInt() != 0) ke++
            val key = String(b, ko, ke - ko, Charsets.UTF_8)
            if (fmt == 0x0204 && off + len <= b.size) m[key] = String(b, off, len, Charsets.UTF_8).trimEnd('\u0000')
        }
        return m
    }
}
