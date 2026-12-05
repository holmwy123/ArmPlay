package com.armplay

/*
 * More N64 games for Discord's details line (and, for F-Zero X and Wave Race 64, the Race board). Addresses, offsets and names come
 * from the gameslate-n64 project (MIT licence), which takes them from each game's decompilation and checked them while playing.
 * Each class says which release it reads (the ROM header's code and version); any other release gets nothing rather than nonsense.
 * NOT YET CHECKED IN ARMPLAY: see the backlog's "verify" list.
 */

/** an N64 game read at its own addresses (0x80xxxxxx): the emulator keeps RAM as 32-bit words in the phone's byte order, so each
 *  field is watched as the whole words it sits in, and read back byte by byte the way the N64 sees it (big-endian) */
abstract class N64Game(private val addrs: List<Pair<Long, Int>>) : GameWatch() {
    private val starts = LongArray(addrs.size); private val at = IntArray(addrs.size); private var total = 0
    final override var offsets: IntArray = IntArray(0)
    final override var lengths: IntArray = IntArray(0)
    init {
        val o = IntArray(addrs.size); val l = IntArray(addrs.size)
        for ((i, f) in addrs.withIndex()) {
            val s = f.first and 0xFFFFFFFCL; val e = (f.first + f.second + 3) and 0xFFFFFFFCL
            starts[i] = s; o[i] = (s and 0x7FFFFF).toInt(); l[i] = (e - s).toInt(); at[i] = total; total += l[i]
        }
        offsets = o; lengths = l
    }
    protected fun ok(s: ByteArray) = s.size >= total
    /** field [f]'s byte at [add] past its address */
    protected fun b8(s: ByteArray, f: Int, add: Int = 0): Int { val rel = (addrs[f].first + add - starts[f]).toInt(); return s[at[f] + (rel xor 3)].toInt() and 0xFF }
    protected fun s8(s: ByteArray, f: Int, add: Int = 0) = b8(s, f, add).toByte().toInt()
    protected fun b16(s: ByteArray, f: Int, add: Int = 0) = (b8(s, f, add) shl 8) or b8(s, f, add + 1)
    protected fun s16(s: ByteArray, f: Int, add: Int = 0) = b16(s, f, add).toShort().toInt()
    protected fun b32(s: ByteArray, f: Int, add: Int = 0) = (b16(s, f, add) shl 16) or b16(s, f, add + 2)
    protected fun f32(s: ByteArray, f: Int, add: Int = 0) = java.lang.Float.intBitsToFloat(b32(s, f, add))
    protected fun place1(p: Int) = place(p - 1)          // (1 is 1st)
    protected fun n(count: Int, one: String, many: String = one + "s") = "$count " + if (count == 1) one else many
}

/** Mario Party, US (CLBE v0): the board and turn, or the mini-game; player 1's stars and coins */
class MarioParty : N64Game(listOf(0x800C56D0L to 4, 0x800F09F4L to 4, 0x800ED5C0L to 0x0A, 0x800F32B0L to 0x10)) {
    private val minigames = mapOf(0x00 to "Memory Match", 0x02 to "Slot Machine", 0x03 to "Buried Treasure", 0x04 to "Treasure Divers", 0x05 to "Shell Game", 0x06 to "An unused mini-game", 0x07 to "Hot Bob-omb", 0x08 to "An unused mini-game", 0x09 to "Pipe Maze", 0x0A to "Ghost Guess", 0x0B to "Musical Mushroom", 0x0C to "Pedal Power", 0x0D to "Crazy Cutter", 0x0E to "Face Lift", 0x0F to "Whack-a-Plant", 0x11 to "Bowl Over", 0x12 to "Ground Pound", 0x13 to "Balloon Burst", 0x14 to "Coin Block Blitz", 0x15 to "Coin Block Bash", 0x16 to "Skateboard Scamper", 0x17 to "Box Mountain Mayhem", 0x18 to "Platform Peril", 0x19 to "Teetering Towers", 0x1A to "Mushroom Mix-up", 0x1B to "Hammer Drop", 0x1C to "Grab Bag", 0x1D to "Bobsled Run", 0x1E to "Bumper Balls", 0x1F to "Tightrope Treachery", 0x20 to "Knock Block Tower", 0x21 to "Tipsy Tourney", 0x22 to "Bombs Away", 0x23 to "Crane Game", 0x24 to "Coin Shower Flower", 0x25 to "Slot Car Derby", 0x26 to "Mario Bandstand", 0x27 to "Desert Dash", 0x28 to "Shy Guy Says", 0x29 to "Limbo Dance", 0x2A to "A mini-game", 0x2B to "Cast Aways", 0x2C to "Key-pa-Way", 0x2D to "Running of the Bulb", 0x2E to "Hot Rope Jump", 0x2F to "Handcar Havoc", 0x30 to "Deep Sea Divers", 0x33 to "Paddle Battle", 0x34 to "Bumper Ball Maze")
    private val boards = arrayOf("DK’s Jungle Adventure", "Peach’s Birthday Cake", "Yoshi’s Tropical Island", "Wario’s Battle Canyon",
        "Luigi’s Engine Room", "Mario’s Rainbow Castle", "Bowser’s Magma Mountain", "Eternal Star", "The tutorial board", "Mini-Game Stadium")
    private val boardOverlays = (0x36..0x3E).toSet() + 0x7F
    /** Chance Time, the last five turns, results, star buys, each board's visits... (the board's own calls: still on that board) */
    private val boardEvents = setOf(0x01, 0x35, 0x62, 0x64, 0x65, 0x7B, 0x80) + (0x3F..0x60).filter { it != 0x58 }
    private val chars = arrayOf("Mario", "Luigi", "Peach", "Yoshi", "Wario", "DK")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap) || b32(snap, 0) != 0x36) return null          // (still starting up)
        val ov = b32(snap, 1)
        minigames[ov]?.let { return it to "Mini-game" }
        if (ov !in boardOverlays && ov !in boardEvents) return "In the menus" to null
        val board = boards.getOrNull(s16(snap, 2, 2)) ?: return null
        val turn = s16(snap, 2, 8); val max = s16(snap, 2, 6)
        val ch = chars.getOrNull(b8(snap, 3, 4)); val coins = s16(snap, 3, 8); val stars = s16(snap, 3, 0xC)
        if (coins !in 0..999 || stars !in 0..99) return null
        return (if (max in 1..99 && turn in 1..max) "$board · Turn $turn/$max" else board) to listOfNotNull(ch, "★ $stars", coins(coins)).joinToString(" · ")
    }
}

/** Mario Party 3, US (NMVE v0) */
class MarioParty3 : N64Game(listOf(0x800CE200L to 4, 0x800CD058L to 0x10, 0x800D1108L to 0x10)) {
    private val overlays = arrayOf("selmenu2", "hand_line_sinker", "coconut_conk", "spotlight_swim", "boulder_ball", "crazy_cogs", "hide_and_sneak", "ridiculous_relay", "thwomp_pull", "river_raiders", "tidal_toss", "eatsa_pizza", "baby_bowser_broadside", "pump_pump_away", "hyper_hydrants", "picking_panic", "cosmic_coaster", "puddle_paddle", "etch_n_catch", "log_jam", "slot_synch", "treadmill_grill", "toadstool_titan", "aces_high", "bounce_n_trounce", "ice_rink_risk", "locked_out", "chip_shot_challenge", "parasol_plummet", "messy_memory", "picture_imperfect", "marios_puzzle_party", "the_beat_goes_on", "mpiq", "curtain_call", "water_whirled", "fridged_bridges", "awful_tower", "cheep_cheep_chase", "pipe_cleaners", "snowball_summit", "all_fired_up", "stacked_deck", "three_door_monty", "rockin_raceway", "merry_go_chomp", "slapdown", "storm_chasers", "eye_sore", "vine_with_me", "popgun_pickoff", "end_of_the_line", "bowser_toss", "baby_bowser_bonkers", "motor_rooter", "silly_screws", "crowd_cover", "tick_tock_hop", "fowl_play", "winners_wheel", "hey_batter_batter", "bobbing_bow_loons", "dorrie_dip", "swinging_with_sharks", "swing_n_swipe", "stardust_battle", "game_guys_roulette", "game_guys_lucky_7", "game_guys_magic_boxes", "game_guys_sweet_surprise", "dizzy_dinghies", "boardcall", "ChillyWaters", "w02", "w03", "w04", "w05", "w06", "w10", "boardresult", "koopa", "last5", "majinlamp", "opboard", "opboardtutorial", "boardresult2", "mchar", "mchar2", "ovl_boot", "sldebug", "duelcall", "duel01", "duel02", "duel03", "duel04", "duel05", "duel06", "duel10", "duelresult", "duelresult2", "opduel", "opdueltutorial", "storydebug", "slerror", "mgenter", "mgmode", "chancetime", "mstory1", "mstory2", "mstory3", "mstory4", "mstory5", "inst", "mgresultboard", "mgresultdealer", "mgresultduel", "mgresultbattle", "storycall", "meschk", "modesel", "msetup", "filesel", "opening", "option", "staff", "storyresult", "name_7E", "selmenu")
    private val minigames = mapOf("hand_line_sinker" to "Hand Line Sinker", "coconut_conk" to "Coconut Conk", "spotlight_swim" to "Spotlight Swim", "boulder_ball" to "Boulder Ball", "crazy_cogs" to "Crazy Cogs", "hide_and_sneak" to "Hide And Sneak", "ridiculous_relay" to "Ridiculous Relay", "thwomp_pull" to "Thwomp Pull", "river_raiders" to "River Raiders", "tidal_toss" to "Tidal Toss", "eatsa_pizza" to "Eatsa Pizza", "baby_bowser_broadside" to "Baby Bowser Broadside", "pump_pump_away" to "Pump Pump Away", "hyper_hydrants" to "Hyper Hydrants", "picking_panic" to "Picking Panic", "cosmic_coaster" to "Cosmic Coaster", "puddle_paddle" to "Puddle Paddle", "etch_n_catch" to "Etch N Catch", "log_jam" to "Log Jam", "slot_synch" to "Slot Synch", "treadmill_grill" to "Treadmill Grill", "toadstool_titan" to "Toadstool Titan", "aces_high" to "Aces High", "bounce_n_trounce" to "Bounce N Trounce", "ice_rink_risk" to "Ice Rink Risk", "locked_out" to "Locked Out", "chip_shot_challenge" to "Chip Shot Challenge", "parasol_plummet" to "Parasol Plummet", "messy_memory" to "Messy Memory", "picture_imperfect" to "Picture Imperfect", "marios_puzzle_party" to "Marios Puzzle Party", "the_beat_goes_on" to "The Beat Goes On", "mpiq" to "Mpiq", "curtain_call" to "Curtain Call", "water_whirled" to "Water Whirled", "fridged_bridges" to "Fridged Bridges", "awful_tower" to "Awful Tower", "cheep_cheep_chase" to "Cheep Cheep Chase", "pipe_cleaners" to "Pipe Cleaners", "snowball_summit" to "Snowball Summit", "all_fired_up" to "All Fired Up", "stacked_deck" to "Stacked Deck", "three_door_monty" to "Three Door Monty", "rockin_raceway" to "Rockin Raceway", "merry_go_chomp" to "Merry Go Chomp", "slapdown" to "Slapdown", "storm_chasers" to "Storm Chasers", "eye_sore" to "Eye Sore", "vine_with_me" to "Vine With Me", "popgun_pickoff" to "Popgun Pickoff", "end_of_the_line" to "End Of The Line", "bowser_toss" to "Bowser Toss", "baby_bowser_bonkers" to "Baby Bowser Bonkers", "motor_rooter" to "Motor Rooter", "silly_screws" to "Silly Screws", "crowd_cover" to "Crowd Cover", "tick_tock_hop" to "Tick Tock Hop", "fowl_play" to "Fowl Play", "winners_wheel" to "Winners Wheel", "hey_batter_batter" to "Hey Batter Batter", "bobbing_bow_loons" to "Bobbing Bow Loons", "dorrie_dip" to "Dorrie Dip", "swinging_with_sharks" to "Swinging With Sharks", "swing_n_swipe" to "Swing N Swipe", "stardust_battle" to "Stardust Battle", "game_guys_roulette" to "Game Guys Roulette", "game_guys_lucky_7" to "Game Guys Lucky 7", "game_guys_magic_boxes" to "Game Guys Magic Boxes", "game_guys_sweet_surprise" to "Game Guys Sweet Surprise", "dizzy_dinghies" to "Dizzy Dinghies")
    private val boardOverlays = setOf("ChillyWaters", "w02", "w03", "w04", "w05", "w06", "w10")
    private val boardEvents = setOf("boardcall", "boardresult", "boardresult2", "koopa", "last5", "majinlamp", "opboard", "opboardtutorial", "chancetime",
        "mgenter", "inst", "mgresultboard", "mgresultdealer", "mgresultduel", "mgresultbattle")
    private val duelEvents = setOf("duelcall", "duelresult", "duelresult2", "opduel", "opdueltutorial")
    private val boards = arrayOf("Chilly Waters", "Deep Bloober Sea", "Spiny Desert", "Woody Woods", "Creepy Cavern", "Waluigi’s Island")
    private val chars = arrayOf("Mario", "Luigi", "Peach", "Yoshi", "Wario", "DK", "Waluigi", "Daisy")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val name = overlays.getOrNull(b32(snap, 0)) ?: return null
        minigames[name]?.let { return it to "Mini-game" }
        val story = (b8(snap, 1, 0) and 0x04) != 0
        val duel = Regex("duel\\d\\d").matches(name) || name in duelEvents
        if (name == "staff") return "Watching the credits" to null
        if (name !in boardOverlays && name !in boardEvents && !duel) return "In the menus" to null
        val board = if (duel) "A Duel Map" else boards.getOrNull(s8(snap, 1, 1)) ?: "A board"
        val turn = s8(snap, 1, 3); val max = s8(snap, 1, 2)
        val ch = chars.getOrNull(b8(snap, 2, 3)); val coins = s16(snap, 2, 0xA); val stars = s8(snap, 2, 0xE)
        if (coins !in 0..999 || stars !in 0..99) return null
        val where = (if (story) "Story · " else "") + board
        val going = max in 1..99 && turn in 1..max          // (before the first turn the players' numbers can still be from the last game or the demo)
        // (on a Duel Map the star field holds something else: Mario Party 3's own code uses it for damage)
        return (if (going) "$where · Turn $turn/$max" else where) to
            (if (going) listOfNotNull(ch, if (duel) null else "★ $stars", coins(coins)).joinToString(" · ") else ch)
    }
}

/** Paper Mario, US (NMQE v0): the area (or a battle), Mario's level, HP, FP and coins */
class PaperMario : N64Game(listOf(0x80151708L to 4, 0x80074094L to 0x1A, 0x8010F290L to 0x12)) {
    private val areas = arrayOf("Goomba Region", "Toad Town", "Toad Town Tunnels", "Inside the Whale", "Peach’s Castle", "Shooting Star Summit",
        "Koopa Village", "Koopa Bros. Fortress", "Mt. Rugged", "Dry Dry Outpost", "Dry Dry Desert", "Dry Dry Ruins", "Forever Forest", "Boo’s Mansion",
        "Gusty Gulch", "Tubba Blubba’s Castle", "Shy Guy’s Toy Box", "Jade Jungle", "Mt. Lavalava", "Flower Fields", "Shiver Region", "Crystal Palace",
        "Bowser’s Castle", "Outside Peach’s Castle", "The ending", "Minigames", "Game over", "A test map")
    private val world = setOf(0x80035D54.toInt(), 0x8003497C.toInt(), 0x80034C3C.toInt(), 0x80035EEC.toInt(), 0x8003617C.toInt())
    private val battle = setOf(0x800338E4.toInt(), 0x80033BC0.toInt())
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val step = b32(snap, 0); val context = s8(snap, 1, 0); val demo = s8(snap, 1, 1); val area = s16(snap, 1, 0x16)
        if (demo != 0 || (step !in world && step !in battle)) return "In the menus" to null
        val name = areas.getOrNull(area) ?: return null
        val hp = s8(snap, 2, 2); val maxHp = s8(snap, 2, 3); val fp = s8(snap, 2, 5); val maxFp = s8(snap, 2, 6); val lv = s8(snap, 2, 9); val coins = s16(snap, 2, 0xC)
        stats(null, null, "Level" to lv)
        if (lv !in 1..27 || maxHp !in 1..99 || coins !in 0..999) return null
        val details = if (step in battle || context == 1) "In a battle · $name" else name
        return details to "Lv $lv · HP $hp/$maxHp · FP $fp/$maxFp · ${coins(coins)}"
    }
}

/** Super Smash Bros., US (NALE v0): the stage and mode; player 1's fighter, KOs and stocks */
class SmashBros : N64Game(listOf(0x800A4AD0L to 0x14, 0x800A50E8L to 4, 0x800A4EF8L to 0x1F0, 0x800A4B18L to 0x1F0)) {
    private val fighters = arrayOf("Mario", "Fox", "Donkey Kong", "Samus", "Luigi", "Link", "Yoshi", "Captain Falcon", "Kirby", "Pikachu", "Jigglypuff", "Ness")
    private val stages = arrayOf("Peach’s Castle", "Sector Z", "Congo Jungle", "Planet Zebes", "Hyrule Castle", "Yoshi’s Island", "Dream Land",
        "Saffron City", "Mushroom Kingdom", "Dream Land (beta)", "Test stage", "How to Play", "Yoshi’s Island", "Meta Crystal", "Duel Zone",
        "Race to the Finish", "Final Destination")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val scene = b8(snap, 0, 0); val prev = b8(snap, 0, 1); val port = b8(snap, 0, 0x13)
        val ptr = b32(snap, 1).toLong() and 0xFFFFFFFFL
        val f = when (ptr) { 0x800A4EF8L -> 2; 0x800A4B18L -> 3; else -> -1 }
        val mode = when {
            scene == 22 -> "VS"
            scene == 52 || (scene == 1 && (prev == 13 || prev == 14) && f == 3) -> "1P Game"
            scene == 53 -> "Bonus"
            scene == 54 -> "Training"
            else -> null
        }
        if (mode == null || f < 0) return if (scene == 1) "In the menus" to null else "In the menus" to null
        val g = b8(snap, f, 1)
        val stage = when { g < stages.size -> stages[g]; g < 29 -> "Break the Targets"; g < 41 -> "Board the Platforms"; else -> return null }
        val p = 0x20 + (port and 3) * 0x74
        val fighter = fighters.getOrNull(b8(snap, f, p + 3)) ?: return null
        val kos = (0 until 4).sumOf { b32(snap, f, p + 0x18 + it * 4) }; val stocks = s8(snap, f, p + 0xB)
        return "$mode · $stage" to listOfNotNull(fighter, if (kos in 1..999) n(kos, "KO") else null, if (mode == "VS" && stocks in 0..99) n(stocks + 1, "stock") + " left" else null).joinToString(" · ")
    }
}

/** Star Fox 64, US 1.0 (NFXE v0) and 1.1 (v1: the same variables 0xA190 higher): the planet, hits, lives and bombs */
class StarFox64(v1: Boolean) : N64Game(listOf(0x8016D6A4L to 4, 0x8016E0A4L to 4, 0x80157900L to 0x18, 0x8016DC10L to 4).map { (a, l) -> (a + if (v1) 0xA190L else 0L) to l }) {
    private val levels = arrayOf("Corneria", "Meteo", "Sector X", "Area 6", "Level 4", "Sector Y", "Venom", "Solar", "Zoness", "Venom (Andross)", "Training",
        "Macbeth", "Titania", "Aquas", "Fortuna", "Level 15", "Katina", "Bolse", "Sector Z", "Venom (Star Wolf)", "Versus")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        return when (b32(snap, 0)) {
            7 -> {
                val lv = levels.getOrNull(b32(snap, 1)) ?: return null
                val hits = b32(snap, 2, 8); val lives = s16(snap, 2, 0x12); val bombs = b32(snap, 3)
                if (hits !in 0..9999 || lives !in 0..99) return null
                lv to listOfNotNull(n(hits, "hit"), lives(lives), if (bombs in 0..9) n(bombs, "bomb") else null).joinToString(" · ")
            }
            4 -> "Choosing a route on the map" to null
            5 -> "Game over" to null
            8 -> "Watching the credits" to null
            else -> "In the menus" to null
        }
    }
}

/** F-Zero X, US (CFZE v0): the course, lap and place; a finished race goes on the Race board with its time */
class FZeroX : N64Game(listOf(0x800DCE44L to 4, 0x800CD044L to 2, 0x800CD010L to 1, 0x800DCE5CL to 1, 0x800CD008L to 8, 0x800F8514L to 4,
        0x802C4924L to 4, 0x802C4BC0L to 0x10)) {
    private val courses = arrayOf("Mute City", "Silence", "Sand Ocean", "Devil’s Forest", "Big Blue", "Port Town", "Sector Alpha", "Red Canyon",
        "Devil’s Forest 2", "Mute City 2", "Big Blue 2", "White Land", "Fire Field", "Silence 2", "Sector Beta", "Red Canyon 2", "White Land 2",
        "Mute City 3", "Rainbow Road", "Devil’s Forest 3", "Space Plant", "Sand Ocean 2", "Port Town 2", "Big Hand")
    private val classes = arrayOf("Novice", "Standard", "Expert", "Master")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val gm = b32(snap, 0); val mode = gm and 31
        if (gm < 0 || s16(snap, 1) != 0 || s8(snap, 2) != 0) return "In the menus" to null
        val m = when (mode) { 1 -> "Grand Prix"; 2 -> "Practice"; 14 -> "Time Attack"; 21 -> "Death Race"; 3, 4, 5 -> "VS"; 11, 12 -> return "Watching the credits" to null; else -> return "In the menus" to null }
        val c = b32(snap, 5)
        val course = courses.getOrNull(c) ?: when (c) { in 48..53 -> "X Cup race ${c - 47}"; 54 -> "Death Race"; in 24..29 -> "Edit course ${c - 23}"; else -> return null }
        val flags = b32(snap, 6); val time = b32(snap, 7, 0); val lap = s16(snap, 7, 8); val pos = b32(snap, 7, 0xC)
        val laps = b32(snap, 4, 4); val cls = classes.getOrNull(b32(snap, 4, 0))
        val done = (flags and 0x2000000) != 0; val out = (flags and (0x40000 or 0x8000000)) != 0
        val solo = mode == 2 || mode == 14
        finish(Race(course, if (solo || pos !in 1..30) null else pos, if (time in 1..3_600_000) time.toLong() else null, if (mode == 1 && cls != null) "$cls Grand Prix" else m),
            done && !out, !done && lap in 0..laps)
        val lapText = when { done -> "Finished"; out -> "Retired"; laps in 1..9 && lap in 1..laps -> "Lap $lap/$laps"; else -> null }
        val state = listOfNotNull(if (!solo && pos in 1..30) "${place1(pos)} place" else null, if (mode == 1 && cls != null) "$cls Grand Prix" else m).joinToString(" · ")
        return listOfNotNull(course, lapText).joinToString(" · ") to state
    }
}

/** Kirby 64: The Crystal Shards, US (NK4E v0): the stage, lives and Crystal Shards found */
class Kirby64 : N64Game(listOf(0x800BE4F0L to 4, 0x800BE500L to 8, 0x800D6B98L to 8, 0x800D6BC8L to 24, 0x800D6E4CL to 4)) {
    private val worlds = arrayOf("Pop Star" to 4, "Rock Star" to 5, "Aqua Star" to 5, "Neo Star" to 5, "Shiver Star" to 5, "Ripple Star" to 4, "Dark Star" to 1)
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val st = b32(snap, 0)
        var w = b32(snap, 2, 0); var l = b32(snap, 2, 4)
        if (st == 15 || st == 33) { val aw = b32(snap, 1, 0); val al = b32(snap, 1, 4); if (st == 33 || aw != 0 || al != 0) { w = aw; l = al } }
        val shards = (0 until 24).sumOf { Integer.bitCount(b8(snap, 3, it)) }; val lives = b32(snap, 4)
        val state = listOfNotNull(if (lives in 0..99) lives(lives) else null, if (shards in 0..74) n(shards, "Crystal Shard") else null).joinToString(" · ")
        return when (st) {
            15 -> { val (wn, lv) = worlds.getOrNull(w) ?: return null; (if (lv == 1) wn else if (l == lv - 1) "$wn · Boss" else "$wn ${l + 1}") to state }
            33 -> "Boss Butch" to state
            11, 12 -> (worlds.getOrNull(w)?.first?.let { "On $it" } ?: "Choosing a stage") to state
            16, 17 -> "Game over" to null
            18, 19 -> "Watching the ending" to null
            else -> "In the menus" to null
        }
    }
}

/** Yoshi's Story, US (NYSE v0): the page and course, the Yoshi, fruit and melons */
class YoshisStory : N64Game(listOf(0x800F7EA1L to 1, 0x800F8DFCL to 2, 0x800F89D0L to 4, 0x800F8960L to 4, 0x800F8950L to 4, 0x800F8DB0L to 4)) {
    private val yoshis = arrayOf("Green Yoshi", "Red Yoshi", "Yellow Yoshi", "Blue Yoshi", "Light Blue Yoshi", "Pink Yoshi", "White Yoshi", "Black Yoshi")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val scene = b8(snap, 0); val page = b8(snap, 1, 0); val level = b8(snap, 1, 1)
        val fruit = b32(snap, 2); val melons = b32(snap, 3); val yoshi = yoshis.getOrNull(b32(snap, 5))
        if (scene != 7 && scene != 9) return (if (scene == 6) "Choosing a Yoshi" else "In the menus") to null
        if (page !in 0..5 || level !in 0..3 || fruit !in 0..30) return null
        val where = "Page ${page + 1} · Course ${level + 1}" + if (scene == 9) " · Cleared" else ""
        return where to listOfNotNull(yoshi, "$fruit/30 fruit", if (melons in 0..30) n(melons, "melon") else null).joinToString(" · ")
    }
}

/** Donkey Kong 64, US (NDOE v0): where you are, the Kong, and golden bananas */
class DonkeyKong64 : N64Game(listOf(0x8076A0A8L to 4, 0x807444ECL to 1, 0x8074E77CL to 1, 0x807FC950L to 0x5E * 5)) {
    private val maps = mapOf(1 to "Funky\u2019s Store", 2 to "The Donkey Kong arcade game", 5 to "Cranky\u2019s Lab", 6 to "The Jungle Japes minecart ride", 7 to "Jungle Japes", 8 to "The Jungle Japes boss arena", 9 to "Jetpac", 10 to "Kremling Kosh (1)", 14 to "The Angry Aztec race", 15 to "Snide\u2019s H.Q.", 17 to "Hideout Helm", 18 to "Teetering Turtle Trouble (1)", 25 to "Candy\u2019s Music Shop", 26 to "Frantic Factory", 27 to "The Frantic Factory race", 28 to "A level intro", 30 to "Gloomy Galleon", 32 to "Batty Barrel Bandit (1)", 34 to "DK Isles", 38 to "Angry Aztec", 39 to "The Gloomy Galleon race", 40 to "The startup screens", 42 to "Troff \u2019n\u2019 Scoff", 48 to "Fungi Forest", 53 to "Beaver Brawl", 55 to "The Fungi Forest minecart ride", 65 to "Stealthy Snoop (4)", 66 to "Mad Maze Maul (1)", 67 to "Stash Snatch (1)", 68 to "Mad Maze Maul (2)", 69 to "Mad Maze Maul (3)", 72 to "Crystal Caves", 73 to "Kritter Karnage", 74 to "Stash Snatch (2)", 75 to "Stash Snatch (3)", 76 to "The DK Rap", 77 to "Minecart Mayhem (1)", 78 to "Busy Barrel Barrage (1)", 79 to "Busy Barrel Barrage (2)", 80 to "The main menu", 82 to "The Crystal Caves race", 83 to "The Fungi Forest boss arena", 87 to "Creepy Castle", 96 to "Splish-Splash Salvage (1)", 99 to "Speedy Swing Sortie (1)", 101 to "Krazy Kong Klamour (1)", 102 to "Big Bug Bash (1)", 103 to "Searchlight Seek (1)", 104 to "Beaver Bother (1)", 106 to "The Creepy Castle minecart ride", 107 to "The battle arena", 109 to "Monkey Smash Arena (1)", 111 to "The Gloomy Galleon boss arena", 115 to "Kremling Kosh (2)", 116 to "Kremling Kosh (3)", 117 to "Kremling Kosh (4)", 118 to "Teetering Turtle Trouble (2)", 119 to "Teetering Turtle Trouble (3)", 120 to "Teetering Turtle Trouble (4)", 121 to "Batty Barrel Bandit (2)", 122 to "Batty Barrel Bandit (3)", 123 to "Batty Barrel Bandit (4)", 124 to "Mad Maze Maul (4)", 125 to "Stash Snatch (4)", 126 to "Stealthy Snoop (1)", 127 to "Stealthy Snoop (2)", 128 to "Stealthy Snoop (3)", 129 to "Minecart Mayhem (2)", 130 to "Minecart Mayhem (3)", 131 to "Busy Barrel Barrage (3)", 132 to "Splish-Splash Salvage (2)", 133 to "Splish-Splash Salvage (3)", 134 to "Speedy Swing Sortie (2)", 135 to "Speedy Swing Sortie (3)", 136 to "Beaver Bother (2)", 137 to "Beaver Bother (3)", 138 to "Searchlight Seek (2)", 139 to "Searchlight Seek (3)", 140 to "Searchlight Seek (4)", 141 to "Krazy Kong Klamour (2)", 142 to "Krazy Kong Klamour (3)", 143 to "Krazy Kong Klamour (4)", 144 to "Peril Path Panic (1)", 145 to "Peril Path Panic (2)", 146 to "Peril Path Panic (3)", 147 to "Peril Path Panic (4)", 148 to "Big Bug Bash (2)", 149 to "Big Bug Bash (3)", 150 to "Big Bug Bash (4)", 153 to "The opening story", 154 to "The Frantic Factory boss arena", 155 to "Arena Ambush", 156 to "More Kritter Karnage", 157 to "Forest Fracas", 158 to "Bish Bash Brawl", 159 to "Kamikaze Kremlings", 160 to "Plinth Panic", 161 to "Pinnacle Palaver", 162 to "Shockwave Showdown", 169 to "The Jungle Japes lobby", 170 to "The Hideout Helm lobby", 173 to "The Angry Aztec lobby", 174 to "The Gloomy Galleon lobby", 175 to "The Frantic Factory lobby", 176 to "The Training Grounds", 177 to "Dive Challenge", 178 to "The Fungi Forest lobby", 180 to "Orange Challenge", 181 to "Barrel Challenge", 182 to "Vine Challenge", 184 to "The Enguarde bonus stage", 185 to "The Creepy Castle race", 190 to "Monkey Smash Arena (2)", 191 to "The Rambi bonus stage", 192 to "Monkey Smash Arena (3)", 193 to "The Creepy Castle lobby", 194 to "The Crystal Caves lobby", 196 to "The Crystal Caves boss arena", 197 to "The Angry Aztec boss arena", 199 to "The Creepy Castle boss arena", 203 to "The K. Rool fight (Donkey)", 204 to "The K. Rool fight (Diddy)", 205 to "The K. Rool fight (Lanky)", 206 to "The K. Rool fight (Tiny)", 207 to "The K. Rool fight (Chunky)", 214 to "The K. Rool fight (Tiny, shrunk)")
    private val kongs = arrayOf("Donkey Kong", "Diddy", "Lanky", "Tiny", "Chunky", "Krusha", "Rambi", "Enguarde")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val mode = b8(snap, 1)
        if (mode != 0 && mode != 1) return when (mode) { 3 -> "Playing the arcade game" to null; 4 -> "Playing Jetpac" to null; 6 -> null; else -> "In the menus" to null }
        val map = b32(snap, 0); if (map !in 0..220) return null
        val gb = (0 until 5).sumOf { k -> (0 until 14).sumOf { w -> b16(snap, 3, k * 0x5E + 0x42 + w * 2) } }
        stats(null, null, "Golden bananas" to gb)
        if (gb !in 0..201) return null
        return (maps[map] ?: "Exploring") to listOfNotNull(kongs.getOrNull(b8(snap, 2)), n(gb, "golden banana")).joinToString(" · ")
    }
}

/** Diddy Kong Racing, US 1.1 (NDYE v1): the track or world you're in */
class DiddyKongRacing : N64Game(listOf(0x80123A6CL to 4, 0x80123A94L to 2, 0x801216E4L to 4)) {
    private val places = mapOf(0 to ("Central Area" to "hub"), 1 to ("Bluey" to "boss"), 2 to ("Dragon Forest" to "hub"), 3 to ("Fossil Canyon" to "race"), 4 to ("Pirate Lagoon" to "race"), 5 to ("Ancient Lake" to "race"), 6 to ("Walrus Cove" to "race"), 7 to ("Hot Top Volcano" to "race"), 8 to ("Whale Bay" to "race"), 9 to ("Snowball Valley" to "race"), 10 to ("Crescent Island" to "race"), 11 to ("Fire Mountain" to "arena"), 12 to ("Dino Domain" to "hub"), 13 to ("Everfrost Peak" to "race"), 14 to ("Sherbet Island" to "hub"), 15 to ("Spaceport Alpha" to "race"), 16 to ("Horseshoe Gulch" to "race"), 17 to ("Spacedust Alley" to "race"), 18 to ("Greenwood Village" to "race"), 19 to ("Boulder Canyon" to "race"), 20 to ("Windmill Plains" to "race"), 21 to ("Menus backdrop" to "scene"), 22 to ("Character select" to "scene"), 23 to ("Title screen" to "scene"), 24 to ("Snowflake Mountain" to "hub"), 25 to ("Smokey Castle" to "arena"), 26 to ("Darkwater Beach" to "arena"), 27 to ("Icicle Pyramid" to "arena"), 28 to ("Frosty Village" to "race"), 29 to ("Jungle Falls" to "race"), 30 to ("Treasure Caves" to "race"), 31 to ("Haunted Woods" to "race"), 32 to ("Darkmoon Caverns" to "race"), 33 to ("Star City" to "race"), 34 to ("Trophy race results" to "scene"), 35 to ("Future Fun Land" to "hub"), 36 to ("Opening" to "scene"), 37 to ("Wizpig" to "boss"), 38 to ("Tricky" to "boss"), 39 to ("Options backdrop" to "scene"), 40 to ("Bubbler" to "boss"), 41 to ("Smokey" to "boss"), 43 to ("Wizpig amulet" to "scene"), 44 to ("T.T. amulet" to "scene"), 45 to ("Rocket" to "scene"), 46 to ("Tricky (rematch)" to "rematch"), 47 to ("Dino Domain trophy" to "scene"), 48 to ("Snowflake Mountain trophy" to "scene"), 49 to ("Sherbet Island trophy" to "scene"), 50 to ("Dragon Forest trophy" to "scene"), 51 to ("Future Fun Land trophy" to "scene"), 52 to ("Bluey (rematch)" to "rematch"), 53 to ("Bubbler (rematch)" to "rematch"), 54 to ("Smokey (rematch)" to "rematch"), 55 to ("Wizpig (final race)" to "boss"), 56 to ("Party" to "scene"), 57 to ("Tricky appears" to "scene"), 58 to ("Smokey appears" to "scene"), 59 to ("Bluey appears" to "scene"), 60 to ("Wizpig appears" to "scene"), 61 to ("Bubbler appears" to "scene"), 62 to ("Wizpig returns" to "scene"), 63 to ("Ending" to "scene"), 64 to ("Ending (alternate)" to "scene"))
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        if (b32(snap, 0) != 0 || b8(snap, 1, 0) != 0) return "In the menus" to null
        val (name, kind) = places[b32(snap, 2)] ?: return null
        return when (kind) {
            "race" -> "Racing · $name" to null
            "arena" -> "Key challenge · $name" to null
            "boss", "rematch" -> "Boss race · $name" to null
            "hub" -> "Exploring $name" to null
            else -> "In the menus" to null
        }
    }
}

/** Banjo-Kazooie, US 1.0 (NBKE v0): where you are, notes, Jiggies and lives */
class BanjoKazooie : N64Game(listOf(0x8037E8E4L to 4, 0x803835D4L to 4, 0x80385F30L to 0xB0, 0x80385FF0L to 14, 0x803832C0L to 13)) {
    private val maps = mapOf(1 to "Spiral Mountain", 2 to "Mumbo\u2019s Mountain", 5 to "Blubber\u2019s Ship", 6 to "Nipper\u2019s Shell", 7 to "Treasure Trove Cove", 10 to "Sandcastle", 11 to "Clanker\u2019s Cavern", 12 to "Ticker\u2019s Tower", 13 to "Bubblegloop Swamp", 14 to "Mumbo\u2019s Skull", 16 to "Mr. Vile\u2019s lair", 17 to "Tiptup\u2019s choir", 18 to "Gobi\u2019s Valley", 19 to "Memory Game", 20 to "Sandybutt\u2019s Maze", 21 to "Water Pyramid", 22 to "Rubee\u2019s Chamber", 26 to "Inside Jinxy", 27 to "Mad Monster Mansion", 28 to "Church", 29 to "Cellar", 30 to "Title (Nintendo)", 31 to "Title", 32 to "Cutscene: End Not 100", 33 to "Witch Switch Room", 34 to "Inside Clanker", 35 to "Gold Feather Room", 36 to "Tumblar\u2019s Shed", 37 to "Well", 38 to "Napper\u2019s Room", 39 to "Freezeezy Peak", 40 to "Egg Room", 41 to "Note Room", 42 to "Feather Room", 43 to "Secret Church Room", 44 to "Bathroom", 45 to "Bedroom", 46 to "Honeycomb Room", 47 to "Water Drain Barrel", 48 to "Mumbo\u2019s Skull", 49 to "Rusty Bucket Bay", 52 to "Engine Room", 53 to "Warehouse", 54 to "Boathouse", 55 to "Container 1", 56 to "Container 3", 57 to "Crew Cabin", 58 to "Boss Boom Box", 59 to "Storage Room", 60 to "Kitchen", 61 to "Navigation Room", 62 to "Container 2", 63 to "Captain\u2019s Cabin", 64 to "Click Clock Wood", 65 to "Boggy\u2019s Igloo", 67 to "Click Clock Wood (Spring)", 68 to "Click Clock Wood (Summer)", 69 to "Click Clock Wood (Autumn)", 70 to "Click Clock Wood (Winter)", 71 to "Mumbo\u2019s Skull", 72 to "Mumbo\u2019s Skull", 74 to "Spring Mumbo\u2019s Skull", 75 to "Summer Mumbo\u2019s Skull", 76 to "Autumn Mumbo\u2019s Skull", 77 to "Winter Mumbo\u2019s Skull", 83 to "Christmas Tree", 90 to "Summer Zubba Hive", 91 to "Spring Zubba Hive", 92 to "Autumn Zubba Hive", 94 to "Spring Nabnut\u2019s House", 95 to "Summer Nabnut\u2019s House", 96 to "Autumn Nabnut\u2019s House", 97 to "Winter Nabnut\u2019s House", 98 to "Winter Honeycomb Room", 99 to "Autumn Nabnut\u2019s Water Supply", 100 to "Winter Nabnut\u2019s Water Supply", 101 to "Spring Whipcrack Room", 102 to "Summer Whipcrack Room", 103 to "Autumn Whipcrack Room", 104 to "Winter Whipcrack Room", 105 to "Mumbo\u2019s Mountain Lobby", 106 to "Treasure Trove Cove and Clanker\u2019s Cavern Puzzle", 107 to "180 Note Door", 108 to "Red Cauldron Room", 109 to "Treasure Trove Cove Lobby", 110 to "Gobi\u2019s Valley Lobby", 111 to "Freezeezy Peak Lobby", 112 to "Clanker\u2019s Cavern Lobby", 113 to "Statue Room", 114 to "Bubblegloop Swamp Lobby", 116 to "Gobi\u2019s Valley Puzzle", 117 to "Mad Monster Mansion Lobby", 118 to "640 Note Door", 119 to "Rusty Bucket Bay Lobby", 120 to "Rusty Bucket Bay and Mad Monster Mansion Puzzle", 121 to "Click Clock Wood Lobby", 122 to "Crypt", 123 to "Cutscene: Intro Dingpot 1", 124 to "Cutscene: Intro Banjo\u2019s House 1", 125 to "Cutscene: Spiral Mountain 1", 126 to "Cutscene: Spiral Mountain 2", 127 to "Wozza\u2019s Cave", 128 to "Furnace Fun Entrance", 129 to "Cutscene: Intro Dingpot 2", 130 to "Cutscene: Entering Machine Room", 131 to "Cutscene: Game Over Machine Room", 132 to "Cutscene: Unused Machine Room", 133 to "Cutscene: Spiral Mountain 3", 134 to "Cutscene: Spiral Mountain 4", 135 to "Cutscene: Spiral Mountain 5", 136 to "Cutscene: Spiral Mountain 6", 137 to "Cutscene: Intro Banjo\u2019s House 2", 138 to "Cutscene: Intro Banjo\u2019s House 3", 139 to "Anchor Room", 140 to "Banjo\u2019s House", 141 to "Inside Loggo", 142 to "Furnace Fun", 143 to "Sharkfood Island", 144 to "Battlements (Gruntilda)", 145 to "File select", 146 to "Stop n Swop Chamber", 147 to "Dingpot\u2019s room", 148 to "Cutscene: Intro Spiral 7", 149 to "Cutscene: End All 100", 150 to "Cutscene: End Beach 1", 151 to "Cutscene: End Beach 2", 152 to "Cutscene: End Spiral Mountain 1", 153 to "Cutscene: End Spiral Mountain 2")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val mode = b32(snap, 0)
        if (mode == 0 || mode == 1 || mode == 2) return null
        if (mode != 3 && mode != 4) return "In the menus" to null
        val where = maps[b32(snap, 1)] ?: return null
        val notes = (1..10).filter { it != 6 }.sumOf { b8(snap, 3, it) }
        val jiggies = (1..100).count { id -> (b8(snap, 4, (id - 1) / 8) shr (id and 7)) and 1 == 1 }
        val lives = b32(snap, 2, 0x16 * 4)
        if (notes !in 0..900 || lives !in 0..99) return null
        stats(where, lives, "Jiggies" to jiggies, "Notes" to notes)
        return where to listOfNotNull("♪ $notes", n(jiggies, "Jiggy", "Jiggies"), lives(lives)).joinToString(" · ")
    }
}

/** Wave Race 64, US rev1 (NWRE v1): the course, lap and place; a finished race goes on the Race board (with its place) */
class WaveRace64 : N64Game(listOf(0x800DAB24L to 4, 0x801CE620L to 4, 0x801CB338L to 4, 0x800D8170L to 4, 0x801CE618L to 4, 0x801C2938L to 8)) {
    private val courses = arrayOf("Dolphin Park", "Sunny Beach", "Sunset Bay", "Marine Fortress", "Drake Lake", "Port Blue", "Twilight City", "Glacier Coast", "Southern Island")
    private val diffs = arrayOf("Normal", "Hard", "Expert")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val gs = b32(snap, 0); val mode = b32(snap, 1)
        val course = courses.getOrNull(b32(snap, 3)) ?: return if (gs in 40..56) null else "In the menus" to null
        val m = when (mode) { 0 -> "Time Trials"; 1 -> "2P VS"; 4 -> "Championship"; 11 -> "Stunt Mode"; else -> null }
        val diff = diffs.getOrNull(b32(snap, 2))
        val ranked = mode == 4 || mode == 1
        val pos = b32(snap, 5, 4); val lap = b32(snap, 5, 0); val laps = b32(snap, 4)
        val mName = if (mode == 4 && diff != null) "$diff Championship" else m
        finish(Race(course, if (ranked && pos in 0..7) pos + 1 else null, null, mName), gs == 52 || gs == 50, gs in 40..45)
        return when (gs) {
            in 40..45 -> listOfNotNull(course, if (laps in 1..9 && lap in 0 until laps) "Lap ${lap + 1}/$laps" else null).joinToString(" · ") to
                listOfNotNull(if (ranked && pos in 0..7) "${place(pos)} place" else null, mName).joinToString(" · ")
            50, 52, 56 -> "$course · Finished" to listOfNotNull(if (ranked && pos in 0..7) "${place(pos)} place" else null, mName).joinToString(" · ")
            else -> "In the menus" to null
        }
    }
}

/** Dr. Mario 64, US (NN6E v0): the mode, level, viruses left and score */
class DrMario64 : N64Game(listOf(0x800EBCF0L to 4, 0x800EFCD0L to 4, 0x801236F0L to 4, 0x80088400L to 12, 0x80123700L to 0x28)) {
    private val players = arrayOf("1 player", "2 players", "4 players", "VS COM")
    private val rules = arrayOf("Classic", "Flash", "Marathon", "Score Attack")
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val main = b32(snap, 0); val sel = b32(snap, 1)
        if (main != 5 || sel in 4..6) return when (main) { 6 -> "In the menus" to null; 2, 4, 7 -> "Watching a story scene" to null; else -> "In the menus" to null }
        val story = b8(snap, 3, 8) != 0
        val who = if (story) "Story" else players.getOrNull(sel) ?: return null
        val rule = rules.getOrNull(b32(snap, 2))
        val score = b32(snap, 4, 0); val viruses = b8(snap, 4, 0x25); val level = b8(snap, 4, 0x26)
        stats(null, null, "Best score" to score)
        if (viruses > 99 || level > 99) return null
        return listOfNotNull(who, if (story) null else rule).joinToString(" · ") to "Level $level · ${n(viruses, "virus", "viruses")} left · Score $score"
    }
}

/** Pokémon Puzzle League, US (NPNE v0): the mode, score, speed and time */
class PuzzleLeague : N64Game(listOf(0x800BE348L to 4, 0x801AB8E0L to 4, 0x8018A84CL to 4, 0x801A6D78L to 0x18, 0x801A151CL to 4, 0x801A1550L to 4)) {
    private val modes = listOf(Triple(5, 7, "Endless"), Triple(8, 9, "1P VS"), Triple(10, 12, "Time Attack"), Triple(13, 17, "Line Clear"),
        Triple(18, 26, "Puzzle"), Triple(27, 36, "2-player"), Triple(37, 39, "4-player"), Triple(40, 41, "How to Play"), Triple(42, 45, "Practice"))
    override fun describe(snap: ByteArray): Pair<String?, String?>? {
        if (!ok(snap)) return null
        val main = b32(snap, 0); val status = b32(snap, 1); val type = b32(snap, 2)
        if (main == 0) return null
        val play = main == 900 || main == 903 || main == 833 || main == 877 || main == 904 || main in 910..918
        if (!play || (status and 0x80) != 0) return "In the menus" to null
        val mode = modes.firstOrNull { type in it.first..it.second }?.third ?: return null
        if (mode == "How to Play") return "How to Play" to null
        val threeD = b32(snap, 3, 4) == 2
        val h = b32(snap, 3, 0xC); val mi = b32(snap, 3, 0x10); val se = b32(snap, 3, 0x14)
        val score = b32(snap, 4); val speed = b32(snap, 5)
        stats(null, null, "Best score" to score)
        if (score < 0 || mi !in 0..59 || se !in 0..59) return null
        val time = if (h > 0) "%d:%02d:%02d".format(h, mi, se) else "%d:%02d".format(mi, se)
        return (mode + if (threeD) " (3D)" else "") to listOfNotNull("Score $score", if (speed in 1..99) "Speed $speed" else null, time).joinToString(" · ")
    }
}
