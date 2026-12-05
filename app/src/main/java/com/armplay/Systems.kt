package com.armplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File

/*
 * Which emulator plays which console, and exactly how to ask each one to open ONE game.
 *
 * Every game is opened inside the real emulator app (never a built-in core), the same way the
 * emulator's own game list would open it, so saves, DLC, updates and per-game settings all keep
 * working. The launch details come from how each emulator's source code reads its start intent.
 */

/** How the game file is handed over. */
enum class Hand {
    SAF,        // content://com.android.externalstorage.documents/... (the emulator must have your ROMs folder added)
    PROVIDER,   // ArmPlay lends that one file for the launch (works even if the emulator never saw the folder)
    PATH,       // a plain /storage/emulated/0/... path
}

class Emu(
    val id: String,
    val name: String,
    val packages: List<String>,        // first one that's installed wins
    val activity: String,              // full class name, or ".Something" (relative to the first package)
    val build: (Intent, Game, Context) -> Unit,
    val perGame: Boolean = true,       // false: the emulator can't be told which game to start
) {
    fun installedPackage(ctx: Context): String? = packages.firstOrNull { isInstalled(ctx, it) }
}

fun isInstalled(ctx: Context, pkg: String): Boolean =
    try { ctx.packageManager.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }

/** content:// URI for a file on shared storage, as the system's file picker would give it. */
fun safUri(path: String): Uri {
    val primary = "/storage/emulated/0/"
    val docId = if (path.startsWith(primary)) "primary:" + path.removePrefix(primary)
    else {
        // SD card: /storage/XXXX-XXXX/ROMs/... -> XXXX-XXXX:ROMs/...
        val rest = path.removePrefix("/storage/")
        val vol = rest.substringBefore('/')
        "$vol:" + rest.substringAfter('/')
    }
    return Uri.parse("content://com.android.externalstorage.documents/document/" + Uri.encode(docId))
}

/** the same file as a "tree" URI under your ROMs folder: works in emulators that were given that folder */
fun safTreeUri(path: String): Uri {
    fun docId(p: String): String {
        val primary = "/storage/emulated/0/"
        if (p.startsWith(primary)) return "primary:" + p.removePrefix(primary).trimEnd('/')
        val rest = p.removePrefix("/storage/"); return rest.substringBefore('/') + ":" + rest.substringAfter('/', "").trimEnd('/')
    }
    return android.provider.DocumentsContract.buildDocumentUriUsingTree(
        android.provider.DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", docId(Prefs.romDir)), docId(path))
}

/**
 * The URI an emulator gets for a game file.
 * Default: ArmPlay lends the file itself for this launch (no setup inside each emulator).
 * Settings > "How games are handed over" can switch to the emulator's own folder access instead.
 */
fun gameUri(i: Intent, path: String): Uri {
    if (Prefs.handoff == 1) return safTreeUri(path)
    val u = providerUri(path)
    i.clipData = android.content.ClipData.newRawUri("game", u)        // the grant also covers URIs passed as extras
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return u
}

fun providerUri(path: String): Uri = Uri.parse("content://${GameFileProvider.AUTHORITY}/f" + Uri.encode(path, "/"))

private fun fileData(i: Intent, g: Game, how: Hand) {
    val p = g.path ?: return
    when (how) {
        Hand.SAF -> i.data = gameUri(i, p)
        Hand.PROVIDER -> { val u = providerUri(p); i.data = u; i.clipData = android.content.ClipData.newRawUri("game", u); i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        Hand.PATH -> i.data = Uri.parse(p)
    }
}
private fun clearTask(i: Intent) { i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) }

/** ArmPlay's own emulator (a libretro core run inside ArmPlay): always there, nothing to install or set up */
private fun builtin(c: Cores.Core) = Emu("armplay-${c.name}", if (c.experimental) "ArmPlay (${c.label}, experimental)" else if (c.legacy) "ArmPlay (${c.label})" else "ArmPlay",
    listOf("com.armplay"), "com.armplay.PlayActivity",
    { i, g, _ -> i.putExtra("core", c.name).putExtra("path", g.path).putExtra("sys", g.system).putExtra("name", g.name).putExtra("id", g.id) })

private fun retroarch(core: String) = Emu("retroarch-$core", "RetroArch",
    listOf("com.retroarch.aarch64", "com.retroarch", "com.retroarch.ra32"),
    "com.retroarch.browser.retroactivity.RetroActivityFuture",
    { i, g, _ ->
        val pkg = i.component?.packageName ?: "com.retroarch.aarch64"
        RetroLink.enable(pkg)          // so ArmPlay can read race places, times and scores while it plays
        i.putExtra("ROM", g.path)
        i.putExtra("LIBRETRO", "/data/data/$pkg/cores/${core}_libretro_android.so")
        i.putExtra("CONFIGFILE", "/storage/emulated/0/Android/data/$pkg/files/retroarch.cfg")
        i.putExtra("QUITFOCUS", "")
        clearTask(i)
    })

object Emus {
    val DOLPHIN = Emu("dolphin", "Dolphin", listOf("org.dolphinemu.dolphinemu", "org.dolphinemu.handheld", "org.dolphinemu.mmjr"),
        "org.dolphinemu.dolphinemu.ui.main.MainActivity", { i, g, _ ->
            // Dolphin reads intent.data first (content URI), then the "AutoStartFile" extra (StartupHandler.kt)
            i.action = Intent.ACTION_MAIN
            i.putExtra("AutoStartFile", gameUri(i, g.path!!).toString())
        })
    val AZAHAR = Emu("azahar", "Azahar", listOf("org.azahar_emu.azahar", "io.github.lime3ds.android", "io.github.azaharplus.android"),
        "org.citra.citra_emu.activities.EmulationActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.SAF); clearTask(i)
        })
    val CITRA = Emu("citra", "Citra", listOf("org.citra.citra_emu", "org.citra.citra_emu.canary"),
        "org.citra.citra_emu.activities.EmulationActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.SAF); clearTask(i)
        })
    val EDEN = Emu("eden", "Eden", listOf("dev.eden.eden_emulator", "dev.eden.eden_emulator.nightly", "dev.legacy.eden_emulator"),
        "org.yuzu.yuzu_emu.activities.EmulationActivity", { i, g, _ ->
            // Eden starts a game from this action + the game's URI (same as ES-DE / Daijishou)
            i.action = "android.nfc.action.TECH_DISCOVERED"; fileData(i, g, Hand.PROVIDER)
        })
    val SUYU = Emu("suyu", "suyu", listOf("dev.suyu.suyu_emu", "org.suyu.suyu_emu"),
        "dev.suyu.suyu_emu.activities.EmulationActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.PROVIDER)
        })
    val CITRON = Emu("citron", "Citron", listOf("org.citron.citron_emu"),
        "org.citron.citron_emu.activities.EmulationActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.PROVIDER)
        })
    val CEMU = Emu("cemu", "Cemu", listOf("info.cemu.cemu"),
        "info.cemu.cemu.emulation.EmulationActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.SAF); clearTask(i)
        })
    val PPSSPP = Emu("ppsspp", "PPSSPP", listOf("org.ppsspp.ppssppgold", "org.ppsspp.ppsspp"),
        "org.ppsspp.ppsspp.PpssppActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.SAF)
        })
    val VITA3K = Emu("vita3k", "Vita3K", listOf("org.vita3k.emulator", "org.vita3kplus.emulator"),
        "org.vita3k.emulator.Emulator", { i, g, _ ->
            // Vita games are installed inside Vita3K and started by title ID ("-r PCSE00000")
            i.putExtra("AppStartParameters", arrayOf("-r", g.titleId ?: ""))
        })
    val APS3E = Emu("aps3e", "aPS3e", listOf("aenu.aps3e"),
        "aenu.aps3e.EmulatorActivity", { i, g, _ ->
            i.action = "aenu.intent.action.APS3E"
            val p = g.path!!
            if (File(p).isDirectory) i.putExtra("game_dir", p) else i.putExtra("iso_uri", gameUri(i, p).toString())
        })
    val ARMSX3 = Emu("armsx3", "ARMSX3", listOf("com.armsx3", "com.armsx3.play"),
        "com.armsx2.Main", { i, g, _ ->
            val p = g.path!!
            if (File(p).isDirectory) i.putExtra("path", p) else i.data = Uri.parse(p)
        })
    val RPCSX = Emu("rpcsx", "RPCSX", listOf("net.rpcsx"), "", { _, _, _ -> }, perGame = false)
    val NETHERSX2 = Emu("nethersx2", "NetherSX2", listOf("xyz.aethersx2.android", "xyz.aethersx2.tturnip", "xyz.aethersx2.cturnip"),
        "xyz.aethersx2.android.EmulationActivity", { i, g, _ ->
            i.action = Intent.ACTION_MAIN; i.putExtra("bootPath", gameUri(i, g.path!!).toString()); clearTask(i)
        })
    val ARMSX2 = Emu("armsx2", "ARMSX2", listOf("com.armsx2", "come.nanodata.armsx2"),
        "com.armsx2.Main", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.SAF); clearTask(i)
        })
    val DUCKSTATION = Emu("duckstation", "DuckStation", listOf("com.github.stenzek.duckstation"),
        "com.github.stenzek.duckstation.EmulationActivity", { i, g, _ ->
            i.putExtra("bootPath", g.path); clearTask(i)
        })
    val MELONDS = Emu("melonds", "melonDS", listOf("me.magnum.melonds", "me.magnum.melonds.nightly"),
        "me.magnum.melonds.ui.emulator.EmulatorActivity", { i, g, _ ->
            i.action = (i.component?.packageName ?: "me.magnum.melonds") + ".LAUNCH_ROM"
            i.putExtra("uri", gameUri(i, g.path!!).toString())
        })
    val DRASTIC = Emu("drastic", "DraStic", listOf("com.dsemu.drastic"),
        "com.dsemu.drastic.DraSticActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW; fileData(i, g, Hand.SAF); clearTask(i)
        })
    // Lemuroid only opens games by its own internal library number, so it can't be pointed at one file.
    val LEMUROID = Emu("lemuroid", "Lemuroid", listOf("com.swordfish.lemuroid"), "", { _, _, _ -> }, perGame = false)

    // PC / Steam games
    val GAMENATIVE = Emu("gamenative", "GameNative", listOf("app.gamenative"),
        "app.gamenative.MainActivity", { i, g, _ ->
            i.action = "app.gamenative.LAUNCH_GAME"
            // a game GameNative exported ("SOURCE:id" in titleId: Epic, GOG, Amazon, EA, Ubisoft, your own games), else a Steam game by its app id
            val gn = g.titleId?.split(':')?.takeIf { it.size == 2 && it[1].toIntOrNull() != null && it[0].all { c -> c.isUpperCase() || c == '_' } }
            i.putExtra("app_id", gn?.get(1)?.toInt() ?: g.steamAppId)
            i.putExtra("game_source", gn?.get(0) ?: "STEAM")
        })
    // DroidDeck opens one game from a link: droiddeck://game/<id>. Steam games use their Steam app id; games you added to
    // DroidDeck yourself (non-Steam shortcuts) use the long id from its .droiddeck-shortcuts.json (kept in titleId)
    val DROIDDECK = Emu("droiddeck", "DroidDeck", listOf("com.droiddeck.launcher"),
        "com.droiddeck.launcher.FrontEndActivity", { i, g, _ ->
            i.action = Intent.ACTION_VIEW
            i.data = android.net.Uri.parse("droiddeck://game/" + (g.titleId ?: g.steamAppId.toString()))
        })

    // your PC over Moonlight: opens straight into the "WinPlay" app on your PC (Sunshine), waking the PC if it can
    val MOONLIGHT = Emu("moonlight", "Moonlight", listOf("com.limelight", "com.limelight.root", "com.limelight.unofficial", "com.limelight.noir"),
        "com.limelight.ShortcutTrampoline", { i, _, _ ->
            i.action = Intent.ACTION_MAIN
            i.putExtra("Name", Prefs.pcName)               // the PC's name as Moonlight shows it
            if (Prefs.pcApp.isNotBlank()) i.putExtra("AppName", Prefs.pcApp)   // the app on the PC to start (blank: the PC's app list)
        })

    /** ArmPlay's own emulators, by console */
    val BUILTIN: Map<String, Emu> = run {
        mapOf("nes" to Cores.FCEUMM, "snes" to Cores.SNES9X, "gb" to Cores.GAMBATTE, "gbc" to Cores.GAMBATTE, "gba" to Cores.MGBA, "n64" to Cores.MUPEN,
            "ds" to Cores.MELONDSDS, "psx" to Cores.PCSX, "psp" to Cores.PPSSPP, "genesis" to Cores.GENESIS, "sms" to Cores.GENESIS, "gg" to Cores.GENESIS,
            "segacd" to Cores.GENESIS, "atari2600" to Cores.STELLA, "atari7800" to Cores.PROSYSTEM, "lynx" to Cores.HANDY, "pce" to Cores.PCE,
            "ngp" to Cores.NGP, "wswan" to Cores.WSWAN, "arcade" to Cores.FBNEO, "3ds" to Cores.CITRA).mapValues { builtin(it.value) }
    }
    /** the Azahar test: a second built-in 3DS emulator, picked per game like any other */
    val BUILTIN_AZAHAR = builtin(Cores.AZAHAR)
    /** the old libretro melonDS, kept as a choice per game (melonDS DS is the built-in DS emulator now) */
    val BUILTIN_MELONDS_OLD = builtin(Cores.MELONDS)
    val ALL = listOf(MOONLIGHT, DOLPHIN, AZAHAR, CITRA, EDEN, SUYU, CITRON, CEMU, PPSSPP, VITA3K, APS3E, ARMSX3, RPCSX,
        NETHERSX2, ARMSX2, DUCKSTATION, MELONDS, DRASTIC, LEMUROID, GAMENATIVE, DROIDDECK,
        retroarch("mgba"), retroarch("gambatte"), retroarch("fceumm"), retroarch("snes9x"), retroarch("mupen64plus_next"),
        retroarch("melonds"), retroarch("swanstation"), retroarch("pcsx_rearmed")) + BUILTIN.values + BUILTIN_AZAHAR + BUILTIN_MELONDS_OLD
    fun byId(id: String) = ALL.firstOrNull { it.id == id }
    fun builtinFor(sys: String) = BUILTIN[sys]
    fun isBuiltin(e: Emu?) = e != null && e.id.startsWith("armplay-")

    /** Emulator apps themselves (kept out of the Android games list). */
    val emulatorPackages: Set<String> by lazy {
        ALL.flatMap { it.packages }.toSet() + setOf("com.winlator", "com.winlator.cmod", "com.winlator.glibc",
            "com.github.stenzek.duckstation", "com.explusalpha.GbaEmu", "com.armplay")
    }
}

class GameSystem(
    val id: String,
    val name: String,
    val folders: List<String>,           // folder names inside your ROMs folder (any case)
    val extensions: Set<String>,
    val emulators: List<Emu>,            // in order of preference
    val libretro: String?,               // libretro thumbnail set, for free box art
    val folderGames: Boolean = false,    // games can be folders (PS3)
)

object Systems {
    val LIST = listOf(
        GameSystem("gc", "GameCube", listOf("gamecube", "gc", "ngc", "nintendo gamecube"),
            setOf("iso", "gcm", "gcz", "rvz", "ciso", "dol", "elf", "nkit.iso"), listOf(Emus.DOLPHIN), "Nintendo - GameCube"),
        GameSystem("wii", "Wii", listOf("wii", "nintendo wii"),
            setOf("iso", "wbfs", "rvz", "gcz", "ciso", "wad", "wia"), listOf(Emus.DOLPHIN), "Nintendo - Wii"),
        GameSystem("wiiu", "Wii U", listOf("wii u", "wiiu"),
            setOf("wua", "wud", "wux", "rpx"), listOf(Emus.CEMU), "Nintendo - Wii U"),
        GameSystem("switch", "Switch", listOf("switch", "nintendo switch", "nsw"),
            setOf("nsp", "xci", "nca", "nro"), listOf(Emus.EDEN, Emus.SUYU, Emus.CITRON), null),
        GameSystem("3ds", "3DS", listOf("3ds", "n3ds", "nintendo 3ds"),
            setOf("3ds", "cia", "cci", "cxi", "3dsx", "app", "z3dsx"), listOf(Emus.AZAHAR, Emus.CITRA, Emus.BUILTIN.getValue("3ds"), Emus.BUILTIN_AZAHAR), "Nintendo - Nintendo 3DS"),
        GameSystem("ds", "DS", listOf("ds", "nds", "nintendo ds"),
            setOf("nds", "dsi", "zip", "7z"), listOf(Emus.BUILTIN.getValue("ds"), Emus.MELONDS, Emus.DRASTIC, Emus.byId("retroarch-melonds")!!, Emus.LEMUROID, Emus.BUILTIN_MELONDS_OLD), "Nintendo - Nintendo DS"),
        GameSystem("gba", "Game Boy Advance", listOf("game boy advance", "gba"),
            setOf("gba", "zip", "7z"), listOf(Emus.BUILTIN.getValue("gba"), Emus.byId("retroarch-mgba")!!, Emus.LEMUROID), "Nintendo - Game Boy Advance"),
        GameSystem("gbc", "Game Boy Color", listOf("game boy color", "gbc"),
            setOf("gbc", "gb", "zip", "7z"), listOf(Emus.BUILTIN.getValue("gbc"), Emus.byId("retroarch-gambatte")!!, Emus.LEMUROID), "Nintendo - Game Boy Color"),
        GameSystem("gb", "Game Boy", listOf("game boy", "gb"),
            setOf("gb", "zip", "7z"), listOf(Emus.BUILTIN.getValue("gb"), Emus.byId("retroarch-gambatte")!!, Emus.LEMUROID), "Nintendo - Game Boy"),
        GameSystem("nes", "NES", listOf("nes", "famicom", "nintendo entertainment system"),
            setOf("nes", "fds", "unf", "zip", "7z"), listOf(Emus.BUILTIN.getValue("nes"), Emus.byId("retroarch-fceumm")!!, Emus.LEMUROID), "Nintendo - Nintendo Entertainment System"),
        GameSystem("snes", "SNES", listOf("snes", "super nintendo", "sfc"),
            setOf("sfc", "smc", "zip", "7z"), listOf(Emus.BUILTIN.getValue("snes"), Emus.byId("retroarch-snes9x")!!, Emus.LEMUROID), "Nintendo - Super Nintendo Entertainment System"),
        GameSystem("n64", "N64", listOf("n64", "nintendo 64"),
            setOf("n64", "z64", "v64", "zip", "7z"), listOf(Emus.BUILTIN.getValue("n64"), Emus.byId("retroarch-mupen64plus_next")!!, Emus.LEMUROID), "Nintendo - Nintendo 64"),
        GameSystem("psx", "PS1", listOf("ps1", "psx", "playstation", "playstation 1"),
            setOf("cue", "chd", "pbp", "m3u", "iso", "img", "ecm"), listOf(Emus.BUILTIN.getValue("psx"), Emus.DUCKSTATION, Emus.byId("retroarch-swanstation")!!, Emus.byId("retroarch-pcsx_rearmed")!!, Emus.LEMUROID), "Sony - PlayStation"),
        GameSystem("ps2", "PS2", listOf("ps2", "playstation 2"),
            setOf("iso", "chd", "cso", "gz", "bin"), listOf(Emus.NETHERSX2, Emus.ARMSX2), "Sony - PlayStation 2"),
        GameSystem("psp", "PSP", listOf("psp", "playstation portable"),
            setOf("iso", "cso", "pbp", "chd"), listOf(Emus.PPSSPP, Emus.BUILTIN.getValue("psp")), "Sony - PlayStation Portable"),
        GameSystem("vita", "PS Vita", listOf("ps vita", "psvita", "vita", "playstation vita"),
            setOf("vpk", "zip", "psvita"), listOf(Emus.VITA3K), "Sony - PlayStation Vita"),
        GameSystem("ps3", "PS3", listOf("ps3", "playstation 3"),
            setOf("iso"), listOf(Emus.APS3E, Emus.ARMSX3, Emus.RPCSX), "Sony - PlayStation 3", folderGames = true),
        // more consoles, played by ArmPlay itself
        GameSystem("genesis", "Genesis", listOf("genesis", "megadrive", "mega drive", "md", "sega genesis"), setOf("md", "gen", "smd", "bin", "zip", "7z"), listOf(Emus.BUILTIN.getValue("genesis")), "Sega - Mega Drive - Genesis"),
        GameSystem("sms", "Master System", listOf("master system", "mastersystem", "sms"), setOf("sms", "zip", "7z"), listOf(Emus.BUILTIN.getValue("sms")), "Sega - Master System - Mark III"),
        GameSystem("gg", "Game Gear", listOf("game gear", "gamegear", "gg"), setOf("gg", "zip", "7z"), listOf(Emus.BUILTIN.getValue("gg")), "Sega - Game Gear"),
        GameSystem("segacd", "Sega CD", listOf("sega cd", "segacd", "mega cd", "megacd"), setOf("cue", "chd", "iso", "m3u"), listOf(Emus.BUILTIN.getValue("segacd")), "Sega - Mega-CD - Sega CD"),
        GameSystem("pce", "TurboGrafx-16", listOf("turbografx-16", "turbografx 16", "turbografx", "tg16", "pc engine", "pcengine", "pce"), setOf("pce", "cue", "chd", "zip", "7z"), listOf(Emus.BUILTIN.getValue("pce")), "NEC - PC Engine - TurboGrafx 16"),
        GameSystem("atari2600", "Atari 2600", listOf("atari 2600", "atari2600", "2600"), setOf("a26", "bin", "zip", "7z"), listOf(Emus.BUILTIN.getValue("atari2600")), "Atari - 2600"),
        GameSystem("atari7800", "Atari 7800", listOf("atari 7800", "atari7800", "7800"), setOf("a78", "bin", "zip", "7z"), listOf(Emus.BUILTIN.getValue("atari7800")), "Atari - 7800"),
        GameSystem("lynx", "Atari Lynx", listOf("atari lynx", "lynx"), setOf("lnx", "zip", "7z"), listOf(Emus.BUILTIN.getValue("lynx")), "Atari - Lynx"),
        GameSystem("ngp", "Neo Geo Pocket", listOf("neo geo pocket", "neogeo pocket", "ngp", "ngpc"), setOf("ngp", "ngc", "zip", "7z"), listOf(Emus.BUILTIN.getValue("ngp")), "SNK - Neo Geo Pocket Color"),
        GameSystem("wswan", "WonderSwan", listOf("wonderswan", "wswan", "wsc"), setOf("ws", "wsc", "zip", "7z"), listOf(Emus.BUILTIN.getValue("wswan")), "Bandai - WonderSwan Color"),
        GameSystem("arcade", "Arcade", listOf("arcade", "fbneo", "neogeo", "neo geo", "cps1", "cps2", "cps3"), setOf("zip", "7z"), listOf(Emus.BUILTIN.getValue("arcade")), "FBNeo - Arcade Games"),
    )
    val STEAM = GameSystem("steam", "PC",          // every PC game (Steam, Epic, Xbox, GOG... through DroidDeck or GameNative); its store is shown beside it
         emptyList(), emptySet(), listOf(Emus.GAMENATIVE, Emus.DROIDDECK), null)
    val ANDROID = GameSystem("android", "Android", emptyList(), emptySet(), emptyList(), null)
    val PC = GameSystem("pc", "My PC", emptyList(), emptySet(), listOf(Emus.MOONLIGHT), null)
    fun byId(id: String) = LIST.firstOrNull { it.id == id } ?: when (id) { "steam" -> STEAM; "android" -> ANDROID; "pc" -> PC; else -> null }
    fun forFolder(name: String): GameSystem? {
        val n = name.lowercase().trim()
        return LIST.firstOrNull { s -> s.folders.any { it == n } }
    }
}

/** Builds the intent that opens a game in its emulator, or null if no emulator for it is installed. */
object Launch {
    fun emulatorFor(ctx: Context, g: Game): Emu? {
        val sys = Systems.byId(g.system) ?: return null
        // 1. this game's choice (Options > Open with)  2. this console's choice (Settings > Emulators)  3. first installed in the list
        Prefs.emuOverride(g.id)?.let { id -> Emus.byId(id)?.takeIf { it.installedPackage(ctx) != null }?.let { return it } }
        Prefs.p.getString("sysEmu:${sys.id}", null)?.let { id -> Emus.byId(id)?.takeIf { it.installedPackage(ctx) != null }?.let { return it } }
        return sys.emulators.firstOrNull { it.installedPackage(ctx) != null }
    }

    fun intentFor(ctx: Context, g: Game): Intent? {
        if (g.system == "android") return g.pkg?.let { ctx.packageManager.getLaunchIntentForPackage(it) }
        val emu = emulatorFor(ctx, g) ?: return null
        val pkg = emu.installedPackage(ctx) ?: return null
        if (!emu.perGame || emu.activity.isEmpty()) return ctx.packageManager.getLaunchIntentForPackage(pkg)
        val cls = if (emu.activity.startsWith(".")) pkg + emu.activity else emu.activity
        val i = Intent()
        i.component = ComponentName(pkg, cls)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        emu.build(i, g, ctx)
        return i
    }
}
