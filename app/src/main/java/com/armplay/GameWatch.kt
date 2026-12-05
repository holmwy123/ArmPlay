package com.armplay

import java.io.File
import java.util.zip.ZipInputStream

/**
 * Reading what's happening in a game from its memory, while it plays in ArmPlay's own emulator (Part 3).
 * One small definition per game: which bytes of the console's main RAM to watch, and how to turn them into a line or two
 * ("Rainbow Road · Lap 2/3", "1st place"). LibretroDroid copies the watched bytes after every frame (memWatch / memSnapshot);
 * this reads that copy now and then, never the live memory.
 *
 * Only for the exact version a definition was made for (checked from the game's header): another version keeps its things
 * elsewhere, and reading the wrong place would show nonsense.
 */
abstract class GameWatch {
    /** offsets into the console's main RAM, and how many bytes from each */
    abstract var offsets: IntArray
    abstract var lengths: IntArray
    /** true: offsets are the console's own addresses (0x03001234 on a GBA), found through the core's memory map */
    open val mapped = false
    /** set by describe() when it wants other bytes watched from now on (it followed a pointer): PlayActivity watches them */
    var changed = false
    protected fun rewatch(o: IntArray, l: IntArray) { if (!o.contentEquals(offsets) || !l.contentEquals(lengths)) { offsets = o; lengths = l; changed = true } }
    /** a race just finished (set by describe() once, at the finish line; PlayActivity takes it and clears it): the race board's entry */
    class Race(val course: String, val place: Int?, val timeMs: Long?, val mode: String?, val laps: List<Long>? = null)
    var finished: Race? = null
    /** for the Stats page: where you are, lives, and counters that grow (set by describe() where the game has them; cleared before each look) */
    var stat: GameStats.Stat? = null
    /** which of the game's own save files is loaded ("A", "1"...), where ArmPlay knows: progress is then kept per file */
    protected var saveFile: String? = null
    protected fun stats(place: String?, lives: Int?, vararg counts: Pair<String, Int>) { stat = GameStats.Stat(place, lives, counts.toMap(), saveFile) }
    /** a finish is recorded once: until the game is racing again (the lap counter goes back), the same finish isn't recorded twice */
    protected var finishSeen = false
    private var finishLooked = false
    protected fun finish(r: Race?, done: Boolean, again: Boolean = !done) {
        if (!finishLooked) { finishLooked = true; if (done) { finishSeen = true; return } }          // (already over when ArmPlay first looks: a resumed game, say. Recorded when it was run, not again now)
        if (done && !finishSeen && r != null) { finished = r; finishSeen = true } else if (again) finishSeen = false
    }
    /** the snapshot (the watched bytes, one region after another) as (details, state) for Discord; null when there's nothing to say */
    abstract fun describe(snap: ByteArray): Pair<String?, String?>?

    companion object {
        /** what the last forGame() found in the file (for the log: why a game wasn't recognised) */
        @Volatile var lastCheck = ""
        /** the definition for this game, if ArmPlay has one */
        fun forGame(sys: String, path: String): GameWatch? = try {
            lastCheck = try { when (sys) {
                "n64" -> n64Header(File(path))?.let { "header ${it.first} v${it.second}" } ?: "no N64 header"
                "snes" -> snesHeader(File(path))?.let { "title ${it.first}, region ${it.second}" } ?: "no SNES header"
                "gba" -> head(File(path), 0xC0)?.let { "code ${String(it, 0xAC, 4, Charsets.US_ASCII)}" } ?: "no GBA header"
                "gb", "gbc" -> head(File(path), 0x150)?.let { "title ${String(it, 0x134, 16, Charsets.US_ASCII).replace("\u0000", "")}, dest ${it[0x14A]}" } ?: "no GB header"
                "ds" -> head(File(path), 0x20)?.let { "code ${String(it, 0x0C, 4, Charsets.US_ASCII)} v${it[0x1E]}" } ?: "no DS header"
                else -> "by name"
            } } catch (e: Exception) { "unreadable: ${e.message}" }
            when (sys) {
                "n64" -> n64Header(File(path))?.let { (code, ver) -> when {
                    code == "NKTE" && ver == 0 -> MarioKart64()
                    code == "NSME" && ver == 0 -> SuperMario64()
                    // from gameslate-n64 too, not checked in ArmPlay yet (the backlog's verify list): N64Games.kt
                    code == "CLBE" && ver == 0 -> MarioParty()
                    code == "NMVE" && ver == 0 -> MarioParty3()
                    code == "NMQE" && ver == 0 -> PaperMario()
                    code == "NALE" && ver == 0 -> SmashBros()
                    code == "NFXE" && ver <= 1 -> StarFox64(ver == 1)
                    code == "CFZE" && ver == 0 -> FZeroX()
                    code == "NK4E" && ver == 0 -> Kirby64()
                    code == "NYSE" && ver == 0 -> YoshisStory()
                    code == "NDOE" && ver == 0 -> DonkeyKong64()
                    code == "NDYE" && ver == 1 -> DiddyKongRacing()
                    code == "NBKE" && ver == 0 -> BanjoKazooie()
                    code == "NWRE" && ver == 1 -> WaveRace64()
                    code == "NN6E" && ver == 0 -> DrMario64()
                    code == "NPNE" && ver == 0 -> PuzzleLeague()
                    else -> null } }
                "nes" -> nesByName(File(path).nameWithoutExtension.lowercase())
                "gb", "gbc" -> head(File(path), 0x150)?.let { h ->
                    val title = String(h, 0x134, 16, Charsets.US_ASCII).replace("\u0000", "")
                    when {
                        title.startsWith("SUPER MARIOLAND") -> SuperMarioLand()          // (every release says "Japan" in its header: Data Crystal)
                        title.startsWith("MARIO DELUX") && title.length >= 15 && title.substring(11, 15) == "AHYE" -> SuperMarioBrosDeluxe()          // (AHYE: the US one)
                        else -> null
                    } }
                "gba" -> head(File(path), 0xC0)?.let { h -> when (String(h, 0xAC, 4, Charsets.US_ASCII)) {
                    "AMAE" -> SuperMarioAdvance()
                    "AA2E" -> SuperMarioAdvance2()
                    "AX4E" -> SuperMarioAdvance4()
                    else -> null } }
                "snes" -> snesHeader(File(path))?.let { (title, region) -> when {
                    title.replace(" ", "").startsWith("SUPERMARIOKART") && region == 1 -> SuperMarioKart()          // ("SUPER MARIO KART" or "SUPER MARIOKART", by dump)
                    title.replace(" ", "").startsWith("SUPERMARIOWORLD") -> SuperMarioWorld()          // (every version keeps these in the same places: SMWDisX's symbol files)
                    else -> null } }
                "ds" -> head(File(path), 0x20)?.let { h -> val code = String(h, 0x0C, 4, Charsets.US_ASCII); when {
                    code == "AMCE" && h[0x1E].toInt() == 0 -> MarioKartDS(true)
                    code == "AMCE" || code == "AMCP" || code == "AMCJ" -> MarioKartDS(false)          // (the race itself is in the same places: mkds-hud-lua)
                    else -> null } }
                else -> null
            }
        } catch (_: Exception) { null }

        /** NES games have no name inside them: they're known by the file's name (No-Intro style), and never the Japanese versions
         *  (Super Mario Bros. 2 there is another game; the rest are laid out differently) */
        fun nesByName(n: String): GameWatch? {
            if ("japan" in n || "(j)" in n || "lost levels" in n || "hack" in n) return null
            // (only letters and digits compared: "Super Mario Bros. 3", "super_mario_bros_3" and "SuperMarioBros3 (USA) [!]" all match)
            val smb = n.lowercase().filter { it.isLetterOrDigit() }
            if ("allstars" in smb || "deluxe" in smb || "lostlevels" in smb) return null
            return when {
                "supermariobros3" in smb || "supermariobrothers3" in smb -> SuperMarioBros3()
                "supermariobros2" in smb || "supermariobrothers2" in smb -> SuperMarioBros2()
                "supermariobros" in smb || "supermariobrothers" in smb -> SuperMarioBros()
                else -> null
            }
        }
        fun lives(n: Int) = if (n == 1) "1 life" else "$n lives"
        fun coins(n: Int) = if (n == 1) "1 coin" else "$n coins"

        /** the first n bytes of a game file (or of the first file in a .zip) */
        fun head(f: File, n: Int): ByteArray? {
            val b = ByteArray(n)
            fun fill(i: java.io.InputStream): Int { var got = 0; while (got < n) { val r = i.read(b, got, n - got); if (r <= 0) break; got += r }; return got }
            val got = if (f.extension.lowercase() == "zip") ZipInputStream(f.inputStream().buffered()).use { z -> if (z.nextEntry == null) 0 else fill(z) }
                      else f.inputStream().use { fill(it) }
            return if (got == n) b else null
        }
        /** a SNES game's title and region (1: USA) from its header: HiROM (0xFFC0) or LoROM (0x7FC0), with or without a copier's
         *  512-byte header in front */
        fun snesHeader(f: File): Pair<String, Int>? {
            val b = head(f, 0x10200) ?: head(f, 0x8200) ?: return null
            for (base in intArrayOf(0xFFC0, 0x101C0, 0x7FC0, 0x81C0)) {
                if (base + 0x20 > b.size) continue
                val title = String(b, base, 21, Charsets.US_ASCII)
                if (title.all { it in ' '..'~' } && title.isNotBlank()) {
                    val sum = (b[base + 0x1C].toInt() and 0xFF) or ((b[base + 0x1D].toInt() and 0xFF) shl 8)
                    val chk = (b[base + 0x1E].toInt() and 0xFF) or ((b[base + 0x1F].toInt() and 0xFF) shl 8)
                    if ((sum xor chk) == 0xFFFF) return title.trim() to (b[base + 0x19].toInt() and 0xFF)          // (the checksum and its complement: a real header)
                }
            }
            return null
        }
        fun u8(s: ByteArray, at: Int) = s[at].toInt() and 0xFF
        fun u16le(s: ByteArray, at: Int) = u8(s, at) or (u8(s, at + 1) shl 8)
        fun mode(m: String, cc: String?) = if (cc != null) "$cc $m" else m

        /** an N64 game's 4-letter code and version from its header, whichever byte order the file is in (.z64, .v64, .n64) */
        fun n64Header(f: File): Pair<String, Int>? {
            val b = ByteArray(64)
            fun fill(i: java.io.InputStream): Int { var got = 0; while (got < 64) { val r = i.read(b, got, 64 - got); if (r <= 0) break; got += r }; return got }
            val n = if (f.extension.lowercase() == "zip") ZipInputStream(f.inputStream().buffered()).use { z -> if (z.nextEntry == null) 0 else fill(z) }
                    else f.inputStream().use { fill(it) }
            if (n < 64) return null
            val first = ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
            val big = when (first) {
                0x80371240.toInt() -> b
                0x37804012 -> ByteArray(64) { i -> b[i xor 1] }          // .v64: every two bytes swapped
                0x40123780 -> ByteArray(64) { i -> b[i xor 3] }          // .n64: every four bytes reversed
                else -> return null
            }
            return String(big, 0x3B, 4, Charsets.US_ASCII) to (big[0x3F].toInt() and 0xFF)
        }

        // N64 RAM as the emulator holds it (mupen64plus): 32-bit words in the phone's byte order. A word read from the snapshot
        // as little-endian is the N64's own (big-endian) value; a 16-bit value is its upper or lower half
        fun word(s: ByteArray, at: Int): Int =
            (s[at].toInt() and 0xFF) or ((s[at + 1].toInt() and 0xFF) shl 8) or ((s[at + 2].toInt() and 0xFF) shl 16) or ((s[at + 3].toInt() and 0xFF) shl 24)
        fun place(r: Int): String = (r + 1).let { p -> "$p" + when { p % 100 in 11..13 -> "th"; p % 10 == 1 -> "st"; p % 10 == 2 -> "nd"; p % 10 == 3 -> "rd"; else -> "th" } }
    }
}

/**
 * Mario Kart 64, US, version 1.0 (header NKTE, version 0). Addresses from the n64decomp/mk64 decompilation (it rebuilds this exact
 * game), as gathered and checked by the gameslate-n64 project (MIT licence): gGamestate, gRaceState, gModeSelection, gCurrentCourseId,
 * gPlayers[0].currentRank and gLapCountByPlayerId[0]. Player 1's view: the course, the lap and the place.
 */
class MarioKart64 : GameWatch() {
    private fun off(a: Long) = (a and 0x7FFFFF).toInt()          // (0x80xxxxxx -> offset into RAM: the low 23 bits)
    // one 4-byte word each (16-bit values are read from the word they're in)
    private val addrs = longArrayOf(
        0x800DC50C,          // 0 gGamestate: 4 racing
        0x800DC510,          // 1 gRaceState: 3 in progress, 4 a human finished, 5 done
        0x800DC53C,          // 2 gModeSelection: 0 Grand Prix, 1 Time Trials, 2 Versus, 3 Battle
        0x800DC5A0,          // 3 gCurrentCourseId (s16, the upper half)
        0x800F6994,          // 4 gPlayers[0].currentRank (s16, the upper half): 0 is 1st
        0x80164390,          // 5 gLapCountByPlayerId[0]: -1 before the start line, 0 lap 1 ... 3 finished
        0x8018CA90,          // 6 playerHUD[0]'s three lap durations (u32 centiseconds each, 12 bytes): the race time is their sum
    )
    override var offsets = IntArray(addrs.size) { off(addrs[it]) }
    override var lengths = IntArray(addrs.size) { if (it == 6) 12 else 4 }

    private val courses = arrayOf("Mario Raceway", "Choco Mountain", "Bowser’s Castle", "Banshee Boardwalk", "Yoshi Valley", "Frappe Snowland",
        "Koopa Troopa Beach", "Royal Raceway", "Luigi Raceway", "Moo Moo Farm", "Toad’s Turnpike", "Kalimari Desert", "Sherbet Land", "Rainbow Road",
        "Wario Stadium", "Block Fort", "Skyscraper", "Double Deck", "D.K.’s Jungle Parkway", "Big Donut")
    private val modes = arrayOf("Grand Prix", "Time Trials", "Versus", "Battle")

    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 36) return null
        val gameState = word(snap, 0); val raceState = word(snap, 4); val mode = word(snap, 8)
        val course = word(snap, 12) shr 16
        val rank = (word(snap, 16) shr 16).toShort().toInt()
        val lap = word(snap, 20)
        if (gameState != 4) return "In the menus" to null          // (not racing: menus, the ending, the credits)
        val name = courses.getOrNull(course) ?: return null          // (not a value it can be: the wrong version after all, so nothing)
        val m = modes.getOrNull(mode) ?: return null
        if (mode == 3) return "Battle · $name" to null
        val racing = raceState == 3 || raceState == 4
        val lapCs = (0 until 3).map { word(snap, 24 + it * 4).toLong() and 0xFFFFFFFFL }
        val lapsCs = lapCs.sum()
        finish(Race(name, if (mode == 1 || rank !in 0..7) null else rank + 1, if (lapsCs in 1..360_000) lapsCs * 10 else null, m,
            lapCs.takeIf { l -> l.all { it in 1..120_000 } }?.map { it * 10 }), lap in 3..5, lap in -1..2)          // (the finish: the lap count reaching 3, whatever the race state says by then)
        val lapText = when { !racing || lap < 0 -> null; lap >= 3 -> if (mode == 1) "Finished" else null; else -> "Lap ${lap + 1}/3" }          // (finished: the place line says so)
        val details = listOfNotNull(name, lapText).joinToString(" · ")
        val state = when {
            mode == 1 -> "Time Trials"          // (alone on the track: no place)
            rank !in 0..7 -> m
            lap >= 3 -> "Finished ${place(rank)} · $m"
            racing -> "${place(rank)} place · $m"
            else -> m
        }
        return details to state
    }
}

/**
 * Super Mario Kart, US (title SUPER MARIOKART, region USA). Addresses (offsets into the SNES's 128 KB of work RAM, 7E0000 = 0) from the
 * RetroAchievements set's script (github.com/Jamiras/RAScripts, Super Mario Kart.rascript): the mode (0x2C), class (0x30), screen
 * (0x36), demo (0x0E32), the course (0x0124), the place (0x1040, 2 a place) and the lap (0x10C1, 0x80 lap 1 ... 0x85 finished, as Data
 * Crystal's RAM map has it too). The course numbers are the game's own (The Cutting Room Floor's notes, from Epic Edit's documentation).
 */
class SuperMarioKart : GameWatch() {
    override var offsets = intArrayOf(0x002C, 0x0124, 0x0E32, 0x1040, 0x10C1, 0x0101)
    override var lengths = intArrayOf(11, 2, 2, 1, 1, 4)          // (0x2C to 0x36 in one go; the timer 0x101 to 0x104, as the RetroAchievements set reads it)
    private val courses = arrayOf("Mario Circuit 3", "Ghost Valley 2", "Donut Plains 2", "Bowser Castle 2", "Vanilla Lake 2", "Rainbow Road",
        "Koopa Beach 2", "Mario Circuit 1", "Ghost Valley 3", "Bowser Castle 3", "Choco Island 2", "Donut Plains 3", "Vanilla Lake 1", "Koopa Beach 1",
        "Mario Circuit 4", "Mario Circuit 2", "Ghost Valley 1", "Bowser Castle 1", "Choco Island 1", "Donut Plains 1",
        "Battle Course 3", "Battle Course 4", "Battle Course 1", "Battle Course 2")

    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 21) return null
        val mode = u8(snap, 0); val cc = u8(snap, 4); val screen = u8(snap, 10)
        val course = u16le(snap, 11); val demo = u16le(snap, 13); val pos = u8(snap, 15); val lap = u8(snap, 16)
        if (screen != 2 || demo != 0) return "In the menus" to null          // (2: racing. The title screen's demo races aren't yours)
        val name = courses.getOrNull(course) ?: return null
        val m = when (mode) { 0 -> "Grand Prix"; 2 -> "Match Race"; 4 -> "Time Trial"; 6 -> "Battle"; else -> return null }
        val c = when (cc) { 0 -> "50cc"; 2 -> "100cc"; 4 -> "150cc"; else -> null }
        if (mode == 6) return "Battle \u00B7 $name" to null
        fun bcd(b: Int) = (b shr 4) * 10 + (b and 0xF)
        val timeMs = (bcd(u8(snap, 20)) * 60_000L + bcd(u8(snap, 18)) * 1000L + bcd(u8(snap, 17)) * 10L).takeIf { it in 1..3_600_000 }
        finish(Race(name, if (mode == 4 || pos % 2 != 0 || pos > 14) null else pos / 2 + 1, timeMs, when (mode) { 0 -> "Grand Prix"; 2 -> "Match Race"; else -> "Time Trial" }), lap == 0x85, lap in 0x80..0x84)
        val lapText = when (lap) { in 0x80..0x84 -> "Lap ${lap - 0x7F}/5"; 0x85 -> if (mode == 4) "Finished" else null; else -> null }          // (finished: the place line says so)
        val details = listOfNotNull(name, lapText).joinToString(" \u00B7 ")
        val place = if (pos % 2 == 0 && pos <= 14) place(pos / 2) else null
        val state = when {
            mode == 4 -> "Time Trial"
            place == null -> mode(m, c)
            lap == 0x85 -> "Finished $place \u00B7 ${mode(m, c)}"
            lap in 0x80..0x84 -> "$place place \u00B7 ${mode(m, c)}"
            else -> mode(m, c)
        }
        return details to state
    }
}

/**
 * Mario Kart DS, US (game code AMCE, version 0). Offsets into the DS's 4 MB of main RAM (0x02000000 = 0). From the DSiRPC project
 * (github.com/VampyreVK/DSiRPC, MIT licence, core/mkds_reader.py), which gathered them from MKDasher's mkds-hud-lua, RetroAchievements'
 * code notes and libretro-database's cheats:
 *   the race setup at 0x3CDCD8 (course +0, cup +4, mode +8, class +0x10), mirror at 0x3CDD2F;
 *   the main block's pointer at 0x000B54, and from there the player's lap (+0xC53C, from 1) and the race's laps (+0xC544), finished
 *   (+0xB96C), the racers (+0xB9D8: 0x5A8 bytes each, position x at +0x80 and z at +0x88), the race status (+0x62DC: 0x8C bytes a racer,
 *   lap +0x38, last checkpoint +0x46) and the course (+0x62E0: its checkpoints' pointer +0x44 and count +0x48, 0x24 bytes each).
 * The game keeps no place that can be trusted (the one in the code notes reads wrong), so, as DSiRPC does, the place comes from how far
 * round each racer is: laps, checkpoints, and how far to the next one. The pointers are followed one step at a time (one read each).
 */
class MarioKartDS(private val us: Boolean) : GameWatch() {
    private class R(val name: String, val at: Int, val len: Int)
    private var regions = listOf<R>()
    override var offsets = IntArray(0)
    override var lengths = IntArray(0)
    private var main = 0; private var racersAt = 0; private var statusAt = 0; private var courseAt = 0; private var cpAt = 0; private var cpCount = 0
    private var lastPlace: Int? = null
    init { layout() }
    private fun layout() {
        val r = if (us) mutableListOf(R("setup", 0x3CDCD8, 0x11), R("mirror", 0x3CDD2F, 1), R("main", 0x000B54, 4)) else mutableListOf(R("main", 0x000B54, 4))
        if (main != 0) r += listOf(R("lap", main + 0xC53C, 12), R("fin", main + 0xB96C, 1), R("racers", main + 0xB9D8, 4), R("status", main + 0x62DC, 8))
        if (racersAt != 0 && statusAt != 0) {
            r += R("st", statusAt, 8 * 0x8C)
            for (i in 0 until 8) r += R("pos$i", racersAt + i * 0x5A8 + 0x80, 12)
        }
        if (courseAt != 0) r += R("course", courseAt + 0x44, 8)
        if (cpAt != 0 && cpCount in 1..255) r += R("cps", cpAt, cpCount * 0x24)
        regions = r
        val o = IntArray(r.size) { r[it].at }; val l = IntArray(r.size) { r[it].len }
        if (offsets.isEmpty()) { offsets = o; lengths = l } else rewatch(o, l)
    }
    private fun at(name: String): Int { var a = 0; for (r in regions) { if (r.name == name) return a; a += r.len }; return -1 }
    private fun ptr(s: ByteArray, i: Int) = word(s, i).let { if (it in 0x02000000 until 0x02400000) it - 0x02000000 else 0 }
    private fun s32(s: ByteArray, i: Int) = word(s, i)

    private val courses = mapOf(0x01 to "GCN Yoshi Circuit", 0x09 to "GCN Baby Park", 0x0A to "SNES Mario Circuit 1", 0x0B to "N64 Moo Moo Farm",
        0x0C to "GBA Bowser Castle 2", 0x0D to "GBA Peach Circuit", 0x0E to "GCN Luigi Circuit", 0x0F to "SNES Koopa Beach 2", 0x10 to "N64 Frappe Snowland",
        0x11 to "Tick-Tock Clock", 0x12 to "Luigi\u2019s Mansion", 0x13 to "Airship Fortress", 0x14 to "Figure-8 Circuit", 0x16 to "Yoshi Falls",
        0x17 to "N64 Banshee Boardwalk", 0x18 to "Shroom Ridge", 0x19 to "Mario Circuit", 0x1A to "Peach Gardens", 0x1B to "Desert Hills",
        0x1C to "Delfino Square", 0x1D to "Rainbow Road", 0x1E to "DK Pass", 0x1F to "Cheep Cheep Beach", 0x20 to "Bowser\u2019s Castle",
        0x21 to "Waluigi Pinball", 0x22 to "Wario Stadium", 0x23 to "SNES Donut Plains 1", 0x24 to "N64 Choco Mountain", 0x25 to "GBA Luigi Circuit",
        0x26 to "GCN Mushroom Bridge", 0x27 to "SNES Choco Island 2", 0x28 to "GBA Sky Garden")

    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        val need = regions.sumOf { it.len }
        if (snap.size != need) return null          // (still the bytes from before the last change: next time)
        // (the other versions keep the course and mode elsewhere: those show the race without them)
        val setup = at("setup")
        val course = if (us) u8(snap, setup) else -1; val mode = if (us) u8(snap, setup + 8) else 0; val cls = if (us) u8(snap, setup + 0x10) else -1
        val mirror = us && u8(snap, at("mirror")) == 1
        // follow the pointers; any that changed: watch the new places, and read again next time
        var moved = false
        val m = ptr(snap, at("main"))
        if (m != main) { main = m; racersAt = 0; statusAt = 0; courseAt = 0; cpAt = 0; cpCount = 0; moved = true }
        else if (main != 0) {
            val ra = ptr(snap, at("racers")); val st = ptr(snap, at("status")); val co = ptr(snap, at("status") + 4)
            if (ra != racersAt || st != statusAt || co != courseAt) { racersAt = ra; statusAt = st; courseAt = co; cpAt = 0; cpCount = 0; moved = true }
            else if (courseAt != 0) {
                val c = at("course"); val cp = ptr(snap, c); val n = u16le(snap, c + 4)
                if (cp != cpAt || n != cpCount) { cpAt = cp; cpCount = n; moved = true }
            }
        }
        if (moved) { layout(); if (main == 0) return "In the menus" to null; return null }
        if (main == 0 || racersAt == 0) { lastPlace = null; return "In the menus" to null }          // (no racers: not in a race)
        val lapAt = at("lap")
        val lap = snap[lapAt].toInt(); val laps = u8(snap, lapAt + 8)
        val finished = u8(snap, at("fin")) != 0
        val md = when (mode) { 0 -> "Grand Prix"; 1 -> "Time Trial"; 2 -> "Battle"; 3 -> "VS"; 4 -> "Mission"; else -> return null }
        val c = when (cls) { 0 -> "50cc"; 1 -> "100cc"; 2 -> if (mirror) "Mirror" else "150cc"; else -> null }
        if (mode == 2) return "Battle" to null
        if (mode == 4) return "Mission Run" to null
        val name = if (us) courses[course] ?: return null else "Racing"
        val total = if (laps in 1..9) laps else 3
        val lapText = when { finished -> if (mode == 1 || (!us && lastPlace == null)) "Finished" else null; lap in 1..total -> "Lap $lap/$total"; else -> null }          // (finished: the place line says so)
        val details = listOfNotNull(name, lapText).joinToString(" \u00B7 ")
        val placeNo = if (mode == 1 || finished) lastPlace else rank(snap).also { if (it != null) lastPlace = it }
        val stAt = at("st")
        val timeMs = if (stAt >= 0) (u16le(snap, stAt + 8) + u8(snap, stAt + 10) * 60_000L + u8(snap, stAt + 11) * 1000L).takeIf { it in 1..3_600_000 } else null
        finish(Race(name, if (mode == 1) null else placeNo?.let { it + 1 }, timeMs, if (us) md else null), finished)
        val place = placeNo?.let { place(it) }
        val mm = if (mode == 1) md else mode(md, c)
        if (!us) return details to place?.let { if (finished) "Finished $it" else "$it place" }
        val state = when {
            mode == 1 || place == null -> mm
            finished -> "Finished $place \u00B7 $mm"
            lapText != null -> "$place place \u00B7 $mm"
            else -> mm
        }
        return details to state
    }

    /** the player's place (0 is 1st) from how far round everyone is; null until the checkpoints are known */
    private fun rank(s: ByteArray): Int? {
        val cps = at("cps"); val st = at("st")
        if (cps < 0 || st < 0 || cpCount == 0) return null
        val mids = DoubleArray(cpCount * 2)
        for (i in 0 until cpCount) {
            val e = cps + i * 0x24
            mids[i * 2] = (s32(s, e) + s32(s, e + 8)) / 2.0; mids[i * 2 + 1] = (s32(s, e + 4) + s32(s, e + 12)) / 2.0
        }
        val progress = ArrayList<Pair<Int, Double>>()
        for (i in 0 until 8) {
            val p = at("pos$i"); if (p < 0) continue
            val x = s32(s, p).toDouble(); val z = s32(s, p + 8).toDouble()
            if (i > 0 && x == 0.0 && z == 0.0) continue          // (no one in that slot)
            val lap = s[st + i * 0x8C + 0x38].toInt(); val cp = s[st + i * 0x8C + 0x46].toInt()
            val k = Math.floorMod(cp, cpCount); val n = (k + 1) % cpCount
            val ax = mids[k * 2]; val az = mids[k * 2 + 1]; val dx = mids[n * 2] - ax; val dz = mids[n * 2 + 1] - az
            val seg = dx * dx + dz * dz
            val t = if (seg > 0) ((x - ax) * dx + (z - az) * dz) / seg else 0.0
            progress += i to lap.toDouble() * cpCount + cp + t.coerceIn(-1.0, 1.0)
        }
        if (progress.none { it.first == 0 }) return null
        val order = progress.sortedWith(compareBy({ -it.second }, { it.first }))
        return order.indexOfFirst { it.first == 0 }
    }
}

/**
 * Super Mario Bros. (NES; the World/US version, known by its file name). Addresses (the NES's 2 KB of RAM) from the game's well-known
 * disassembly and Data Crystal's RAM map: the mode (0x0770: 0 title, 1 playing, 2 the ending, 3 game over), who's playing (0x0753:
 * 0 Mario, 1 Luigi), lives (0x075A, one fewer than shown), the level (0x075C, from 0), power (0x0756: 0 small, 1 super, 2 fire), coins
 * (0x075E) and the world (0x075F, from 0).
 */
class SuperMarioBros : GameWatch() {
    override var offsets = intArrayOf(0x0753, 0x0770)
    override var lengths = intArrayOf(13, 1)          // (0x0753 to 0x075F)
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 14) return null
        val who = if (u8(snap, 0) == 1) "Luigi" else "Mario"
        val power = u8(snap, 3); val lives = u8(snap, 7); val level = u8(snap, 9); val coins = u8(snap, 11); val world = u8(snap, 12)
        val mode = u8(snap, 13)
        if (mode == 0) return "On the title screen" to null
        if (world > 7 || level > 3) return null
        if (mode == 3) return "Game over" to "World ${world + 1}-${level + 1}"
        val form = when (power) { 0 -> "Small"; 1 -> "Super"; else -> "Fire" }
        stats("World ${world + 1}-${level + 1}", lives + 1)
        return "World ${world + 1}-${level + 1} \u00B7 $form $who" to "${lives(lives + 1)} \u00B7 ${coins(coins)}"
    }
}

/**
 * Super Mario Bros. 2 (NES, the US version). From Data Crystal's RAM map: the character (0x008F: 0 Mario, 1 Princess, 2 Toad, 3 Luigi),
 * the level (0x0531, from 0: three to a world, world 7 has two) and the world (0x0635).
 */
class SuperMarioBros2 : GameWatch() {
    override var offsets = intArrayOf(0x008F, 0x0531, 0x0635)
    override var lengths = intArrayOf(1, 1, 1)
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 3) return null
        val who = when (u8(snap, 0)) { 0 -> "Mario"; 1 -> "Princess"; 2 -> "Toad"; 3 -> "Luigi"; else -> return null }
        val level = u8(snap, 1)
        if (level > 0x13) return null
        stats("World ${level / 3 + 1}-${level % 3 + 1}", null)
        return "World ${level / 3 + 1}-${level % 3 + 1}" to "Playing as $who"
    }
}

/**
 * Super Mario Bros. 3 (NES, the US version). From Data Crystal's RAM map: the form (0x00ED: small, super, fire, raccoon, frog, tanooki,
 * hammer), the world (0x0727, from 0), Mario's lives (0x0736) and coins (0x7DA2, in the cartridge's RAM: read through the core's memory
 * map, with NES addresses).
 */
class SuperMarioBros3 : GameWatch() {
    override val mapped = true
    override var offsets = intArrayOf(0x00ED, 0x0727, 0x0736, 0x7DA2)
    override var lengths = intArrayOf(1, 1, 1, 1)
    private val forms = arrayOf("Small", "Super", "Fire", "Raccoon", "Frog", "Tanooki", "Hammer")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 4) return null
        val form = forms.getOrNull(u8(snap, 0)) ?: return null
        val world = u8(snap, 1); val lives = u8(snap, 2); val coins = u8(snap, 3)
        if (world > 8) return null
        val w = if (world == 8) "Warp Zone" else "World ${world + 1}"
        stats(w, lives)
        return "$w \u00B7 $form Mario" to "${lives(lives)} \u00B7 ${coins(coins)}"
    }
}

/**
 * Super Mario World (SNES, any version: the SMWDisX disassembly's symbol files have these in the same places in all of them):
 * Powerup (0x19), GameMode (0x100: 0x0E the map, 0x14 a level), PlayerTurnLvl (0x0DB3: 0 Mario, 1 Luigi), PlayerLives (0x0DBE, one
 * fewer than shown), PlayerCoins (0x0DBF), OWPlayerSubmap (0x1F11, one per player) and ExitsCompleted (0x1F2E).
 */
class SuperMarioWorld : GameWatch() {
    override var offsets = intArrayOf(0x0019, 0x0100, 0x0DB3, 0x0DBE, 0x1F11, 0x1F2E, 0x010A)          // (0x010A: the save file in use, 0 to 2)
    override var lengths = intArrayOf(1, 1, 1, 2, 2, 1, 1)
    private val maps = arrayOf("Dinosaur Land", "Yoshi\u2019s Island", "Vanilla Dome", "Forest of Illusion", "Valley of Bowser", "Special Zone", "Star World")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 8) return null
        val power = u8(snap, 0); val mode = u8(snap, 1); val player = u8(snap, 2) and 1
        val lives = u8(snap, 3); val coins = u8(snap, 4); val sub = u8(snap, 5 + player); val exits = u8(snap, 7)
        if (mode <= 0x0B) return "On the title screen" to null
        if (mode != 0x0E && mode != 0x14) return null          // (fading between the map and a level: no change)
        val who = if (player == 1) "Luigi" else "Mario"
        val form = when (power) { 0 -> "Small"; 1 -> "Super"; 2 -> "Cape"; 3 -> "Fire"; else -> return null }
        val where = maps.getOrNull(sub) ?: return null
        val details = (if (mode == 0x14) where else "$where (map)") + " \u00B7 $form $who"
        saveFile = if (snap.size >= 9) u8(snap, 8).takeIf { it in 0..2 }?.let { "File ${it + 1}" } else null
        stats(if (mode == 0x14) where else "$where (map)", lives + 1, "Exits found" to exits)
        return details to "${lives(lives + 1)} \u00B7 $exits of 96 exits found"
    }
}

/**
 * Super Mario 64, US (header NSME, version 0). Addresses from the n64decomp/sm64 decompilation's US build, as gathered by the
 * gameslate-n64 project (MIT licence): gMarioStates (numCoins +0xA8, numStars +0xAA, numLives +0xAD), gCurrCourseNum, gCurrActNum,
 * gCurrLevelNum, gMarioObject, gCurrDemoInput and gCurrCreditsEntry. Course and star names from the same project.
 */
class SuperMario64 : GameWatch() {
    private val addrs = longArrayOf(0x8033B218, 0x8033B21C, 0x8033BAC4, 0x8033BAC8, 0x8032DDF8, 0x80361158, 0x8032D5F0, 0x8032DDD0, 0x8032DDF4)          // (the last: gCurrSaveFileNum, an s16 right before gCurrLevelNum in the decomp's area.c)
    override var offsets = IntArray(addrs.size) { (addrs[it] and 0x7FFFFF).toInt() }
    override var lengths = IntArray(addrs.size) { 4 }
    private val courses = arrayOf(
        "Bob-omb Battlefield",
        "Whomp\u2019s Fortress",
        "Jolly Roger Bay",
        "Cool, Cool Mountain",
        "Big Boo\u2019s Haunt",
        "Hazy Maze Cave",
        "Lethal Lava Land",
        "Shifting Sand Land",
        "Dire, Dire Docks",
        "Snowman\u2019s Land",
        "Wet-Dry World",
        "Tall, Tall Mountain",
        "Tiny-Huge Island",
        "Tick Tock Clock",
        "Rainbow Ride",
        "Bowser in the Dark World", "Bowser in the Fire Sea", "Bowser in the Sky", "The Princess\u2019s Secret Slide", "Cavern of the Metal Cap",
        "Tower of the Wing Cap", "Vanish Cap under the Moat", "Wing Mario over the Rainbow", "The Secret Aquarium")
    private val acts = arrayOf(
        arrayOf("Big Bob-omb on the Summit", "Footrace with Koopa the Quick", "Shoot to the Island in the Sky", "Find the 8 Red Coins", "Mario Wings to the Sky", "Behind Chain Chomp\u2019s Gate"),
        arrayOf("Chip off Whomp\u2019s Block", "To the Top of the Fortress", "Shoot into the Wild Blue", "Red Coins on the Floating Isle", "Fall onto the Caged Island", "Blast Away the Wall"),
        arrayOf("Plunder in the Sunken Ship", "Can the Eel Come Out to Play?", "Treasure of the Ocean Cave", "Red Coins on the Ship Afloat", "Blast to the Stone Pillar", "Through the Jet Stream"),
        arrayOf("Slip Slidin\u2019 Away", "Li\u2019l Penguin Lost", "Big Penguin Race", "Frosty Slide for 8 Red Coins", "Snowman\u2019s Lost His Head", "Wall Kicks Will Work"),
        arrayOf("Go on a Ghost Hunt", "Ride Big Boo\u2019s Merry-Go-Round", "Secret of the Haunted Books", "Seek the 8 Red Coins", "Big Boo\u2019s Balcony", "Eye to Eye in the Secret Room"),
        arrayOf("Swimming Beast in the Cavern", "Elevate for 8 Red Coins", "Metal-Head Mario Can Move!", "Navigating the Toxic Maze", "A-Maze-ing Emergency Exit", "Watch for Rolling Rocks"),
        arrayOf("Boil the Big Bully", "Bully the Bullies", "8-Coin Puzzle with 15 Pieces", "Red-Hot Log Rolling", "Hot-Foot-It into the Volcano", "Elevator Tour in the Volcano"),
        arrayOf("In the Talons of the Big Bird", "Shining atop the Pyramid", "Inside the Ancient Pyramid", "Stand Tall on the Four Pillars", "Free Flying for 8 Red Coins", "Pyramid Puzzle"),
        arrayOf("Board Bowser\u2019s Sub", "Chests in the Current", "Pole-Jumping for Red Coins", "Through the Jet Stream", "The Manta Ray\u2019s Reward", "Collect the Caps..."),
        arrayOf("Snowman\u2019s Big Head", "Chill with the Bully", "In the Deep Freeze", "Whirl from the Freezing Pond", "Shell Shreddin\u2019 for Red Coins", "Into the Igloo"),
        arrayOf("Shocking Arrow Lifts!", "Top o\u2019 the Town", "Secrets in the Shallows & Sky", "Express Elevator--Hurry Up!", "Go to Town for Red Coins", "Quick Race through Downtown!"),
        arrayOf("Scale the Mountain", "Mystery of the Monkey Cage", "Scary \u2019Shrooms, Red Coins", "Mysterious Mountainside", "Breathtaking View from Bridge", "Blast to the Lonely Mushroom"),
        arrayOf("Pluck the Piranha Flower", "The Tip Top of the Huge Island", "Rematch with Koopa the Quick", "Five Itty Bitty Secrets", "Wiggler\u2019s Red Coins", "Make Wiggler Squirm"),
        arrayOf("Roll into the Cage", "The Pit and the Pendulums", "Get a Hand", "Stomp on the Thwomp", "Timed Jumps on Moving Bars", "Stop Time for Red Coins"),
        arrayOf("Cruiser Crossing the Rainbow", "The Big House in the Sky", "Coins Amassed in a Maze", "Swingin\u2019 in the Breeze", "Tricky Triangles!", "Somewhere over the Rainbow"))
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 32) return null
        val w0 = word(snap, 0)
        val coins = (w0 shr 16).toShort().toInt(); val stars = (w0 and 0xFFFF).toShort().toInt()
        val lives = (word(snap, 4) shr 16) and 0xFF
        val course = (word(snap, 8) and 0xFFFF).toShort().toInt()
        val act = (word(snap, 12) shr 16).toShort().toInt()
        val level = (word(snap, 16) shr 16).toShort().toInt()
        val inLevel = word(snap, 20) != 0; val demo = word(snap, 24) != 0; val credits = word(snap, 28) != 0
        if (level == 25) return "Watching the ending" to null
        if (!inLevel || demo) return "In the menus" to null
        if (credits) return "Watching the credits" to null
        val details = when {
            course in 1..15 -> courses[course - 1] + (acts[course - 1].getOrNull(act - 1)?.let { " \u00B7 $it" } ?: "")
            course in 16..24 -> courses[course - 1]
            level == 6 -> "Inside the castle"
            level == 16 -> "Outside the castle"
            level == 26 -> "In the castle courtyard"
            else -> return null
        }
        if (stars !in 0..120 || coins < 0) return null
        saveFile = if (snap.size >= 36) (word(snap, 32) and 0xFFFF).takeIf { it in 1..4 }?.let { "File ${'A' + it - 1}" } else null
        stats(details.substringBefore(" \u00B7 "), lives, "Stars" to stars)
        return details to "\u2605 $stars \u00B7 ${lives(lives)} \u00B7 ${coins(coins)}"
    }
}

/** a binary-coded decimal byte (0x42 is 42) */
private fun bcd(b: Int) = (b shr 4) * 10 + (b and 0xF)

/**
 * Super Mario Land (Game Boy, not the Japanese version). From Data Crystal's RAM map, read through the core's memory map with Game Boy
 * addresses: lives (0xDA15, decimal digits), coins (0xFFFA, decimal digits), power (0xFF99: 0 small, 2 big), the superball (0xFFB5: 2)
 * and the world and stage, which the game only keeps as the digits on screen (0x982C and 0x982E in video memory).
 */
class SuperMarioLand : GameWatch() {
    override val mapped = true
    override var offsets = intArrayOf(0xDA15, 0xFFFA, 0xFF99, 0xFFB5, 0x982C, 0x982E)
    override var lengths = intArrayOf(1, 1, 1, 1, 1, 1)
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 6) return null
        val lives = bcd(u8(snap, 0)); val coins = bcd(u8(snap, 1)); val power = u8(snap, 2); val ball = u8(snap, 3) == 2
        val world = u8(snap, 4); val stage = u8(snap, 5)
        val form = when { ball -> "Superball"; power == 2 -> "Super"; else -> "Small" }
        // the world and stage are the digits drawn on screen: when they're readable (the tile of a digit is the digit itself, or the
        // digit after the letters' tiles), else just Mario
        fun digit(t: Int) = when (t) { in 0..9 -> t; in 0x30..0x39 -> t - 0x30; else -> -1 }
        val w = digit(world); val st = digit(stage)
        val where = if (w in 1..4 && st in 1..3) "World $w-$st \u00B7 " else ""
        if (lives > 99 || coins > 99) return null
        stats(if (w in 1..4 && st in 1..3) "World $w-$st" else null, lives)
        return "$where$form Mario" to "${lives(lives)} \u00B7 ${coins(coins)}"
    }
}

/**
 * Super Mario Bros. Deluxe (Game Boy Color, US: AHYE). From Data Crystal's RAM map and notes, read through the core's memory map: the
 * set (0xC160: 0 the original, 1 For Super Players), the level (0xC162: 0 is 1-1, four to a world), lives (0xC17F), growth (0xC1C5),
 * fire (0xC1CE), coins (0xC1F2) and the mode (0xFFB5: 3 the title, 5/8 the map, 0x0C paused, 0x0E game over, menus above).
 */
class SuperMarioBrosDeluxe : GameWatch() {
    override val mapped = true
    override var offsets = intArrayOf(0xC160, 0xC162, 0xC17F, 0xC1C5, 0xC1CE, 0xC1F2, 0xFFB5)
    override var lengths = intArrayOf(1, 1, 1, 1, 1, 1, 1)
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 7) return null
        val set = u8(snap, 0); val level = u8(snap, 1); val lives = u8(snap, 2); val big = u8(snap, 3) == 1; val fire = u8(snap, 4) != 0
        val coins = u8(snap, 5); val mode = u8(snap, 6)
        when (mode) {
            in 0..3 -> return "On the title screen" to null
            0x0E, 0x11 -> return "Game over" to null
            in 0x12..0x41 -> if (mode != 0x22 && mode != 0x3A) return "In the menus" to null
        }
        val last = if (set == 1) 0x33 else 0x1F
        if (level > last) return null          // (a bonus room: no change)
        val w = level / 4; val world = if (w < 8) "${w + 1}" else "${"9ABCD"[w - 8]}"
        val form = when { fire -> "Fire"; big -> "Super"; else -> "Small" }
        val where = (if (mode == 5 || mode == 8) "World $world (map)" else "World $world-${level % 4 + 1}") + " \u00B7 $form Mario"
        stats(if (mode == 5 || mode == 8) "World $world (map)" else "World $world-${level % 4 + 1}", lives)
        return where to "${lives(lives)} \u00B7 ${coins(coins)}" + if (set == 1) " \u00B7 For Super Players" else ""
    }
}

/**
 * Super Mario Advance (GBA, US: AMAE), its Super Mario Bros. 2. From Data Crystal's RAM map, with GBA addresses through the core's
 * memory map: the level (0x03001160, 0 is 1-1, three to a world), the mode (0x030019B0: 2 the title and files, 3 playing, 4 Mario Bros.)
 * and the character (0x03001C70: Mario, Peach, Toad, Luigi).
 */
class SuperMarioAdvance : GameWatch() {
    override val mapped = true
    override var offsets = intArrayOf(0x03001160, 0x030019B0, 0x03001C70)
    override var lengths = intArrayOf(1, 1, 1)
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 3) return null
        val level = u8(snap, 0); val mode = u8(snap, 1)
        if (mode == 4 || mode == 1) return "Mario Bros. Classic" to null
        if (mode != 3) return "On the title screen" to null
        val who = when (u8(snap, 2)) { 0 -> "Mario"; 1 -> "Peach"; 2 -> "Toad"; 3 -> "Luigi"; else -> return null }
        if (level > 0x13) return null
        stats("World ${level / 3 + 1}-${level % 3 + 1}", null)
        return "World ${level / 3 + 1}-${level % 3 + 1}" to "Playing as $who"
    }
}

/**
 * Super Mario World: Super Mario Advance 2 (GBA, US: AA2E). From Data Crystal's RAM map (the US/Australian version): lives
 * (0x030042BC, one fewer than shown, as in Super Mario World), who's playing (0x030042FC), coins (0x030042FF) and power (0x03004300).
 * It doesn't say where you are.
 */
class SuperMarioAdvance2 : GameWatch() {
    override val mapped = true
    override var offsets = intArrayOf(0x030042BC, 0x030042FC, 0x030042FF)
    override var lengths = intArrayOf(1, 1, 2)
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 4) return null
        val lives = u8(snap, 0); val who = if (u8(snap, 1) == 1) "Luigi" else "Mario"; val coins = u8(snap, 2)
        val form = when (u8(snap, 3)) { 0 -> "Small"; 1 -> "Super"; 2 -> "Cape"; 3 -> "Fire"; else -> return null }
        if (coins > 99 || lives > 99) return null
        stats(null, lives + 1)
        return "$form $who" to "${lives(lives + 1)} \u00B7 ${coins(coins)}"
    }
}

/**
 * Super Mario Advance 4: Super Mario Bros. 3 (GBA, US: AX4E). From Data Crystal's RAM map: the world (0x03002A69, from 0), Mario's and
 * Luigi's lives (0x03002A6A, 0x03002A6C) and coins (0x03002C58, 0x03002C83), who's playing (0x03002D77) and the form (0x03003F5B).
 */
class SuperMarioAdvance4 : GameWatch() {
    override val mapped = true
    override var offsets = intArrayOf(0x03002A69, 0x03002A6A, 0x03002A6C, 0x03002C58, 0x03002C83, 0x03002D77, 0x03003F5B)
    override var lengths = intArrayOf(1, 1, 1, 1, 1, 1, 1)
    private val forms = arrayOf("Small", "Super", "Fire", "Raccoon", "Frog", "Tanooki", "Hammer", "Cape")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (snap.size < 7) return null
        val world = u8(snap, 0); val luigi = u8(snap, 5) == 1
        val lives = u8(snap, if (luigi) 2 else 1); val coins = u8(snap, if (luigi) 4 else 3)
        val form = forms.getOrNull(u8(snap, 6)) ?: return null
        if (world > 8) return null
        val w = if (world == 8) "World 9" else "World ${world + 1}"
        stats(w, lives)
        return "$w \u00B7 $form ${if (luigi) "Luigi" else "Mario"}" to "${lives(lives)} \u00B7 ${coins(coins)}"
    }
}
