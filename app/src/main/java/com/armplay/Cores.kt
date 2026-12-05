package com.armplay

import android.content.Context
import android.os.Build
import com.swordfish.libretrodroid.Variable
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * ArmPlay's own emulators: libretro cores, run inside ArmPlay (by LibretroDroid, the library Lemuroid is built on).
 * Nothing to set up: a console's core downloads the first time you play one of its games (from the builds Lemuroid
 * tests with this same library), and is kept in ArmPlay's own storage from then on.
 */
object Cores {
    /** one core: its libretro name, what it's called, its settings, and how big the download is (shown while it comes in) */
    class Core(val name: String, val label: String, val kb: Int, val vars: List<Pair<String, String>> = emptyList(), val experimental: Boolean = false,
               val zipUrl: String? = null, val fixedVer: String? = null, val legacy: Boolean = false) {          // (legacy: an older one kept as a choice, named after itself)          // (a core from its own project's release, not LemuroidCores: a zip, kept in its own folder, never swapped by the updates)
        val file get() = "lib${name}_libretro_android.so"
    }
    private const val FIRST = "1.17.0"          // the LemuroidCores release ArmPlay started with (tested with LibretroDroid 0.14)
    /** the cores' version in use: FIRST until an update arrives (kept in a file, so the game's own process sees a change at once) */
    private fun verFile(ctx: Context) = File(ctx.filesDir, "cores/version.txt")
    fun version(ctx: Context): String = try { verFile(ctx).readText().trim().ifEmpty { FIRST } } catch (_: Exception) { FIRST }
    private const val PPSSPP_ASSETS = "1.15"

    val FCEUMM = Core("fceumm", "FCEUmm", 1200)
    val SNES9X = Core("snes9x", "Snes9x", 2600)
    val GAMBATTE = Core("gambatte", "Gambatte", 1100, listOf("gambatte_gb_colorization" to "internal", "gambatte_gb_internal_palette" to "GB - Pocket"))
    val MGBA = Core("mgba", "mGBA", 1200)
    val MUPEN = Core("mupen64plus_next_gles3", "Mupen64Plus", 6000, listOf("mupen64plus-43screensize" to "320x240", "mupen64plus-FrameDuping" to "True"))
    val MELONDS = Core("melonds", "old melonDS", 2000, listOf("melonds_number_of_screen_layouts" to "1", "melonds_touch_mode" to "Touch", "melonds_threaded_renderer" to "enabled"), legacy = true)          // (the old libretro melonDS: kept as a choice; melonDS DS is the default since 2026-12-05)
    val PCSX = Core("pcsx_rearmed", "PCSX ReARMed", 1500, listOf("pcsx_rearmed_drc" to "disabled"))
    val PPSSPP = Core("ppsspp", "PPSSPP", 22000, listOf("ppsspp_frame_duplication" to "enabled"))
    val GENESIS = Core("genesis_plus_gx", "Genesis Plus GX", 3000)
    val STELLA = Core("stella", "Stella", 2500)
    val PROSYSTEM = Core("prosystem", "ProSystem", 300)
    val HANDY = Core("handy", "Handy", 400, listOf("handy_rot" to "None", "handy_refresh_rate" to "60"))
    val PCE = Core("mednafen_pce_fast", "Beetle PCE Fast", 1200)
    val NGP = Core("mednafen_ngp", "Beetle NeoPop", 600)
    val WSWAN = Core("mednafen_wswan", "Beetle Cygne", 600, listOf("wswan_rotate_display" to "landscape"))
    val FBNEO = Core("fbneo", "FBNeo", 30000)
    val CITRA = Core("citra", "Citra", 26000, listOf("citra_use_acc_mul" to "disabled", "citra_touch_touchscreen" to "enabled", "citra_mouse_touchscreen" to "disabled",
        "citra_render_touchscreen" to "disabled", "citra_use_hw_shader_cache" to "disabled"), experimental = true)
    // Azahar (Citra's successor), from Azahar's own release (arm64 only). It draws with Vulkan (as in the Azahar app: its OpenGL ES path is much
    // slower, and on some phones doesn't run at all); LibretroDroid's VulkanBridge hands each frame on to OpenGL. Game menu > Advanced settings can
    // still switch it to OpenGL. An experiment: the old Citra stays the default
    private const val AZAHAR_VER = "2126.2"
    val AZAHAR = Core("azahar", "Azahar", 11500, listOf("citra_graphics_api" to "Vulkan", "citra_shaders_accurate_mul" to "disabled",
        "citra_enable_touch_touchscreen" to "enabled", "citra_enable_mouse_touchscreen" to "disabled", "citra_use_disk_shader_cache" to "enabled",
        "citra_use_libretro_save_path" to "LibRetro Default", "citra_use_cpu_jit" to "enabled"), experimental = true,
        zipUrl = "https://github.com/azahar-emu/azahar/releases/download/$AZAHAR_VER/azahar-libretro-android-arm64-v8a-$AZAHAR_VER.zip", fixedVer = "azahar-$AZAHAR_VER")

    // melonDS DS: the newer libretro build of melonDS (the old "melonds" core is years behind; its 3D shows black specks in some games,
    // Mario Kart DS above all). From libretro's own nightly build (arm64), downloaded once and kept. An experiment beside the old one
    val MELONDSDS = Core("melondsds", "melonDS DS", 2100, listOf("melonds_render_mode" to "software", "melonds_threaded_renderer" to "enabled",
        "melonds_touch_mode" to "auto", "melonds_number_of_screen_layouts" to "1", "melonds_screen_layout1" to "top-bottom"),
        zipUrl = "https://buildbot.libretro.com/nightly/android/latest/arm64-v8a/melondsds_libretro_android.so.zip", fixedVer = "melondsds-1")

    private fun abi(): String = if (Build.SUPPORTED_ABIS.contains("arm64-v8a")) "arm64-v8a" else if (Build.SUPPORTED_ABIS.contains("armeabi-v7a")) "armeabi-v7a" else Build.SUPPORTED_ABIS.first()
    private fun dir(ctx: Context, v: String = version(ctx)) = File(ctx.filesDir, "cores/$v").apply { mkdirs() }
    fun file(ctx: Context, c: Core, v: String = version(ctx)) = File(dir(ctx, c.fixedVer ?: v), c.file)
    fun have(ctx: Context, c: Core, v: String = version(ctx)) = file(ctx, c, v).let { it.exists() && it.length() > 10_000 }
    /** the version before the last update (null: never updated) */
    fun previous(ctx: Context): String? = try { File(ctx.filesDir, "cores/previous.txt").readText().trim().ifEmpty { null } } catch (_: Exception) { null }
    // a game kept on an older version (its save states were made with it and the new one can't open them): "core_game" -> version
    private fun pinFile(ctx: Context, key: String) = File(ctx.filesDir, "cores/pins/$key")
    fun pinned(ctx: Context, key: String): String? = try { pinFile(ctx, key).readText().trim().ifEmpty { null } } catch (_: Exception) { null }
    fun pin(ctx: Context, key: String, v: String) { try { pinFile(ctx, key).apply { parentFile?.mkdirs() }.writeText(v) } catch (_: Exception) { } }
    fun unpin(ctx: Context, key: String) { pinFile(ctx, key).delete() }
    private fun pinnedVersions(ctx: Context): Set<String> = File(ctx.filesDir, "cores/pins").listFiles()?.mapNotNull { try { it.readText().trim() } catch (_: Exception) { null } }?.toSet() ?: emptySet()
    /** a console's own folder in Game Data, named like its folder in your ROMs folder ("Game Data/GBA" beside "ROMs/GBA"), never in ROMs itself */
    fun consoleData(sys: String): File {
        val s = Systems.byId(sys)
        val name = File(Prefs.romDir).listFiles()?.firstOrNull { it.isDirectory && s != null && it.name.lowercase().trim() in s.folders }?.name ?: s?.name ?: sys
        return File(Prefs.dataDir, name).apply { mkdirs() }
    }
    /** BIOS files go straight in the console's Game Data folder (Game Data/PS1/scph5501.bin) */
    fun systemDir(sys: String): File = consoleData(sys)
    /** the PSP core's system folder: inside ArmPlay (it holds the PPSSPP files ArmPlay downloads; the PSP needs no BIOS) */
    fun pspSystem(ctx: Context): File = File(ctx.filesDir, "system").apply { mkdirs() }
    /** the game's own saves: Game Data/<console>/Saves */
    fun savesDir(sys: String): File = File(consoleData(sys), "Saves").apply { mkdirs() }
    /** save states: Game Data/<console>/States */
    fun statesDir(sys: String): File = File(consoleData(sys), "States").apply { mkdirs() }
    fun variables(c: Core): Array<Variable> = c.vars.map { Variable(it.first, it.second) }.toTypedArray()

    /** downloads the core if it isn't here yet (and PPSSPP's own files): progress 0..1; false if it couldn't */
    fun ensure(ctx: Context, c: Core, v: String = version(ctx), progress: (Float) -> Unit): Boolean {
        if (!have(ctx, c, v)) {
            val out = file(ctx, c, v); val tmp = File(out.path + ".part")
            if (c.zipUrl != null) {          // the core inside its project's zip
                val zip = File(ctx.cacheDir, "${c.name}-core.zip")
                try {
                    if (!download(c.zipUrl, zip, c.kb * 1024L, progress)) return false
                    var found = false
                    ZipInputStream(zip.inputStream().buffered()).use { z ->
                        while (!found) { val e = z.nextEntry ?: break
                            if (!e.isDirectory && e.name.endsWith(".so")) { tmp.outputStream().use { z.copyTo(it) }; found = true } }
                    }
                    if (!found || !tmp.renameTo(out)) { tmp.delete(); return false }
                } catch (_: Exception) { tmp.delete(); return false } finally { zip.delete() }
            } else {
                val url = coreUrl(v, c)          // (an older version too: its release never changes, so it can always be fetched again)
                if (!download(url, tmp, c.kb * 1024L, progress) || !tmp.renameTo(out)) { tmp.delete(); return false }
            }
        }
        if (c === PPSSPP) {
            val assets = File(pspSystem(ctx), "PPSSPP")          // PSP's own files: kept inside ArmPlay (a PPSSPP folder of yours is never touched)
            if (!File(assets, ".done$PPSSPP_ASSETS").exists()) {
                val zip = File(ctx.cacheDir, "ppsspp.zip")
                if (!download("https://github.com/Swordfish90/LemuroidCores/raw/$PPSSPP_ASSETS/assets/ppsspp.zip", zip, 6_000_000L) { progress(0.9f + it * 0.1f) }) return false
                try {
                    assets.deleteRecursively(); assets.mkdirs()
                    ZipInputStream(zip.inputStream().buffered()).use { z ->
                        while (true) {
                            val e = z.nextEntry ?: break
                            val f = File(assets, e.name); if (!f.canonicalPath.startsWith(assets.canonicalPath)) continue          // (no paths outside the folder)
                            if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) } }
                        }
                    }
                    File(assets, ".done$PPSSPP_ASSETS").createNewFile()
                } catch (_: Exception) { return false } finally { zip.delete() }
            }
        }
        return true
    }
    private fun coreUrl(v: String, c: Core) = "https://github.com/Swordfish90/LemuroidCores/raw/$v/lemuroid_core_${c.name}/src/main/jniLibs/${abi()}/${c.file}"
    private val ALL get() = listOf(FCEUMM, SNES9X, GAMBATTE, MGBA, MUPEN, MELONDS, PCSX, PPSSPP, GENESIS, STELLA, PROSYSTEM, HANDY, PCE, NGP, WSWAN, FBNEO, CITRA)

    // ---------- updates: on their own, in the background, about once a day ----------
    // A newer LemuroidCores release (the builds Lemuroid itself tests): every core you already have is downloaded again from it into a
    // new folder, and only when they have ALL arrived does ArmPlay switch over (a half-finished update never leaves you without a core).
    // Never while a game is open. A core the new release doesn't have keeps its current copy.
    private fun newer(a: String, b: String): Boolean {          // is a newer than b ("1.18.1" > "1.17.0")
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }
    @Volatile private var updating = false
    fun updateIfDue(ctx: Context) {
        val stamp = File(ctx.filesDir, "cores/checked")
        if (updating || System.currentTimeMillis() - stamp.lastModified() < 20L * 3600 * 1000) return
        updating = true
        Thread({ try { update(ctx); stamp.parentFile?.mkdirs(); stamp.writeText(""); stamp.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) { } finally { updating = false } }, "cores-update").start()
    }
    private fun update(ctx: Context) {
        val cur = version(ctx)
        val owned = ALL.filter { have(ctx, it) }
        if (owned.isEmpty()) return          // nothing downloaded yet: the first game simply gets the newest
        val c = URL("https://api.github.com/repos/Swordfish90/LemuroidCores/tags?per_page=30").openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 20000; c.setRequestProperty("User-Agent", "ArmPlay")
        if (c.responseCode != 200) { c.disconnect(); return }
        val body = c.inputStream.bufferedReader().readText(); c.disconnect()
        val tags = org.json.JSONArray(body).let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("name") } }.filter { Regex("""\d+\.\d+(\.\d+)?""").matches(it) }
        val best = tags.filter { newer(it, cur) }.maxWithOrNull { a, b -> if (newer(a, b)) 1 else if (newer(b, a)) -1 else 0 } ?: return
        if (PlayActivity.alive(ctx)) return          // a game is open: next time
        val to = dir(ctx, best)
        for (core in owned) {
            val out = File(to, core.file); if (out.exists() && out.length() > 10_000) continue
            val tmp = File(out.path + ".part")
            if (download(coreUrl(best, core), tmp, core.kb * 1024L) { } && tmp.renameTo(out)) continue
            tmp.delete()
            file(ctx, core, cur).copyTo(out, overwrite = true)          // not in the new release (or it failed): keep the one you have
        }
        if (PlayActivity.alive(ctx)) return
        verFile(ctx).writeText(best)
        File(ctx.filesDir, "cores/previous.txt").writeText(cur)
        // the one before stays (a save state that only it can open can still go back to it), and any a game is kept on; older ones go
        val keep = setOf(best, cur) + pinnedVersions(ctx)
        File(ctx.filesDir, "cores").listFiles()?.forEach { if (it.isDirectory && it.name != "pins" && it.name !in keep && !it.name.startsWith("azahar-") && !it.name.startsWith("melondsds-")) it.deleteRecursively() }
        CrashLog.note(ctx, "Emulators updated: $cur -> $best (${owned.joinToString { it.label }})")
    }
    private fun download(url: String, out: File, guess: Long, progress: (Float) -> Unit): Boolean { return try {
        var u = URL(url); var c: HttpURLConnection
        var hops = 0
        while (true) {          // GitHub sends large files on to its media server
            c = u.openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = false; c.setRequestProperty("User-Agent", "ArmPlay")
            val code = c.responseCode
            if (code in 300..399 && hops++ < 5) { u = URL(u, c.getHeaderField("Location")); c.disconnect(); continue }
            if (code != 200) { c.disconnect(); return false }
            break
        }
        val total = c.contentLengthLong.takeIf { it > 0 } ?: guess
        var got = 0L; var last = 0L
        c.inputStream.use { i -> out.outputStream().use { o ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); got += n
                if (got - last > 200_000) { last = got; progress((got.toFloat() / total).coerceAtMost(0.99f)) } }
        } }
        c.disconnect()
        got > 1000
    } catch (_: Exception) { false } }
}
