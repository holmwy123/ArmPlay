package com.armplay

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.LibretroDroid
import com.swordfish.libretrodroid.ShaderConfig
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.hypot

/**
 * A game played inside ArmPlay (its own process, so a core that crashes never takes ArmPlay with it).
 * Controllers work as they are (each is its own player, the party's phone-controllers too); with no controller
 * there are touch controls. Back, or Select + Start, opens the menu: save and load a state, reset, controls, quit.
 * Saves go in Game Data/<console>/Saves, states in Game Data/<console>/States, BIOS files in Game Data/<console>.
 */
class PlayActivity : ComponentActivity() {
    companion object {
        /** how ArmPlay's launcher refers to a game playing here (not a real app of its own) */
        const val PKG = "com.armplay.game"
        const val CLOSE = "com.armplay.CLOSE_GAME"
        const val READY = "com.armplay.GAME_READY"
        const val SPEED = "com.armplay.EMU_SPEED"
        /** party guests' controllers come in here straight from the party (on this phone only): no helper or virtual controller needed */
        const val INPUT_PORT = 47999
        fun aliveFile(ctx: Context) = File(ctx.filesDir, "game.alive")
        /** a game is open in here (it says so every few seconds) */
        fun alive(ctx: Context) = aliveFile(ctx).let { it.exists() && System.currentTimeMillis() - it.lastModified() < 20_000 }
        /** close the game playing here (from ArmPlay or its quick menu: it saves first) */
        fun close(ctx: Context) { ctx.sendBroadcast(Intent(CLOSE).setPackage(ctx.packageName)) }
        fun intent(ctx: Context, core: String, g: Game) = Intent(ctx, PlayActivity::class.java)
            .putExtra("core", core).putExtra("path", g.path).putExtra("sys", g.system).putExtra("name", g.name).putExtra("id", g.id)
    }

    private val ui = Handler(Looper.getMainLooper())
    private var retro: GLRetroView? = null
    private lateinit var root: FrameLayout
    private lateinit var msg: TextView
    private var touch: TouchPad? = null
    private var menu: LinearLayout? = null; private var menuSel = 0; private var menuItems = listOf<Pair<String, () -> Unit>>()
    private var paused = false
    private lateinit var core: Cores.Core
    private var path = ""; private var sys = ""; private var gameName = ""
    private val held = HashSet<Int>()

    private val sramFile get() = File(Cores.savesDir(sys), File(path).nameWithoutExtension + ".srm")
    /** where you left off (kept by itself every time you leave the game, put back the next time you open it) */
    private val resumeFile get() = File(Cores.statesDir(sys), File(path).nameWithoutExtension + ".resume")
    /** the game as it is right now, for next time: only while it's paused (leaving it), the file written in the background */
    private fun keepResume() {
        val v = retro ?: return
        if (!Prefs.p.getBoolean("autoResume", true) || stateBlocked) return
        val b = try { v.serializeState(false) } catch (_: Throwable) { return }
        if (b.isEmpty()) return
        val f = if (borrowed) stateFileOf(4) else resumeFile          // (the party copy keeps where you got to in it)
        Thread { writeResume(f, b) }.start()
    }
    /** a new "Where I left off": the one before it is kept beside it (.prev), so one bad save never loses your place */
    @Synchronized private fun writeResume(f: File, b: ByteArray): Boolean = try {
        val t = File(f.path + ".tmp"); t.writeBytes(b)
        if (f.exists()) { val p = File(f.path + ".prev"); p.delete(); f.renameTo(p); File(f.path + ".ver").let { if (it.exists()) it.copyTo(File(p.path + ".ver"), true) } }
        t.renameTo(f); stamp(f); true
    } catch (_: Exception) { false }
    // ---------- NetPlay: both phones run this game, only buttons travel (see NetPlay.kt) ----------
    private var net: NetPlay? = null
    private val netHostIp: String? by lazy { intent.getStringExtra("netHost") }          // set: we're a NetPlay guest of that phone
    private var netVer: String? = null
    private var netOpts: Map<String, String>? = null
    private var waitNoteAt = 0L
    /** the emulator's options: ArmPlay's defaults, then this phone's own choices (a NetPlay guest: the host's) */
    private fun gameOpts(): Map<String, String> = netOpts ?: (Cores.variables(core).associate { (it.key ?: "") to (it.value ?: "") } + gameFixes() + savedOpts()
        + EmuOpts.read(EmuOpts.gameFile(filesDir, core.name, ctlKey())))          // (then your own for this game: Advanced settings > Just this game)

    // ---------- an N64 game's own fixes, and its black border cropped ----------
    private val n64Code: String? by lazy { if (sys == "n64") try { GameWatch.n64Header(File(path))?.first } catch (_: Throwable) { null } else null }
    /** the emulator's settings some games need to draw right (on for everyone, for those games only) and, once measured, the black border
     *  the game draws round its own picture cropped off (on the screen and in the party's stream, which is a copy of the screen) */
    private fun gameFixes(): Map<String, String> {
        val c = n64Code ?: return emptyMap()
        val m = HashMap<String, String>()
        // Donkey Kong 64: the camera jumps about (even standing still) unless the depth buffer stays out of the game's memory
        // (GLideN64's own per-game list says the same: copyDepthToRDRAM off for it)
        // (and the emulator's built-in per-game list, which it applies last by default, turns it back on for DK64: so for this game the
        // settings here come last instead)
        if (c.length == 4 && c.substring(1, 3) == "DO") { m["mupen64plus-EnableCopyDepthToRDRAM"] = "Off"; m["mupen64plus-GLideN64IniBehaviour"] = "early" }
        // (Mario Party 3's red flicker over the spinning star: five settings tried, none fixed it, and N64 depth compare broke the picture
        // altogether. Needs the other graphics engine, ParaLLEl-RDP: on the backlog)
        if (borderTrim) borders(c)?.let { b ->
            // never stretched: ArmPlay shows only the part of the picture inside the border, at that part's own shape (a little wider
            // than 4:3 once a top and bottom border are gone), so it's simply bigger. The party's stream is a copy of the screen: the same
            bordersAspect = (320f - b[2] - b[3]) / (240f - b[0] - b[1])
            try {
                com.swordfish.libretrodroid.LibretroDroid.setCrop(b[2] / 320f, b[0] / 240f, b[3] / 320f, b[1] / 240f)
                com.swordfish.libretrodroid.LibretroDroid.setAspectOverride(bordersAspect)
            } catch (_: Throwable) { }
        }
        return m
    }
    private var bordersAspect = 0f
    private fun borderFile(c: String) = File(File(filesDir, "borders").also { it.mkdirs() }, "$c.txt")
    /** the black border measured for this game (top, bottom, left, right, in the N64's own pixels of 320x240), or null */
    private fun borders(c: String): IntArray? = try { borderFile(c).takeIf { it.exists() }?.readText()?.trim()?.split(" ")?.map { it.toInt() }?.toIntArray()?.takeIf { it.size == 4 && it.any { v -> v > 0 } } } catch (_: Exception) { null }
    // finding it, and following it. Every half second ArmPlay takes a 320x240 copy of the emulator's whole picture (straight from the
    // emulator, so the part already trimmed off is still seen). A look only counts when the game's picture fills the frame inside its
    // border (a logo on black, a dark scene or a loading screen says nothing about the border and is skipped). An edge row or column is
    // border only if it is pure black right across. Each side is measured on its own.
    //  - the first time: trimmed as soon as six looks agree (three seconds of play; a thick band takes 24, so a film-style band in an
    //    opening scene isn't taken for the border)
    //  - then it follows the game: some games (Mario Party 3) draw a different border on different screens. A thinner border (more
    //    picture) is followed within a second, so nothing stays cut off; a thicker one only once it has stayed for four seconds, and never a
    //    film-style band (top and bottom both much thicker at once: a cutscene). Each change is a quick, smooth zoom, not a jump
    //  - what's kept for next time is the thinnest border seen on each side, so a game never opens cut off
    private val borderLooks = ArrayList<IntArray>()
    private var bordersApplied: IntArray? = null; private var borderNoted = false
    private var borderCand: IntArray? = null; private var borderCandN = 0
    private var borderAnim: android.animation.ValueAnimator? = null
    /** Advanced settings > Trim black borders (on unless you turn it off; every N64 game) */
    private var borderTrim: Boolean
        get() = !File(filesDir, "borders/off").exists()
        set(v) { try { val f = File(File(filesDir, "borders").also { it.mkdirs() }, "off"); if (v) f.delete() else f.createNewFile() } catch (_: Exception) { } }
    /** Advanced settings > Adjust as the game changes screens (on unless you turn it off): off keeps the first trim for the whole game */
    private var borderFollow: Boolean
        get() = !File(filesDir, "borders/fixed").exists()
        set(v) { try { val f = File(File(filesDir, "borders").also { it.mkdirs() }, "fixed"); if (v) f.delete() else f.createNewFile() } catch (_: Exception) { } }
    private fun near(a: IntArray, b: IntArray, d: Int = 1) = (0 until 4).all { abs(a[it] - b[it]) <= d }
    /** the whole picture again (the trim taken off, now) */
    private fun clearBorders() {
        borderAnim?.cancel(); bordersApplied = null; bordersAspect = 0f
        setCropNow(floatArrayOf(0f, 0f, 0f, 0f), 0f)
    }
    private fun setCropNow(f: FloatArray, aspect: Float) {
        retro?.let { v -> try { v.queueEvent { try {
            com.swordfish.libretrodroid.LibretroDroid.setCrop(f[2], f[0], f[3], f[1]); com.swordfish.libretrodroid.LibretroDroid.setAspectOverride(aspect)
            com.swordfish.libretrodroid.LibretroDroid.refreshAspectRatio() } catch (_: Throwable) { } } } catch (_: Throwable) { } }
    }
    /** the trim, now: a quick smooth zoom from the one before (top, bottom, left, right, in 320x240 pixels). Not while the party's stream
     *  is running (its picture's shape is fixed when it starts) */
    private fun applyBorders(b: IntArray) {
        if (streamSurf != null) return
        val from = bordersApplied ?: IntArray(4)
        bordersApplied = b
        fun frac(x: IntArray) = floatArrayOf(x[0] / 240f, x[1] / 240f, x[2] / 320f, x[3] / 320f)
        val f0 = frac(from); val f1 = frac(b)
        borderAnim?.cancel()
        borderAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 250; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { an ->
                val t = an.animatedValue as Float
                val f = FloatArray(4) { f0[it] + (f1[it] - f0[it]) * t }
                val aspect = (4f / 3f) * (1f - f[2] - f[3]) / (1f - f[0] - f[1])
                setCropNow(f, if (f.all { it == 0f }) 0f else aspect)
                if (t >= 1f) bordersAspect = if (b.all { it == 0 }) 0f else aspect
            }
            start()
        }
    }
    private fun saveThinnest(c: String, b: IntArray) {
        val old = try { borderFile(c).takeIf { it.exists() }?.readText()?.trim()?.split(" ")?.map { it.toInt() }?.toIntArray()?.takeIf { it.size == 4 } } catch (_: Exception) { null }
        val keep = if (old == null) b else IntArray(4) { minOf(old[it], b[it]) }
        try { borderFile(c).writeText(keep.joinToString(" ")) } catch (_: Exception) { }
    }
    private val borderTick = object : Runnable { override fun run() {
        val c = n64Code ?: return
        if (!borderTrim) return
        if (bordersApplied == null && bordersAspect != 0f) bordersApplied = borders(c)          // (the one it opened with)
        val first = !borderFile(c).exists()
        if (first && !borderNoted) { borderNoted = true; note("Fitting the picture: looking for a black border to trim…") }
        if (paused || menu != null || retro == null) { ui.postDelayed(this, 500); return }
        val px = try { com.swordfish.libretrodroid.LibretroDroid.takeGrab() } catch (_: Throwable) { null }
        try { com.swordfish.libretrodroid.LibretroDroid.requestGrab(320, 240) } catch (_: Throwable) { }
        val look = px?.takeIf { it.size == 320 * 240 }?.let { measureBorder(it, 320, 240) }
        if (look != null) {
            val cur = bordersApplied
            if (cur == null) {
                borderLooks.add(look)
                val n = borderLooks.size
                val need = if (borderLooks.minOf { it[0] } > 12 || borderLooks.minOf { it[1] } > 12) 24 else 6
                val agree = n >= need && (0 until 4).all { i -> borderLooks.maxOf { it[i] } - borderLooks.minOf { it[i] } <= 4 }
                if (agree || n >= 40) {
                    val b = IntArray(4) { i -> borderLooks.minOf { it[i] } }
                    saveThinnest(c, b)
                    try { CrashLog.note(this@PlayActivity, "Black border: ${b.joinToString(" ")} (top bottom left right) for $c after $n looks${if (b.any { it > 0 }) ", trimmed" else ", none"}") } catch (_: Throwable) { }
                    applyBorders(b)
                    if (first) note(if (b.none { it > 0 }) "No black border to trim" else if (streamSurf != null) "Black border found: trimmed from the next time (not while the party’s watching)" else "Black border trimmed for this game")
                }
            } else if (!borderFollow || near(look, cur, 4)) { borderCand = null; borderCandN = 0 }          // (following off: the first trim stays)
            else {
                if (borderCand?.let { near(it, look, 4) } == true) borderCandN++ else { borderCand = look; borderCandN = 1 }
                val thinner = (0 until 4).any { look[it] < cur[it] - 4 }
                val film = look[0] - cur[0] > 24 && look[1] - cur[1] > 24
                val ready = if (thinner) borderCandN >= 2 else !film && borderCandN >= 8
                if (ready) {
                    val b = if (thinner && film) IntArray(4) { minOf(look[it], cur[it]) } else look
                    try { CrashLog.note(this@PlayActivity, "Black border changed: ${b.joinToString(" ")} for $c") } catch (_: Throwable) { }
                    applyBorders(b); saveThinnest(c, b); borderCand = null; borderCandN = 0
                }
            }
        }
        ui.postDelayed(this, 500)
    } }
    /** one look: how many rows / columns at each edge are pure black right across. Null when the picture doesn't fill the frame inside
     *  them (most rows and columns in between must have something in them): that look can't tell a border from a dark picture */
    private fun measureBorder(px: IntArray, w: Int, h: Int): IntArray? {
        fun black(p: Int) = ((p shr 16) and 0xFF) <= 12 && ((p shr 8) and 0xFF) <= 12 && (p and 0xFF) <= 12
        val rowLit = BooleanArray(h) { y -> (0 until w).any { !black(px[y * w + it]) } }
        val colLit = BooleanArray(w) { x -> (0 until h).any { !black(px[it * w + x]) } }
        var t = 0; while (t < h && !rowLit[t]) t++
        if (t >= h / 2) return null
        var b = 0; while (b < h && !rowLit[h - 1 - b]) b++
        var l = 0; while (l < w && !colLit[l]) l++
        var r = 0; while (r < w && !colLit[w - 1 - r]) r++
        // the picture in between must fill it: almost every row and column inside the border lit somewhere
        val rowsIn = (t until h - b).count { rowLit[it] }; val colsIn = (l until w - r).count { colLit[it] }
        if (rowsIn < (h - t - b) * 0.97f || colsIn < (w - l - r) * 0.97f) return null
        // (never more than a sixth of the picture on any side: a border is a thin frame, not half the screen)
        return intArrayOf(minOf(t, h / 6), minOf(b, h / 6), minOf(l, w / 6), minOf(r, w / 6))
    }
    private fun netBusy(): Boolean { if (net?.connected != true) return false; note("Not while you\u2019re linked up"); return true }
    private fun netMenu(): List<Pair<String, () -> Unit>> = when {
        net != null -> listOf("Unlink" to { net?.let { n -> net = null; Thread { n.close(true) }.start() }; closeMenu(); note(if (netHostIp != null) "Unlinked" else "Unlinked: playing on your own") ; if (netHostIp != null) ui.postDelayed({ quit() }, 1500); Unit })
        partyOut != null && streamSurf != null && netHostIp == null && sys !in setOf("ds", "3ds", "psp") -> listOf("Link up" to { closeMenu(); netHost(); Unit })
        else -> emptyList()
    }
    private val netCalls = object : NetPlay.Callbacks {
        override fun netConfig(coreVer: String, opts: List<Pair<String, String>>) { ui.post { netVer = coreVer; netOpts = opts.toMap(); begin() } }
        override fun netCaptureState(): Pair<ByteArray, ByteArray?>? = onUi {
            pauseEmu(); try { LibretroDroid.netplayStop() } catch (_: Throwable) { }
            val v = retro ?: return@onUi null
            try { v.serializeState(false) to v.serializeSRAM(false) } catch (_: Throwable) { null }
        }
        override fun netLoadState(state: ByteArray, sram: ByteArray?): Boolean {
            // (some emulators, the N64's above all, only take a spot once they've run a little: tried while running first, then for
            // real once paused, so both phones start from exactly the same moment)
            val v = retro ?: return false
            try { LibretroDroid.netplayStop() } catch (_: Throwable) { }
            for (i in 0 until 16) {
                onUi { if (paused) resumeEmu(); true }
                val took = try { v.unserializeState(state, true) } catch (_: Throwable) { false }
                if (took) break
                Thread.sleep(250)
            }
            return onUi {
                pauseEmu()
                if (sram != null) try { v.unserializeSRAM(sram, false) } catch (_: Throwable) { }
                try { v.unserializeState(state, false) } catch (_: Throwable) { false }
            } == true
        }
        override fun netGo() { ui.post {
            try { LibretroDroid.netplayStart(if (netHostIp != null) 1 else 0, 2, NetPlay.DELAY) } catch (_: Throwable) { }
            if (menu == null) resumeEmu()
            note(if (netHostIp != null) "Linked: you\u2019re Player 2" else "Linked: your friend is Player 2")
        } }
        override fun netEnded(why: String) { ui.post {
            net = null; try { LibretroDroid.netplayStop() } catch (_: Throwable) { }
            note(why)
            if (netHostIp != null) ui.postDelayed({ quit() }, 2500)          // a guest was playing the host's game: back to watching
            else if (menu == null) resumeEmu()
        } }
        override fun netSay(s: String) { ui.post { note(s); if (retro == null) msg.text = s } }
        override fun netNeedCore(coreVer: String): String? = if (Cores.have(this@PlayActivity, core, coreVer)) null else core.file
        override fun netSaveCore(coreVer: String, bytes: ByteArray): Boolean = try {
            val f = Cores.file(this@PlayActivity, core, coreVer); val t = File(f.path + ".part")
            t.writeBytes(bytes); t.renameTo(f) && Cores.have(this@PlayActivity, core, coreVer)
        } catch (_: Exception) { false }
        override fun netRomTarget(): File? = if (intent.getBooleanExtra("netGetRom", false) && !File(path).exists()) { romReceived = true; File(path) } else null
        override fun netRomFile(): File? = File(path).takeIf { RomId.shareable(this@PlayActivity, path) && it.isFile && it.length() <= NetPlay.SHARE_MAX }          // only Free to share games, ever (up to 1 GB)
        override fun netCoreBytes(): ByteArray? = try { Cores.file(this@PlayActivity, core, coreVer).readBytes() } catch (_: Exception) { null }
    }
    /** run on the main thread and wait for the answer (from the network threads) */
    private fun <T> onUi(f: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return f()
        var r: T? = null; val l = java.util.concurrent.CountDownLatch(1)
        ui.post { try { r = f() } finally { l.countDown() } }
        l.await(8, java.util.concurrent.TimeUnit.SECONDS); return r
    }
    /** host: invite the party's phones; whoever has the same game joins */
    private fun netHost() {
        val o = partyOut ?: return
        note("Asking your friends to Link up (they need the same game)\u2026")
        val n = NetPlay(applicationContext, true, netCalls); net = n
        n.listen(coreVer, gameOpts().toList())
        Thread {
            val (size, crc) = NetPlay.fingerprint(File(path))
            val b = Bundle().apply { putString("sys", sys); putString("core", core.name); putString("name", gameName); putLong("size", size); putLong("crc", crc)
                putString("file", File(path).name); putBoolean("share", RomId.shareable(this@PlayActivity, path) && size <= NetPlay.SHARE_MAX) }
            try { o.send(android.os.Message.obtain(null, CouchService.G_NETPLAY).apply { data = b; replyTo = partyIn }) } catch (_: Exception) { }
        }.start()
    }
    /** guest: dial the host */
    private fun netJoin() {
        val ip = netHostIp ?: return
        msg.text = "Joining the host\u2019s game\u2026"
        stateBlocked = true          // the host's game: nothing of ours is written over
        val h = intent.getLongExtra("netWifi", 0L)
        val wifi = if (h != 0L) try { android.net.Network.fromNetworkHandle(h) } catch (_: Exception) { null } else null
        val n = NetPlay(applicationContext, false, netCalls, wifi); net = n
        n.join(ip, (PalPass.name.ifEmpty { android.os.Build.MODEL }))
    }

    // ---------- emulator updates and save states ----------
    // Every save state remembers which version of the emulator made it (a little ".ver" file beside it). If an update means one won't open,
    // ArmPlay says so and offers to play this game on the older version. Nothing is ever deleted, and until you choose, "Where I left off"
    // isn't written over (so the spot from before the update is still there whichever you pick)
    private var coreVer = ""
    private val pinKey get() = core.name + "_" + File(path).nameWithoutExtension.hashCode().toUInt().toString(16)
    @Volatile private var stateBlocked = false
    private fun stamp(f: File) { try { File(f.path + ".ver").writeText(coreVer) } catch (_: Exception) { } }
    /** the version that made this state, if it isn't the one playing now (and so is the likely reason it won't open) */
    private fun olderMaker(f: File): String? {
        val made = try { File(f.path + ".ver").readText().trim().ifEmpty { null } } catch (_: Exception) { null }
        val v = made ?: Cores.previous(this)          // (made before versions were written down: the one before the last update)
        return v?.takeIf { it != coreVer }
    }
    private fun olderStateDialog(older: String, what: String) {
        if (!paused) pauseEmu()
        android.app.AlertDialog.Builder(this).setTitle("Saved with an older emulator")
            .setMessage("ArmPlay\u2019s ${core.label} emulator was updated, and the new version can\u2019t open $what.\n\nNothing has been deleted: your save states and in-game saves are all still here. Play this game on the older version to carry on exactly where you were.")
            .setPositiveButton("Use the older version") { _, _ -> Cores.pin(this, pinKey, older); restartGame("Opening on the older version\u2026") }
            .setNegativeButton("Keep the new version") { _, _ -> confirmNewVersion(older) }
            .setCancelable(false).show()
    }
    /** a second check: the old "Where I left off" gets written over once you play on, so this only goes ahead after a moment */
    private fun confirmNewVersion(older: String) {
        val d = android.app.AlertDialog.Builder(this).setTitle("Keep the new version?")
            .setMessage("Your \u201CWhere I left off\u201D from before the update will be replaced the next time this game saves your spot, and save state slots made before the update won\u2019t open on the new version. In-game saves are kept.\n\nYou can switch to the older version later in the game menu > Advanced settings.")
            .setNegativeButton("Go back") { _, _ -> olderStateDialog(older, "this save state") }
            .setPositiveButton("Use the new version") { _, _ -> stateBlocked = false; if (menu == null) resumeEmu() }
            .setCancelable(false).show()
        val b = d.getButton(android.app.AlertDialog.BUTTON_POSITIVE); b.isEnabled = false
        ui.postDelayed({ b.isEnabled = true }, 1500)
    }
    /** close and open this game again (on whichever version it's now set to). The spot isn't saved on the way out: it's the one from before */
    private fun restartGame(say: String) {
        stateBlocked = true; note(say)
        val again = Intent(intent).setClass(applicationContext, PlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        quit()
        applicationContext.let { c -> Handler(Looper.getMainLooper()).postDelayed({ c.startActivity(again) }, 900) }
    }
    // save states: three slots per game. "cur" is the slot you're playing from (the last one you loaded or saved to; remembered per game, white in the menu);
    // "slot" is the one you're looking at in the menu, which the Save / Load buttons act on
    /** the save slots: 1 to 3, and a 4th, "From a party", once you've kept a copy of a friend's save from a Link session */
    private fun slotNums() = if (stateFileOf(4).exists()) (1..4).toList() else (1..3).toList()
    private fun slotName(n: Int) = if (n == 4) "From a party" else "Slot $n"
    /** playing the party copy: its in-game saves stay with that copy (your own saves are never written over by a friend's game) */
    @Volatile private var borrowed = false
    private fun stateFileOf(n: Int) = File(Cores.statesDir(sys), File(path).nameWithoutExtension + (if (n == 1) ".state" else ".state$n"))
    private val slotFile get() = File(Cores.statesDir(sys), File(path).nameWithoutExtension + ".slot")
    private var curSet = -1
    /** 0 = none yet (no saves, or the one you were on was deleted) */
    private var cur: Int
        get() { if (curSet < 0) curSet = try { slotFile.readText().trim().toInt().coerceIn(0, 3) } catch (_: Exception) { 0 }
                return if (curSet in 1..3 && stateFileOf(curSet).exists()) curSet else 0 }
        set(v) { curSet = v; try { slotFile.writeText(v.toString()) } catch (_: Exception) { } }
    private var slot = 1
    /** "Slot 2: saved 5 min ago" / "Slot 3: empty" */
    private fun slotInfo(n: Int): String {
        val f = stateFileOf(n); if (!f.exists()) return "Empty"
        val m = (System.currentTimeMillis() - f.lastModified()) / 60_000
        fun x(k: Long, w: String) = "$k $w${if (k == 1L) "" else "s"} Ago"
        return when { m < 1 -> "Just Now"; m < 60 -> x(m, "Minute"); m < 60 * 24 -> x(m / 60, "Hour"); else -> x(m / 1440, "Day") }
    }

    private val closer = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { quit() } }
    private val heartbeat = object : Runnable { override fun run() { try { aliveFile(this@PlayActivity).also { if (!it.exists()) it.createNewFile() }.setLastModified(System.currentTimeMillis()) } catch (_: Exception) { }; ui.postDelayed(this, 5000) } }
    /** every 30 seconds while you play: the game's own save AND your exact spot (so even if the phone closes it, it crashes or the battery dies,
     *  you lose half a minute at most). Big consoles (N64, PSP, 3DS: states of several MB) keep their spot once a minute */
    private var spotAt = 0L
    // emulation speed, the way emulators count it: the console's own frames run each second against the rate the console really ran at.
    // The screen doesn't redraw once per console frame (on a 90 / 120 Hz phone the emulator often runs 2 console frames in one redraw), so
    // counting redraws read low (50 "FPS", 83 %). Instead this follows the emulator's own clock: each redraw runs as many console frames as
    // time says are due, at most 2 (past that, frames really are dropped and the speed goes down)
    private var coreFrames = 0f; private var speedAt = 0L; private var vClock = 0L
    private val pal by lazy { sys in setOf("nes", "snes", "genesis", "sms", "pce", "atari7800") && Regex("""\((Europe|E|PAL|Germany|France|Spain|Italy|Australia)[),]""", RegexOption.IGNORE_CASE).containsMatchIn(File(path).name) }
    private val targetFps get() = if (pal) 50f else when (sys) { "gb", "gbc", "gba" -> 59.73f; "ds" -> 59.83f; "psx", "psp" -> 59.94f; "nes", "snes" -> 60.1f; else -> 60f }
    private val vsynced by lazy { abs((windowManager.defaultDisplay?.refreshRate ?: 60f) - targetFps) < 5f }          // screen at the console's rate: one frame per redraw
    @Volatile private var frameAt = 0L
    // two screens: what the picture is doing, for the Party log (the longest wait between two pictures, and when it happened)
    private var gapMax = 0L; private var dualLogs = 0; private var dualLogAt = 0L
    private fun onRedraw() {
        val was = frameAt
        frameAt = android.os.SystemClock.uptimeMillis()
        if (dual && was != 0L) gapMax = maxOf(gapMax, frameAt - was)
        if (vsynced) { coreFrames += 1f; return }
        val t = System.nanoTime(); val step = (1_000_000_000.0 / targetFps).toLong()
        if (vClock == 0L) { vClock = t; coreFrames += 1f; return }
        val due = maxOf((t - vClock) / step, 1L)
        vClock += step * due; coreFrames += minOf(due, 2L).toFloat()
    }
    private val speedTick = object : Runnable { override fun run() {
        val now = android.os.SystemClock.uptimeMillis()
        // (only while the game is on screen: paused in the background it said "0 FPS, Speed 0%" over ArmPlay's own screens)
        if (speedAt != 0L && !paused && menu == null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            val fps = minOf(coreFrames * 1000f / maxOf(1L, now - speedAt), targetFps)
            // and how long the emulator itself takes per frame against the frame's budget (about 16.7 ms): over budget = the emulator is
            // too slow for the phone as it's set up; well under budget but slow anyway = something around it holds it up
            val st = retro?.takeStepTimes(); lastStep = st
            speedLabel?.text = "${fps.roundToInt()} fps \u00B7 ${(fps / targetFps * 100f).coerceAtMost(100f).roundToInt()}%" +
                (if (st != null) " \u00B7 emu ${st.first.roundToInt()} ms (max ${st.second.roundToInt()}) of ${(1000f / targetFps).roundToInt()}" else "")
            sendBroadcast(Intent(SPEED).setPackage(packageName).putExtra("speed", (fps / targetFps * 100f).coerceAtMost(100f)).putExtra("fps", fps)
                .putExtra("emuMs", lastStep?.first ?: -1f).putExtra("emuMax", lastStep?.second ?: -1f).putExtra("budget", 1000f / targetFps))
        }
        if (paused || menu != null) vClock = 0L          // (after a pause the clock starts fresh, so the pause isn't counted as dropped frames)
        if (dual && speedAt != 0L && dualLogs < 80 && !paused && menu == null) {
            val fps = coreFrames * 1000f / maxOf(1L, now - speedAt); val st = retro?.takeStepTimes() ?: lastStep
            if (gapMax > 120 || now - dualLogAt > 10_000) {          // every hitch, and a steady line every 10 s
                dualLogAt = now; dualLogs++
                val d = pres?.display; val m = d?.mode
                try { CrashLog.note(this@PlayActivity, "2scr " + (try { LibretroDroid.takeSplit()?.let { "game ${it[1]} draw ${it[2]} lock ${it[0]}" } } catch (_: Throwable) { null } ?: "?") +
                    " ms, wait ${gapMax} ms, ${fps.roundToInt()} fps" + (if (st != null) ", emu ${st.first.roundToInt()}/${st.second.roundToInt()} ms" else "") +
                    ", autosave ${((now - autosaveAt) / 1000).coerceAtMost(99)} s ago, ${d?.refreshRate?.roundToInt()} Hz") } catch (_: Throwable) { }
            }
            gapMax = 0L
        }
        coreFrames = 0f; speedAt = now
        stuckCheck(now)
        sendStreamStats()
        net?.let { n -> if (n.playing && !paused && menu == null && n.stalledFor > 700 && now - waitNoteAt > 3000) { waitNoteAt = now; note("Waiting for your friend\u2026") } }
        ui.postDelayed(this, 1000)
    } }
    // the game should be running but no new picture has come for 2 seconds: it's stuck. Write down what was going on (Settings > Party >
    // Party log), stop sending the picture to the party for a moment (in case that's what's holding it up), and start the emulator again
    private var stuckTries = 0
    private fun stuckCheck(now: Long) {
        val v = retro ?: return
        val running = !paused && menu == null && adv == null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && frameAt != 0L
        if (!running || now - frameAt < 2000) { if (running) stuckTries = 0; return }
        if (stuckTries >= 3) return
        stuckTries++
        CrashLog.note(this, "Game: ${File(path).name} stuck for ${(now - frameAt) / 1000}s (try $stuckTries; party picture ${if (streamSurf != null) "on" else "off"}, guests ${guestPorts.size}, focus ${hasWindowFocus()})")
        streamSurf = null; ui.postDelayed({ askForStream() }, 4000)
        try { LibretroDroid.resume() } catch (_: Throwable) { }
        try { v.onResume() } catch (_: Throwable) { }
    }
    @Volatile private var autosaveAt = 0L
    private val autosave = object : Runnable { override fun run() {
        // (only while the game is on screen: in the background the emulator's thread is stopped, and waiting on it would hold everything up)
        if (!paused && retro != null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) Thread {
            autosaveAt = android.os.SystemClock.uptimeMillis()
            saveSram(true)
            val now = System.currentTimeMillis()
            // (two screens: not while you play. Saving the spot holds the emulator for a moment, and with the picture on a monitor that was
            // a freeze of up to a second or two. Your spot is still kept when you leave the game, and when the monitor is plugged in or out)
            if (Prefs.p.getBoolean("autoResume", true) && !stateBlocked && !dual && !borrowed && now - spotAt >= (if (sys in setOf("n64", "psp", "3ds", "psx")) 60_000L else 28_000L)) {
                val t0 = android.os.SystemClock.uptimeMillis()
                val b = try { retro?.serializeState(true) } catch (_: Throwable) { null }          // (taken between two frames, on the game's own thread)
                val took = android.os.SystemClock.uptimeMillis() - t0
                if (took > 300) CrashLog.note(this@PlayActivity, "Game: ${took} ms held by saving where you left off (${(b?.size ?: 0) / 1_000_000} MB)")
                if (b != null && b.isNotEmpty() && writeResume(resumeFile, b)) spotAt = now
            }
        }.start()
        ui.postDelayed(this, 30_000)
    } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Prefs.init(this)
        CrashLog.install(this)
        path = intent.getStringExtra("path") ?: run { finish(); return }
        sys = intent.getStringExtra("sys") ?: ""; gameName = intent.getStringExtra("name") ?: File(path).nameWithoutExtension
        core = coreByName(intent.getStringExtra("core") ?: "") ?: run { finish(); return }
        root = FrameLayout(this); root.setBackgroundColor(Color.BLACK)
        msg = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER; setPadding(60, 60, 60, 60) }
        root.addView(msg, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        immersive()
        loadingUp = intent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0
        overrideActivityTransitionCompat()
        registerReceiver(closer, IntentFilter(CLOSE), Context.RECEIVER_NOT_EXPORTED)
        ui.post(heartbeat)
        listenGuests()
        // a controller connected mid-game (Bluetooth): the touch controls go away by themselves (the menu still brings them back)
        try { getSystemService(InputManager::class.java).registerInputDeviceListener(padWatch, ui) } catch (_: Exception) { }
        try { getSystemService(android.hardware.display.DisplayManager::class.java).registerDisplayListener(screenWatch, ui) } catch (_: Exception) { }
        // a party (now or started later): send it the game's own picture. (Flag 0: this never starts a party, it just waits for one)
        try { bindService(Intent(this, CouchService::class.java), party, 0) } catch (_: Exception) { }
        // the first game ArmPlay plays itself: say where its saves go before anything is written
        val warned = File(filesDir, ".dataWarned")
        if (!warned.exists()) {
            val data = File(Prefs.dataDir)
            val busy = data.isDirectory && (data.listFiles()?.isNotEmpty() == true)
            android.app.AlertDialog.Builder(this)
                .setTitle("Where your saves go")
                .setMessage("ArmPlay keeps its saves, save states and BIOS files in ${data.path.substringAfterLast("/0/")}, one folder per console (named like your ROMs folders), never in your ROMs folder.\n\n" +
                    (if (busy) "That folder already has things in it. If a console folder there has the same name, ArmPlay adds its own Saves and States folders inside it. It never deletes, moves or renames anything, but if another emulator keeps a save with the same name in that same Saves folder, ArmPlay will use and update it.\n\n" else "") +
                    "You can pick a different folder in Settings \u2192 Games \u2192 Game data folder.")
                .setPositiveButton("Play") { _, _ -> try { warned.createNewFile() } catch (_: Exception) { }; begin() }
                .setNegativeButton("Not now") { _, _ -> finish() }
                .setCancelable(false).show()
        } else begin()
    }
    private fun begin() {
        if (netHostIp != null && net == null) { netJoin(); return }          // NetPlay guest: the host's settings come first
        coreVer = netVer ?: Cores.pinned(this, pinKey) ?: Cores.version(this)
        if (Cores.have(this, core, coreVer) && (core !== Cores.PPSSPP || File(Cores.pspSystem(this), "PPSSPP/.done1.15").exists())) atSixty { start() }
        else {
            if (loadingUp) { loadingUp = false; sendBroadcast(Intent(READY).setPackage(packageName)) }          // the download's progress shows instead
            msg.text = "Getting ${Systems.byId(sys)?.name ?: "the"} emulator (${core.label}, about ${(core.kb + 512) / 1024} MB)…\nOnly the first time"
            Thread {
                val ok = Cores.ensure(this, core, coreVer) { p -> ui.post { msg.text = "Getting ${Systems.byId(sys)?.name ?: "the"} emulator… ${(p * 100).toInt()}%\nOnly the first time" } }
                ui.post { if (isFinishing) return@post; if (ok) atSixty { start() } else msg.text = "Couldn’t download the emulator. Check your connection and try again" }
            }.start()
        }
    }

    /** another game asked for while one is open here: this one is saved and closed, then the new one starts */
    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        val p = i.getStringExtra("path")
        if (p == null || p == path) { sendBroadcast(Intent(READY).setPackage(packageName)); return }          // back to the game that's open: the loading screen goes at once
        quit()
        val again = Intent(i).setClass(applicationContext, PlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        applicationContext.let { c -> Handler(Looper.getMainLooper()).postDelayed({ c.startActivity(again) }, 900) }
    }
    private var loadingUp = false
    @Suppress("DEPRECATION")
    private fun overrideActivityTransitionCompat() {
        try { if (android.os.Build.VERSION.SDK_INT >= 34) overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0) else overridePendingTransition(0, 0) } catch (_: Throwable) { }
    }
    private fun coreByName(n: String) = listOf(Cores.FCEUMM, Cores.SNES9X, Cores.GAMBATTE, Cores.MGBA, Cores.MUPEN, Cores.MELONDS, Cores.PCSX, Cores.PPSSPP,
        Cores.GENESIS, Cores.STELLA, Cores.PROSYSTEM, Cores.HANDY, Cores.PCE, Cores.NGP, Cores.WSWAN, Cores.FBNEO, Cores.CITRA, Cores.AZAHAR, Cores.MELONDSDS).firstOrNull { it.name == n }

    // the screen at 60 Hz while a game plays (the games all run at about 60): on a 90 / 120 Hz screen the emulator can't line its frames up
    // with the screen's, so some redraws carried two of the game's frames and some none, a slight judder (and the party's picture, copied
    // from the screen, juddered more). At 60 every redraw is exactly one frame of the game. The emulator reads the rate when it starts, so
    // this waits (a moment at most) for the screen to switch first
    private fun atSixty(go: () -> Unit) {
        val d = display ?: return go()
        val cur = d.mode
        val m = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight && it.refreshRate in 55f..65f }.minByOrNull { abs(it.refreshRate - 60f) }
        if (m == null || abs(d.refreshRate - m.refreshRate) < 1f) return go()
        window.attributes = window.attributes.apply { preferredDisplayModeId = m.modeId }
        var tries = 0
        val wait = object : Runnable { override fun run() {
            if (abs((display?.refreshRate ?: 60f) - m.refreshRate) < 1f || tries++ >= 6) go() else ui.postDelayed(this, 100)
        } }
        ui.postDelayed(wait, 100)
    }
    private var startWaits = 0; private var presError: String? = null
    private fun start() {
        // two screens: the top screen's window on the monitor hangs off this game's own window, so wait until that exists (starting
        // straight from onCreate, before it did, the monitor's window was refused and the game ran with no picture anywhere)
        if ((sys == "ds" || sys == "3ds") && Prefs.p.getBoolean("dualScreen", true) && tvDisplay() != null && window.decorView.windowToken == null && startWaits++ < 60) {
            ui.postDelayed({ if (!isFinishing && retro == null) start() }, 50); return
        }
        readComfy()
        msg.text = ""
        val tv = if (sys == "ds" || sys == "3ds") tvDisplay() else null
        dual = tv != null && Prefs.p.getBoolean("dualScreen", true)
        val data = GLRetroViewData(this).apply {
            coreFilePath = Cores.file(this@PlayActivity, core, coreVer).absolutePath
            gameFilePath = path
            systemDirectory = (if (core === Cores.PPSSPP) Cores.pspSystem(this@PlayActivity) else Cores.systemDir(sys)).absolutePath
            savesDirectory = Cores.savesDir(sys).absolutePath
            variables = ((try { com.swordfish.libretrodroid.LibretroDroid.setAspectOverride(0f); com.swordfish.libretrodroid.LibretroDroid.setCrop(0f, 0f, 0f, 0f) } catch (_: Throwable) { }).let { gameOpts() } + resVars() + (if (dual) layoutVars(false) else layoutVars(dsLayout == "side"))).map { com.swordfish.libretrodroid.Variable(it.key, it.value) }.toTypedArray()          // ArmPlay's defaults, then yours (NetPlay guest: the host's)
            saveRAMState = if (netHostIp != null) null else sramFile.takeIf { it.exists() }?.readBytes()          // (NetPlay guest: the host's comes with its game)
            shader = if (sys in setOf("n64", "psx", "psp", "3ds", "ds")) ShaderConfig.Default else ShaderConfig.Sharp          // crisp pixels for 2D consoles
            preferLowLatencyAudio = true
            rumbleEventsEnabled = false
        }
        if (dual) pres = android.app.Presentation(this, tv!!)
        try { LibretroDroid.setUsername((Prefs.p.getString("ppName", "") ?: "").ifEmpty { "Player" }.take(10)) } catch (_: Throwable) { }          // (the DS shows it in games: your PalPass name)
        // DS with a monitor: the emulator draws on the PHONE (hidden under the bottom screen) and the monitor shows a copy of the top
        // screen, drawn by Android like any picture. The monitor sometimes takes a second to accept a new picture; drawn there by the
        // emulator itself, that held the whole game (freezes up to 1.2 s: "draw 1225" in the log). Now a slow monitor only skips a frame
        monitorCopy = dual && sys == "ds"
        val v = GLRetroView(if (monitorCopy) this else (pres?.context ?: this), data)
        if (dual) v.noVsync = true          // (two screens: never wait on a screen that's slow to take a picture; see GLRetroView.noVsync)
        v.frameBudgetNs = (1_000_000_000.0 / targetFps).toLong()
        // a game ArmPlay can read (Part 3): its memory is watched, and what's happening goes to Discord
        Thread {
            val w = GameWatch.forGame(sys, path)
            try { CrashLog.note(this, "Game details: ${w?.javaClass?.simpleName ?: "none"}, ${GameWatch.lastCheck}, $sys ${java.io.File(path).name}") } catch (_: Throwable) { }
            if (sys == "ds") Thread {          // (the name the DS shows: did the emulator take ArmPlay's?)
                Thread.sleep(10_000)
                try { CrashLog.note(this, "DS name: ${if (LibretroDroid.usernameAsked()) "given" else "never asked for"} (${(Prefs.p.getString("ppName", "") ?: "").ifEmpty { "Player" }.take(10)})") } catch (_: Throwable) { }
            }.start()
            if (w == null) return@Thread
            ui.post { watch = w; watchRegions(w); ui.postDelayed(watchTick, 3000)
                statRec = GameStats.Recorder(this, sys + ":" + gameName.lowercase().filter { it.isLetterOrDigit() }, gameName, progress = netHostIp == null) { m -> note(m) } }          // (a Link guest: time and lives lost count, progress is the host's)
        }.start()
        retro = v
        lifecycle.addObserver(v)
        // (what this emulator's settings are, kept for Settings > Emulators, which has no game open to ask)
        ui.postDelayed({ try { retro?.getVariables()?.let { vs -> Thread { EmuOpts.saveCatalog(filesDir, core.name, vs.map { (it.key ?: "") to (it.description ?: "") }) }.start() } } catch (_: Throwable) { } }, 8000)
        if (sys == "n64" && netHostIp == null && borderTrim) ui.postDelayed(borderTick, 1000)          // (an N64 game's black border: found, then followed as the game changes screens)          // (an N64 game's black border, the first time: measured from the start and cropped within seconds)
        if (dual) startDual(v, tv!!)
        else if (sys == "ds" || sys == "3ds") startFocus(v)
        else {
            root.addView(v, 0, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            v.isFocusable = true; v.isFocusableInTouchMode = true; v.requestFocus()
        }
        refreshTouch()
        // (after this, touch controls only change from the menu's Touch controls option: never by themselves)
        ui.postDelayed(autosave, 30_000)
        lifecycleScope.launch { try { v.getGLRetroEvents().filterIsInstance<GLRetroView.GLRetroEvents.FrameRendered>().collect { onRedraw() } } catch (_: Throwable) { } }
        // the emulator couldn't start the game: say so (with the emulator's own reason) instead of a silent black screen
        lifecycleScope.launch { try { v.getGLRetroErrors().collect { e -> if (e != GLRetroView.ERROR_SERIALIZATION && e != GLRetroView.ERROR_CHEAT) emuFailed(e) } } catch (_: Throwable) { } }
        ui.postDelayed({ if (frameAt == 0L && !isFinishing) emuFailed(null) }, 30_000)
        ui.postDelayed(speedTick, 1000)
        addMenuButton()
        // (the speed is in the performance overlay now: Quick menu > Performance display)
        // once the first picture is drawn: put the game back where you left off, then hold it (paused) while ArmPlay's loading screen fades
        // away, so not one frame of play happens behind it
        lifecycleScope.launch {
            var back = false; var older: String? = null
            if (netHostIp != null) {          // NetPlay guest: no spot of our own; the host's game is on its way
                try { v.getGLRetroEvents().filterIsInstance<GLRetroView.GLRetroEvents.FrameRendered>().first() } catch (_: Throwable) { }
                sendBroadcast(Intent(READY).setPackage(packageName))
                note("Getting the host\u2019s game\u2026")
                net?.ready()
                return@launch
            }
            try {
                v.getGLRetroEvents().filterIsInstance<GLRetroView.GLRetroEvents.FrameRendered>().first()
                val rf = resumeFile
                if (rf.exists() && Prefs.p.getBoolean("autoResume", true)) {
                    val b = withContext(Dispatchers.IO) { rf.readBytes() }
                    // some emulators (the N64's above all) aren't ready to take a saved spot on their very first frame and just say no:
                    // so it's tried again for up to about 4 seconds (behind the loading screen) before it counts as not opening
                    for (attempt in 0 until 16) {
                        back = withContext(Dispatchers.IO) { v.unserializeState(b) }
                        if (back) break
                        kotlinx.coroutines.delay(250)
                    }
                    if (!back) {          // the one before it, if there is one
                        val prev = File(rf.path + ".prev")
                        if (prev.exists()) { val pb = withContext(Dispatchers.IO) { prev.readBytes() }; back = withContext(Dispatchers.IO) { v.unserializeState(pb) } }
                    }
                    if (!back) {
                        older = olderMaker(rf)
                        if (older != null) stateBlocked = true          // (from here on, the old spot isn't written over)
                        else {
                            // it won't open for some other reason: it's put aside, never written over, so nothing is lost
                            val kept = File(rf.path + ".kept-" + System.currentTimeMillis())
                            withContext(Dispatchers.IO) { rf.renameTo(kept); File(rf.path + ".ver").let { if (it.exists()) it.renameTo(File(kept.path + ".ver")) } }
                            note("Couldn\u2019t open where you left off. It\u2019s been kept safe in Game Data")
                            CrashLog.note(this@PlayActivity, "Game: where-I-left-off for ${File(path).name} wouldn't open; kept as ${kept.name}")
                        }
                    }
                }
            } catch (_: Throwable) { }
            val covered = loadingUp
            if (older != null) {          // the spot from before an update won't open: hold the game and ask
                pauseEmu(); sendBroadcast(Intent(READY).setPackage(packageName))
                olderStateDialog(older ?: "", "where you left off")
                return@launch
            }
            if (covered && menu == null) pauseEmu()
            sendBroadcast(Intent(READY).setPackage(packageName))
            if (covered) ui.postDelayed({ if (menu == null) resumeEmu(); if (back) note("Picked up where you left off") }, 330)
            else if (back) note("Picked up where you left off")
        }
    }

    // a monitor plugged in (or pulled out) while a DS / 3DS game is running: the game reopens itself the right way round (top screen on
    // the monitor, or back to the phone alone), right where you were. A game's picture can't move between screens while it runs
    private val screenWatch = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) { ui.removeCallbacks(screenCheck); ui.postDelayed(screenCheck, 900) }
        override fun onDisplayRemoved(id: Int) { ui.removeCallbacks(screenCheck); ui.postDelayed(screenCheck, 300) }
        override fun onDisplayChanged(id: Int) { ui.removeCallbacks(screenCheck); ui.postDelayed(screenCheck, 900) }
    }
    private var reopening = false
    private val screenCheck = Runnable {
        if (reopening || isFinishing || (sys != "ds" && sys != "3ds") || retro == null || frameAt == 0L || netHostIp != null || net != null) return@Runnable
        val want = Prefs.p.getBoolean("dualScreen", true) && tvDisplay() != null
        if (want == dual) return@Runnable
        if (!Prefs.p.getBoolean("autoResume", true) || stateBlocked) { note(if (want) "Monitor connected: start the game again to use two screens" else "Monitor unplugged"); return@Runnable }
        val b = try { retro!!.serializeState(false) } catch (_: Throwable) { null }
        if (b == null || b.isEmpty() || !writeResume(resumeFile, b)) { note(if (want) "Monitor connected: start the game again to use two screens" else "Monitor unplugged"); return@Runnable }
        saveSram(false); kept = true; reopening = true
        try { CrashLog.note(this, "Two screens: ${if (want) "monitor connected" else "monitor unplugged"}, game reopened where you were") } catch (_: Throwable) { }
        recreate()
    }

    // ---------- DS / 3DS on two screens: the top screen on the TV or monitor, the bottom (touch) screen on the phone ----------
    private var dual = false
    private var pres: android.app.Presentation? = null
    private var bottom: BottomView? = null
    @Volatile private var copying = false
    private fun tvDisplay(): android.view.Display? = try {
        getSystemService(android.hardware.display.DisplayManager::class.java).displays.firstOrNull { d ->
            (d.flags and android.view.Display.FLAG_PRESENTATION) != 0 && Screens.usable(d) && d.displayId != (display?.displayId ?: 0) }          // (never the screen this game is on itself)
    } catch (_: Exception) { null }
    /** the frame holds both screens stacked (DS 256x384; 3DS 400x480 with the narrower bottom screen centred): the emulator view is made twice
     *  the TV's height, so its top half (the top screen) fills the TV, and the bottom half is copied to the phone each frame */
    private var monitorCopy = false
    private var topView: TopView? = null
    /** the monitor's half when it's a copy (DS): the top screen, as big as it fits, its shape kept */
    private inner class TopView(c: Context, w: Int, h: Int) : View(c) {
        val frame: android.graphics.Bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        private val dst = RectF(); private val p = Paint(Paint.FILTER_BITMAP_FLAG)
        override fun onDraw(c: Canvas) {
            c.drawColor(Color.BLACK)
            val a = frame.width.toFloat() / frame.height; val w = width.toFloat(); val h = height.toFloat()
            if (w / h > a) { val fw = h * a; dst.set((w - fw) / 2, 0f, (w + fw) / 2, h) } else { val fh = w / a; dst.set(0f, (h - fh) / 2, w, (h + fh) / 2) }
            c.drawBitmap(frame, null, dst, p)
        }
    }
    private fun startDual(v: GLRetroView, d: android.view.Display) {
        val p = pres ?: return
        if (monitorCopy) {
            val b = BottomView(this); bottom = b
            val tv = TopView(p.context, b.frame.width, b.frame.height); topView = tv
            p.setContentView(tv)
            try { p.show() } catch (e: Exception) {
                presError = "${e.javaClass.simpleName}: ${e.message}".take(160)
                try { CrashLog.note(this, "Two screens: the monitor refused the top screen ($presError)") } catch (_: Throwable) { }
                try { p.dismiss() } catch (_: Exception) { }
                pres = null; dual = false; monitorCopy = false; topView = null; bottom = null
                startFocus(v); note("Couldn\u2019t use the monitor, playing on the phone")
                return
            }
            root.addView(v, 0, FrameLayout.LayoutParams(-1, -1))          // (the emulator, drawing on the phone, under the bottom screen)
            root.addView(b, 1, FrameLayout.LayoutParams(-1, -1))
            android.view.Choreographer.getInstance().postFrameCallback(copier)
            return
        }
        val size = android.graphics.Point(); @Suppress("DEPRECATION") d.getRealSize(size)
        val box = FrameLayout(p.context).apply { setBackgroundColor(Color.BLACK); clipChildren = true }
        // the picture is exactly the monitor's size, showing only the top screen (the emulator crops its own picture). Before, the view was
        // twice the monitor's height with its lower half hanging off the screen: a huge picture the phone couldn't hand straight to the
        // monitor, so it was redrawn every frame (stutters, and black lines torn through it). The bottom screen comes from the grab
        box.addView(v, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        val topOnly = Runnable { setCropNow(floatArrayOf(0f, 0.5f, 0f, 0f), if (sys == "ds") 4f / 3f else 5f / 3f) }          // (top, bottom, left, right)
        lifecycleScope.launch { try { v.getGLRetroEvents().filterIsInstance<GLRetroView.GLRetroEvents.FrameRendered>().first(); topOnly.run(); ui.postDelayed(topOnly, 1500) } catch (_: Throwable) { } }
        p.setContentView(box)
        try { p.show() } catch (e: Exception) {
            // the monitor refused the top screen: play on the phone alone (both screens there) and say why, instead of a black screen
            presError = "${e.javaClass.simpleName}: ${e.message}".take(160)
            try { CrashLog.note(this, "Two screens: the monitor refused the top screen ($presError)") } catch (_: Throwable) { }
            try { p.dismiss() } catch (_: Exception) { }
            box.removeView(v); pres = null; dual = false
            startFocus(v); note("Couldn\u2019t use the monitor, playing on the phone")
            return
        }
        val b = BottomView(this); bottom = b
        root.addView(b, 0, FrameLayout.LayoutParams(-1, -1))
        android.view.Choreographer.getInstance().postFrameCallback(copier)
    }
    /** one screen (the phone): the top screen as big as it can be, the bottom screen small in a corner; tap it and it opens up big
     *  (to touch something on it), tap outside it and it goes back. Same trick as two screens: the view is twice the phone's height */
    private var mini = false; private var miniOpen = false
    // ---------- when the emulator can't run a game: why, on screen (and kept in Settings > Phone > Last crash) ----------
    private var failShown = false
    private fun emuFailed(code: Int?) {
        if (failShown) return
        failShown = true
        sendBroadcast(Intent(READY).setPackage(packageName))          // (the loading screen goes, so this can be read)
        val why = when (code) {
            GLRetroView.ERROR_LOAD_GAME -> "The emulator couldn\u2019t open this game."
            GLRetroView.ERROR_LOAD_LIBRARY -> "The emulator itself didn\u2019t load."
            GLRetroView.ERROR_GL_NOT_COMPATIBLE -> "This emulator needs graphics the phone\u2019s OpenGL ES doesn\u2019t offer."
            null -> "No picture after 30 seconds."
            else -> "The emulator stopped with an error ($code)."
        }
        Thread {
            // the emulator's own words, from this process's log (an app may always read its own)
            val lines = try {
                val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "1500", "-v", "brief", "--pid=${android.os.Process.myPid()}"))
                p.inputStream.bufferedReader().readLines()
            } catch (_: Exception) { emptyList() }
            // everything the emulator itself said (its own log lines), the last ones
            val pick = lines.filter { (it.contains("Libretro Core") || it.contains("libretrodroid")) && !it.contains("class loader") }
                .map { it.substringAfter("): ").trim().take(150) }.filter { it.isNotEmpty() }.takeLast(16)
            // and where the emulator's thread is right now (stuck loading the game, setting up graphics, or running a frame)
            val where = try {
                Thread.getAllStackTraces().entries.filter { it.key.name.startsWith("GLThread") }.flatMap { e ->
                    listOf("Emulator thread (${e.key.state}):") + e.value.take(6).map { "  ${it.className.substringAfterLast('.')}.${it.methodName}" } }
            } catch (_: Throwable) { emptyList() }
            // and the emulator's picture: is it on a screen at all (a second display, its size, its surface)
            val view = try {
                val r = retro; val surf = r?.holder?.surface
                (presError?.let { "Monitor refused: $it\n" } ?: "") + "Picture: ${if (dual) "on display \u201c${pres?.display?.name}\u201d" else if (mini) "phone (3DS layout)" else "phone"}, " +
                    "attached ${r?.isAttachedToWindow}, shown ${r?.isShown}, ${r?.width}x${r?.height}, surface ${if (surf?.isValid == true) "ready" else "none"}, " +
                    "displays: ${getSystemService(android.hardware.display.DisplayManager::class.java).displays.joinToString { "${it.displayId} ${it.name}" }}"
            } catch (_: Throwable) { "" }
            val text = "${core.label}: $why\n$view\n\n" + pick.ifEmpty { listOf("(the emulator didn\u2019t say anything)") }.joinToString("\n") +
                (if (where.isEmpty()) "" else "\n\n" + where.joinToString("\n"))
            try { File(filesDir, "crash.txt").writeText("${java.util.Date()}  (emulator, ${File(path).name})\n$text") } catch (_: Exception) { }
            CrashLog.note(this, "Game: ${core.label} couldn't run ${File(path).name}: $why ${pick.lastOrNull { it.startsWith("Core message") } ?: ""}")
            ui.post {
                msg.textSize = 12f; msg.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                msg.text = text + "\n\n(Also in Settings > Phone > Last crash. Back to leave.)"
                msg.setBackgroundColor(Color.BLACK); msg.bringToFront()
            }
        }.start()
    }

    // ---------- DS / 3DS on the phone alone: three layouts (game menu > Screens) ----------
    // Peek: the top screen in the middle at full height, the bottom screen tucked off the right edge with a sliver showing; tap it and it slides
    //   into the middle, big (touch the game there), tap outside and it slides back.
    // Corner: the top screen moved left, the bottom screen small in the bottom-right corner; tap it and it grows into the middle the same way.
    // Side by side: the emulator itself draws both screens next to each other (its own layout option), and touching the bottom one touches the game.
    // (Peek and Corner: the emulator draws the two screens stacked in a view twice the phone's height; the top half shows, the bottom half is copied.)
    private val dsLayout get() = Prefs.p.getString("dsLayout", "peek") ?: "peek"
    private fun layoutVars(side: Boolean): Map<String, String> = when (sys) {
        "3ds" -> mapOf("citra_layout_option" to if (side) "side_by_side" else "default")
        "ds" -> mapOf("melonds_screen_layout" to if (side) "Left/Right" else "Top/Bottom",          // (the old melonDS)
            "melonds_screen_layout1" to if (side) "left-right" else "top-bottom")          // (melonDS DS)
        else -> emptyMap()
    }
    private var focusBox: FrameLayout? = null
    private fun startFocus(v: GLRetroView) {
        mini = true
        val box = FrameLayout(this); focusBox = box
        box.addView(v)
        root.addView(box, 0, FrameLayout.LayoutParams(-1, -1))
        v.isFocusable = true; v.isFocusableInTouchMode = true; v.requestFocus()
        val b = BottomView(this); bottom = b
        root.addView(b, 1, FrameLayout.LayoutParams(-1, -1))
        applyLayout()
        android.view.Choreographer.getInstance().postFrameCallback(copier)
    }
    private fun applyLayout() {
        val v = retro ?: return; val b = bottom ?: return
        if (focusBox == null) return
        val dm = resources.displayMetrics; val w = maxOf(dm.widthPixels, dm.heightPixels); val h = minOf(dm.widthPixels, dm.heightPixels)
        if (dsLayout == "side") {
            v.layoutParams = FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)
            b.anim?.cancel(); b.visibility = View.GONE; miniOpen = false; b.t = 0f
        } else {
            // Corner: the top screen slid to the left edge (a small margin), making room for the bottom screen on the right
            val topW = h * (if (sys == "ds") 256f / 192f else 400f / 240f)
            // Corner: the top screen in the middle of the room left of the bottom screen (as far right as it can go without touching it)
            val cornerLeft = w - h * 0.025f - h * 0.26f * 4f / 3f
            val shift = if (dsLayout == "corner") ((w - topW) / 2f - ((cornerLeft - topW) / 2f).coerceAtLeast(0f)).coerceAtLeast(0f).toInt() else 0
            v.layoutParams = FrameLayout.LayoutParams(w, h * 2, Gravity.TOP or Gravity.START).apply { leftMargin = -shift; rightMargin = shift }
            b.visibility = View.VISIBLE
        }
        restack(); b.invalidate()
    }
    /** what's on top of what: the bottom screen, then the touch buttons over it, then the menu button over everything (it's never covered) */
    private fun restack() { bottom?.bringToFront(); touch?.bringToFront(); menuButton?.bringToFront(); speedLabel?.bringToFront() }
    /** a few lines in the game menu: which layout, then straight into it */
    private fun nextLayout() {
        val order = listOf("peek", "corner", "side")
        val was = dsLayout; val now = order[(order.indexOf(was) + 1) % order.size]
        Prefs.p.edit().putString("dsLayout", now).apply()
        if ((was == "side") != (now == "side")) layoutVars(now == "side").forEach { (k, v) -> setVar(k, v) }
        applyLayout()
        note("Screens: " + layoutName(now))
    }
    // ---------- upscaling (3DS, Azahar): the game drawn at 1x to 6x the 3DS's own resolution (game menu > Resolution; kept for every 3DS game) ----------
    private val resKey get() = if (core === Cores.AZAHAR) "citra_resolution_factor" else null
    private fun resNow(): Int = Prefs.p.getInt("res3ds", 2)
    private fun resVars(): Map<String, String> {
        val k = resKey ?: return emptyMap()
        if (savedOpts().containsKey(k)) return emptyMap()          // (set for this game in Advanced settings: that wins)
        return mapOf(k to resNow().toString())
    }
    /** changes one of the emulator's settings while the game runs: on the emulator's own thread, between two frames (changed from here
     *  while it was reading its settings for a frame, the game could crash: it did when the resolution changed as the menu closed) */
    private fun setVar(k: String, v: String) {
        val r = retro ?: return
        if (k.isEmpty()) return
        try { r.queueEvent { try { r.updateVariables(com.swordfish.libretrodroid.Variable(k, v)) } catch (_: Throwable) { } } } catch (_: Throwable) { }
    }
    /** game menu > Resolution: a list to pick from (the one in use ticked) */
    private fun pickRes() {
        val cur = resNow()
        openPicker("Resolution", (1..6).map { n -> resName(n) + (if (n == 2) "  \u00B7 recommended" else if (n >= 4) "  \u00B7 heavy" else "") }, cur - 1) { i -> closeMenu(); setRes(i + 1) }
    }
    private fun setRes(n: Int) {
        val k = resKey ?: return
        Prefs.p.edit().putInt("res3ds", n).apply()
        val m = savedOpts().toMutableMap()
        if (m.remove(k) != null) try { optsFile().writeText(m.entries.joinToString("\n") { "${it.key}=${it.value}" }) } catch (_: Exception) { }
        setVar(k, n.toString())
        note("Resolution: " + resName(n) + (if (n >= 4) " (heavier: watch the speed)" else ""))
    }
    // emulator settings that have their own line in the game menu (Resolution, Screens): not listed again in Advanced settings
    private val OWN_MENU = setOf("citra_resolution_factor", "citra_layout_option", "melonds_screen_layout", "melonds_screen_layout1")
    private fun resName(n: Int) = "${n}\u00D7 (${400 * n}\u00D7${240 * n})"
    private fun layoutName(l: String) = when (l) { "corner" -> "Corner"; "side" -> "Side by side"; else -> "Peek" }
    /** the bottom screen opens (slides into the middle, big) or closes (back to its place); the same call just refreshes when nothing changes */
    private fun setMiniOpen(o: Boolean) {
        val b = bottom ?: return
        restack()
        if (o == miniOpen) { b.invalidate(); return }
        miniOpen = o
        b.anim?.cancel()
        b.anim = android.animation.ValueAnimator.ofFloat(b.t, if (o) 1f else 0f).apply {
            duration = 280L; interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { b.t = it.animatedValue as Float; b.invalidate() }
            start()
        }
    }

    /** where the bottom screen is inside the emulator view (in its pixels) */
    private fun bottomRect(v: View): android.graphics.Rect {
        val vw = v.width.toFloat(); val vh = v.height.toFloat()
        val aspect = if (sys == "ds") 256f / 384f else 400f / 480f
        val fw: Float; val fh: Float
        if (vw / vh > aspect) { fh = vh; fw = vh * aspect } else { fw = vw; fh = vw / aspect }
        val l = (vw - fw) / 2; val t = (vh - fh) / 2
        return if (sys == "ds") android.graphics.Rect(l.toInt(), (t + fh / 2).toInt(), (l + fw).toInt(), (t + fh).toInt())
               else android.graphics.Rect((l + fw * 0.1f).toInt(), (t + fh / 2).toInt(), (l + fw * 0.9f).toInt(), (t + fh).toInt())
    }
    // the bottom screen is copied straight from the emulator's own picture, on its drawing thread, right after each frame is drawn
    // (LibretroDroid's grab). Before, it was PixelCopy of the view on the other screen: that waited on the monitor's picture (a hitch
    // every so often) and could catch a frame half drawn (black lines). The pixels land in one reused array: nothing for Java to collect
    private var grabBuf: IntArray? = null
    private val copier = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            val v = retro; val b = bottom
            if (v == null || b == null || isFinishing) return
            if (!paused && b.visibility == View.VISIBLE) {
                // the whole stacked picture at twice the bottom bitmap's height: its lower half is exactly the bottom screen
                val ds = sys == "ds"
                val gw = if (ds) b.frame.width else b.frame.width * 5 / 4; val gh = b.frame.height * 2          // (3DS: the 400-wide frame, its bottom screen the middle 80%)
                val buf = grabBuf?.takeIf { it.size >= gw * gh } ?: IntArray(gw * gh).also { grabBuf = it }
                try {
                    val n = LibretroDroid.takeGrabInto(buf)
                    if (n == gw * gh) {
                        val off = gw * (gh / 2) + (gw - b.frame.width) / 2
                        b.frame.setPixels(buf, off, gw, 0, 0, b.frame.width, b.frame.height); b.invalidate()
                        topView?.let { tv -> tv.frame.setPixels(buf, 0, gw, 0, 0, tv.frame.width, tv.frame.height); tv.invalidate() }          // (DS on a monitor: its top screen)
                    }
                    LibretroDroid.requestGrab(gw, gh)
                } catch (_: Throwable) { }
            }
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }
    /** the phone's half: the bottom screen, big, and touching it touches the game */
    private inner class BottomView(c: Context) : View(c) {
        val frame: android.graphics.Bitmap = android.graphics.Bitmap.createBitmap(if (sys == "ds") 512 else 640, if (sys == "ds") 384 else 480, android.graphics.Bitmap.Config.ARGB_8888)
        private val dst = RectF(); private val p = Paint(Paint.FILTER_BITMAP_FLAG)
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = 0x99FFFFFF.toInt() }
        private val grip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6FFFFFF.toInt(); strokeCap = Paint.Cap.ROUND }
        private val shade = Paint(); private val clip = android.graphics.Path()
        private val placeShut = RectF(); private val placeOpen = RectF()
        @Volatile var t = 0f          // 0 = in its place, 1 = open in the middle (animated in between)
        var anim: android.animation.ValueAnimator? = null
        private val dp = resources.displayMetrics.density
        /** where the bottom screen sits when it's put away, and when it's open */
        private fun places() {
            val a = frame.width.toFloat() / frame.height
            val w = width.toFloat(); val h = height.toFloat()
            val oh = h * 0.88f; val ow = oh * a
            placeOpen.set((w - ow) / 2, (h - oh) / 2, (w + ow) / 2, (h + oh) / 2)
            if (dsLayout == "corner") {
                val ch = h * 0.26f; val cw = ch * a; val m = h * 0.025f
                if (touch != null) placeShut.set(w - m - cw, m, w - m, m + ch)          // (the touch buttons are along the bottom)
                else placeShut.set(w - m - cw, h - m - ch, w - m, h - m)
            } else {          // peek: off the right edge, a sliver showing, halfway down
                val ch = h * 0.46f; val cw = ch * a; val show = maxOf(cw * 0.2f, 30 * dp)
                placeShut.set(w - show, (h - ch) / 2, w - show + cw, (h + ch) / 2)
            }
        }
        override fun onDraw(c: Canvas) {
            if (!mini) {          // two screens with a TV: the phone is the bottom screen, as big as it fits
                c.drawColor(Color.BLACK)          // (covers the emulator's own picture, drawn underneath on the phone)
                val a = frame.width.toFloat() / frame.height; val w = width.toFloat(); val h = height.toFloat()
                if (w / h > a) { val fw = h * a; dst.set((w - fw) / 2, 0f, (w + fw) / 2, h) } else { val fh = w / a; dst.set(0f, (h - fh) / 2, w, (h + fh) / 2) }
                c.drawBitmap(frame, null, dst, p); return
            }
            places()
            val k = t
            if (k > 0f) { shade.color = (((0xB3 * k).toInt()) shl 24); c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shade) }          // the top screen dims behind it
            dst.set(placeShut.left + (placeOpen.left - placeShut.left) * k, placeShut.top + (placeOpen.top - placeShut.top) * k,
                placeShut.right + (placeOpen.right - placeShut.right) * k, placeShut.bottom + (placeOpen.bottom - placeShut.bottom) * k)
            val r = (if (dsLayout == "corner") 4 * dp else 10 * dp) * (1f - k) + 6 * dp * k          // (small in the corner: barely rounded)
            clip.reset(); clip.addRoundRect(dst, r, r, android.graphics.Path.Direction.CW)
            c.save(); c.clipPath(clip); c.drawBitmap(frame, null, dst, p); c.restore()
            c.drawRoundRect(dst, r, r, edge)
            if (dsLayout == "peek" && k < 1f) {          // a grip on the sliver: pull me out
                grip.alpha = ((1f - k) * 230).toInt(); grip.strokeWidth = 4 * dp
                val gx = dst.left + 12 * dp; val gh = dst.height() * 0.18f
                c.drawLine(gx, dst.centerY() - gh, gx, dst.centerY() + gh, grip)
            }
        }
        private var tapFrom = 0          // the tap that's going on: 1 began on the put-away screen, 2 began outside the opened one, 0 a touch on it
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val v = retro ?: return false
            if (mini) {
                // a whole tap (down and up) decides: closing on the finger going down left the lift-off to land on the small screen and open it again
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    places()
                    tapFrom = when {
                        !miniOpen && t == 0f -> if (placeShut.contains(e.x, e.y)) 1 else return false          // put away: anywhere else isn't ours (the touch buttons, the game)
                        anim?.isRunning == true -> 3          // moving: wait for it
                        miniOpen && !dst.contains(e.x, e.y) -> 2
                        else -> 0
                    }
                }
                if (tapFrom == 3) return true
                if (tapFrom == 1) { if (e.actionMasked == MotionEvent.ACTION_UP) { tapFrom = 0; setMiniOpen(true) }; return true }          // a tap opens it
                if (tapFrom == 2) { if (e.actionMasked == MotionEvent.ACTION_UP) { tapFrom = 0; LibretroDroid.onTouchEvent(-10f, 10f); setMiniOpen(false) }; return true }          // a tap outside: back to the game
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val fx = ((e.x - dst.left) / dst.width()).coerceIn(0f, 1f); val fy = ((e.y - dst.top) / dst.height()).coerceIn(0f, 1f)
                    // straight to that spot of the game's picture (the lower half: the bottom screen; on a 3DS its middle 80%), however the
                    // picture itself is shown (on the monitor only its top half is)
                    val x = if (sys == "ds") fx else 0.1f + fx * 0.8f; val y = 0.5f + fy * 0.5f
                    LibretroDroid.onTouchFrame(x, y)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> LibretroDroid.onTouchFrame(-10f, -10f)
            }
            return true
        }
    }
    // in two-screen mode the emulator view is on the other screen, so the controller's buttons are handed to it from here
    private var menuAxis = 0; private var menuAxisX = 0
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        ctlCapture?.let { cb ->          // (Controls: triggers that are axes on many controllers)
            val l = maxOf(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)); val r = maxOf(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))
            if (l > 0.5f || r > 0.5f) { ctlCapture = null; cb(if (l > 0.5f) KeyEvent.KEYCODE_BUTTON_L2 else KeyEvent.KEYCODE_BUTTON_R2) }
            return true
        }
        if (helpPop != null && (abs(e.getAxisValue(MotionEvent.AXIS_HAT_X)) > 0.5f || abs(e.getAxisValue(MotionEvent.AXIS_HAT_Y)) > 0.5f || abs(e.getAxisValue(MotionEvent.AXIS_Y)) > 0.5f || abs(e.getAxisValue(MotionEvent.AXIS_X)) > 0.5f)) helpAway()
        if (menu != null && !padNav && (abs(e.getAxisValue(MotionEvent.AXIS_HAT_X)) > 0.5f || abs(e.getAxisValue(MotionEvent.AXIS_HAT_Y)) > 0.5f || abs(e.getAxisValue(MotionEvent.AXIS_Y)) > 0.6f || abs(e.getAxisValue(MotionEvent.AXIS_X)) > 0.6f)) { padNav = true; paintMenu() }
        if (adv != null) {          // the emulator's settings: the D-pad (as a hat) or the stick moves through them and changes the one you're on
            val yv = e.getAxisValue(MotionEvent.AXIS_HAT_Y).let { if (abs(it) > 0.5f) it else e.getAxisValue(MotionEvent.AXIS_Y) }
            val dir = if (yv > 0.6f) 1 else if (yv < -0.6f) -1 else 0
            if (dir != menuAxis) { menuAxis = dir; if (dir != 0) advMove(dir) }
            val xv = e.getAxisValue(MotionEvent.AXIS_HAT_X).let { if (abs(it) > 0.5f) it else e.getAxisValue(MotionEvent.AXIS_X) }
            val xd = if (xv > 0.6f) 1 else if (xv < -0.6f) -1 else 0
            if (xd != menuAxisX) { menuAxisX = xd; if (xd != 0) { padNav = true; advRows.getOrNull(advSel)?.first?.let { rowStep[it]?.invoke(xd) } } }
            return true
        }
        if (menu != null) {          // in the menu: the D-pad (as a hat) or the stick moves the highlight
            val yv = e.getAxisValue(MotionEvent.AXIS_HAT_Y).let { if (abs(it) > 0.5f) it else e.getAxisValue(MotionEvent.AXIS_Y) }
            val dir = if (yv > 0.6f) 1 else if (yv < -0.6f) -1 else 0
            if (dir != menuAxis) { menuAxis = dir; if (dir != 0) menuStepY(dir) }
            val xv = e.getAxisValue(MotionEvent.AXIS_HAT_X).let { if (abs(it) > 0.5f) it else e.getAxisValue(MotionEvent.AXIS_X) }
            val xd = if (xv > 0.6f) 1 else if (xv < -0.6f) -1 else 0
            if (xd != menuAxisX) { menuAxisX = xd; if (xd != 0) menuStepX(xd) }
            return true
        }
        if (menu == null && padMotion(e)) return true
        return super.dispatchGenericMotionEvent(e)
    }

    // ---------- controllers: every button and stick handed to the game here (not left to the emulator view, which missed
    // controllers that call themselves "joystick + gamepad", and those Android hadn't given a player number) ----------
    // controller -> player, in the order they're first used. One real controller often shows up as two or three input devices
    // (its buttons on one, its sticks on another): they share a descriptor, so they're the same player. Before, pressing Start on
    // one part after moving the stick on the other could make Start Player 2's, so the game never saw it
    private val ports = LinkedHashMap<String, Int>()
    private fun portOf(d: InputDevice?): Int {
        if (d == null) return 0
        val key = d.descriptor?.takeIf { it.isNotEmpty() } ?: "id${d.id}"
        return ports.getOrPut(key) { (0..7).first { it !in ports.values && it !in guestPorts } }
    }
    // ---------- the party's picture: the game itself, frame by frame, straight to the party's encoder ----------
    private var partyOut: android.os.Messenger? = null
    private var streamSurf: android.view.Surface? = null
    private var streamBmp: android.graphics.Bitmap? = null
    private var streaming = false; private var streamAt = 0L
    private val partyIn = android.os.Messenger(Handler(Looper.getMainLooper()) { m ->
        when (m.what) {
            CouchService.G_SURFACE -> {
                @Suppress("DEPRECATION") val sf = m.data?.getParcelable<android.view.Surface>("s")
                if (sf != null && m.arg1 > 0 && m.arg2 > 0) {
                    streamSurf = sf
                    streamBmp = android.graphics.Bitmap.createBitmap(m.arg1, m.arg2, android.graphics.Bitmap.Config.ARGB_8888)
                    ui.removeCallbacks(streamKeep); ui.post(streamKeep)
                    android.view.Choreographer.getInstance().removeFrameCallback(streamTick); android.view.Choreographer.getInstance().postFrameCallback(streamTick)
                    // opened from the party games screen's Link row: link up by itself once the game is going
                    val lf = File(filesDir, "linkup")
                    if (net == null && netHostIp == null && lf.exists() && (try { lf.readText() } catch (_: Exception) { "" }) == path) { lf.delete(); ui.postDelayed({ if (net == null) netHost() }, 1500) }
                }
            }
            CouchService.G_NONE -> { streamSurf = null }
            CouchService.G_NETREPLY -> if (m.arg1 == 0) note("${m.data?.getString("who") ?: "Your friend"} doesn\u2019t have this game (the exact same version): they\u2019ll keep casting")
        }
        true
    })
    private val party = object : android.content.ServiceConnection {
        override fun onServiceConnected(n: android.content.ComponentName?, b: android.os.IBinder?) { partyOut = android.os.Messenger(b); askForStream() }
        override fun onServiceDisconnected(n: android.content.ComponentName?) { partyOut = null; streamSurf = null }
    }
    private fun askForStream() {
        val o = partyOut ?: return; val v = retro
        if (v == null || v.width == 0) { ui.postDelayed({ askForStream() }, 500); return }
        val r = gameRect(v); streamRect = r
        try { o.send(android.os.Message.obtain(null, CouchService.G_ON, r.width(), r.height()).apply { replyTo = partyIn }) } catch (_: Exception) { }
    }
    private var streamRect: android.graphics.Rect? = null
    /** just the game's picture inside the emulator view (it's drawn centred at the console's shape, black either side): guests get the
     *  game without the black bars, which is less to send. A shade wider than the console's shape, so nothing is ever cut off */
    private fun gameRect(v: View): android.graphics.Rect {
        val full = android.graphics.Rect(0, 0, v.width, v.height)
        val aspect = when (sys) {
            "n64" -> if (bordersAspect > 0f) bordersAspect else 4f / 3f          // (its black border cropped: the picture's own shape)
            "nes", "snes", "psx", "atari2600", "atari7800" -> 4f / 3f
            "genesis", "sms", "gg", "pce" -> 10f / 7f          // (some of their games are wider than 4:3)
            "gb", "gbc" -> 10f / 9f; "gba" -> 3f / 2f; "lynx" -> 160f / 102f; "ngp" -> 160f / 152f; "wswan" -> 224f / 144f
            else -> return full          // DS, 3DS (both screens), PSP (nearly the whole screen), arcade (all shapes)
        } * 1.03f
        if (v.width <= 0 || v.height <= 0 || v.width.toFloat() / v.height <= aspect) return full
        val w = (v.height * aspect).toInt(); val l = (v.width - w) / 2
        return android.graphics.Rect(l, 0, l + w, v.height)
    }
    // the copy is taken at each screen refresh, just as the newest game frame goes on screen. (Taking it the moment the emulator had drawn
    // often caught the frame before, as the new one wasn't on screen yet: a repeat, then a skip, so 60 pictures felt like fewer)
    private val streamTick = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            if (streamSurf == null || isFinishing) return
            if (!paused && menu == null) streamFrame()
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }
    /** a new frame: copy it (scaled to the stream's size) and hand it to the party. One at a time: if the last copy isn't done, this one is skipped */
    private fun streamFrame() {
        val sf = streamSurf ?: return; val bm = streamBmp ?: return; val v = retro ?: return
        if (streaming) { stSkip++; return }          // (the last copy isn't done: this game frame is never sent)
        if (v.width == 0) return
        if (!sf.isValid) { streamSurf = null; return }
        streaming = true
        try {
            android.view.PixelCopy.request(v, streamRect, bm, { r -> streaming = false; if (r == android.view.PixelCopy.SUCCESS && countFrame(bm)) postStream(sf, bm) }, ui)          // (only new pictures: on a 120 Hz screen every frame was being sent twice)
        } catch (_: Exception) { streaming = false }
    }
    private fun postStream(sf: android.view.Surface, bm: android.graphics.Bitmap) {
        try { val c = sf.lockHardwareCanvas(); c.drawBitmap(bm, 0f, 0f, null); sf.unlockCanvasAndPost(c); streamAt = android.os.SystemClock.uptimeMillis() }
        catch (_: Exception) { streamSurf = null }
    }
    // measuring the stream: each second, pictures sent, how many differed from the one before (a cheap check of 256 points spread over it),
    // and game frames missed. Shown on guests' frame counters
    private var stSent = 0; private var stNew = 0; private var stSkip = 0; private var stHash = 0L
    /** true if this picture differs from the last one sent */
    private fun countFrame(bm: android.graphics.Bitmap): Boolean {
        var h = 1125899906842597L; val w = bm.width; val ht = bm.height
        for (y in 0 until 16) for (x in 0 until 16) h = 31 * h + bm.getPixel((x * 2 + 1) * w / 32, (y * 2 + 1) * ht / 32)
        if (h == stHash) return false
        stHash = h; stSent++; stNew++; return true
    }
    private fun sendStreamStats() {
        val o = partyOut ?: return; if (streamSurf == null) return
        try { o.send(android.os.Message.obtain(null, CouchService.G_STATS, stNew, stSent or (stSkip shl 16))) } catch (_: Exception) { }
        stSent = 0; stNew = 0; stSkip = 0
    }
    // paused (the menu is up) or a still scene: the last picture is sent again now and then, so guests' screens don't think the party stopped
    private val streamKeep = object : Runnable { override fun run() {
        val sf = streamSurf ?: return; val bm = streamBmp ?: return
        if (android.os.SystemClock.uptimeMillis() - streamAt > 400 && !streaming) postStream(sf, bm)
        ui.postDelayed(this, 500)
    } }

    // ---------- party guests' controllers (Player 2, 3, 4…): straight from the party on this phone, as the game's next players ----------
    private val guestPorts = java.util.Collections.synchronizedSet(HashSet<Int>())
    private val guestPads = HashMap<Int, PadState>()
    @Volatile private var guestSock: java.net.DatagramSocket? = null
    private fun listenGuests() {
        val s = try { java.net.DatagramSocket(INPUT_PORT, java.net.InetAddress.getLoopbackAddress()) } catch (_: Exception) { return }
        guestSock = s
        Thread({
            val buf = ByteArray(16); val p = java.net.DatagramPacket(buf, buf.size)
            while (guestSock === s) {
                try { p.length = buf.size; s.receive(p) } catch (_: Exception) { break }
                if (p.length < 8) continue
                val slot = buf[0].toInt(); if (slot !in 0..6) continue
                val n = PadState(); n.read(buf, 1)
                guestInput(sw(slot + 1), n)          // the host is Player 1, so guest slot 0 is the game's second player
            }
        }, "game-guests").start()
    }
    private val GUEST_KEYS = listOf(PadState.A to KeyEvent.KEYCODE_BUTTON_A, PadState.B to KeyEvent.KEYCODE_BUTTON_B, PadState.X to KeyEvent.KEYCODE_BUTTON_X,
        PadState.Y to KeyEvent.KEYCODE_BUTTON_Y, PadState.L1 to KeyEvent.KEYCODE_BUTTON_L1, PadState.R1 to KeyEvent.KEYCODE_BUTTON_R1,
        PadState.L2 to KeyEvent.KEYCODE_BUTTON_L2, PadState.R2 to KeyEvent.KEYCODE_BUTTON_R2, PadState.SELECT to KeyEvent.KEYCODE_BUTTON_SELECT,
        PadState.START to KeyEvent.KEYCODE_BUTTON_START, PadState.L3 to KeyEvent.KEYCODE_BUTTON_THUMBL, PadState.R3 to KeyEvent.KEYCODE_BUTTON_THUMBR)
    private fun guestInput(port: Int, n: PadState) {
        val v = retro ?: return
        val idle = n.btn == 0 && n.hat == 0 && n.ax.all { it == 0 }
        synchronized(guestPorts) { if (!idle) guestPorts.add(port) }
        val old = guestPads.getOrPut(port) { PadState() }
        for ((bit, key) in GUEST_KEYS) {
            val was = old.btn and bit != 0; val now = n.btn and bit != 0
            if (was != now) { if (now) logInput("guest ${KeyEvent.keyCodeToString(key).removePrefix("KEYCODE_")} as player ${port + 1}"); val mk = mapKey(key); if (mk != Controls.NONE) v.sendKeyEvent(if (now) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, mk, port) }
        }
        // the D-pad (a hat: 1 up, going round to 8 up-left) and the sticks
        var hx = when (n.hat) { 2, 3, 4 -> 1f; 6, 7, 8 -> -1f; else -> 0f }; var hy = when (n.hat) { 8, 1, 2 -> -1f; 4, 5, 6 -> 1f; else -> 0f }
        val lx = n.ax[0] / 127f; val ly = n.ax[1] / 127f
        if (sys !in STICK_SYSTEMS) { if (hx == 0f) hx = if (lx > 0.5f) 1f else if (lx < -0.5f) -1f else 0f; if (hy == 0f) hy = if (ly > 0.5f) 1f else if (ly < -0.5f) -1f else 0f }
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, hx, hy, port)
        fun dz(x: Float) = if (abs(x) < 0.12f) 0f else x
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, dz(lx), dz(ly), port)
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, dz(n.ax[2] / 127f), dz(n.ax[3] / 127f), port)
        old.copyFrom(n)
    }
    private val PAD_KEYS = setOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR,
        KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)
    /** a controller's button: to the game, as that controller's player. Android's A (the bottom button) is the RetroPad's B, and so on round the diamond */
    /** Run & jump buttons: on NES-style two-button consoles, jump on the bottom button and run on the left one (like Super Mario World on a SNES).
     *  On unless you pick "Original" (in Settings > Emulators, or the game menu's Advanced settings), which puts B and A side by side like the real controller */
    private var comfy = false
    private fun readComfy() { comfy = sys in TWO_BUTTON && !File(filesDir, "originalJump").exists() }
    private val TWO_BUTTON = setOf("nes", "gb", "gbc", "gba", "sms", "gg", "pce", "lynx", "ngp", "atari7800")
    private fun partyPad(d: InputDevice?) = d?.name?.startsWith("ArmPlay Player") == true          // (the party sends those straight here instead)
    private fun padKey(e: KeyEvent): Boolean {
        val v = retro ?: return false
        if (partyPad(e.device)) return true
        val src = e.source
        val fromPad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            ((src and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD && e.device?.isExternal == true)
        if (!fromPad || e.keyCode !in PAD_KEYS || e.repeatCount > 0) return fromPad && e.keyCode in PAD_KEYS
        if (e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return true
        val port = sw(portOf(e.device))
        if (e.action == KeyEvent.ACTION_DOWN) logInput("${KeyEvent.keyCodeToString(e.keyCode).removePrefix("KEYCODE_")} \u2192 ${KeyEvent.keyCodeToString(retroKey(e.keyCode)).removePrefix("KEYCODE_")} as player ${port + 1} (${e.device?.name})")
        val mk = mapKey(e.keyCode); if (mk != Controls.NONE) v.sendKeyEvent(e.action, mk, port)
        return true
    }
    /** Android's button -> the RetroPad's. Android's A (the bottom button) is the RetroPad's B, and so on round the diamond */
    /** this game's controls (Controls: your own, its preset like Mario Kart controls, or the system's): read again each time you come back */
    private var layout: Map<Int, Int>? = null
    private fun ctlKey() = sys + ":" + gameName.lowercase().filter { it.isLetterOrDigit() }
    private var layoutLogged = false
    private fun loadLayout() {
        layout = try { Controls.layout(this, sys, ctlKey(), gameName) } catch (_: Throwable) { null }
        if (!layoutLogged) { layoutLogged = true; try { CrashLog.note(this, "Controls: ${ctlName()} ($sys, $gameName)") } catch (_: Throwable) { } }
    }
    private fun ctlName() = when (Controls.mode(this, sys, ctlKey(), gameName)) {
        0 -> Controls.preset(sys, gameName)?.name ?: "Preset"; 2 -> "Your own"
        else -> if (Controls.systemCustom(this, sys)) "Your ${Systems.byId(sys)?.name ?: sys} controls" else "Standard" }
    /** Controls (in the game menu): the button you press next goes to this game button */
    private var ctlCapture: ((Int) -> Unit)? = null
    private fun openControls() {
        val dens = resources.displayMetrics.density; fun dp(x: Float) = (x * dens).toInt()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18f), dp(16f), dp(18f), dp(18f)) }
        list.addView(TextView(this).apply { text = "Controls \u00B7 $gameName"; setTextColor(Color.WHITE); textSize = 17f; setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(dp(6f), 0, dp(6f), dp(4f)) })
        list.addView(TextView(this).apply { text = "Choose one, then press the button you want for it on your controller"; setTextColor(0x99FFFFFF.toInt()); textSize = 12f; setPadding(dp(6f), 0, dp(6f), dp(10f)) })
        advRows.clear(); rowStep.clear()
        fun row(label: String, value: () -> String, act: (TextView) -> Unit): TextView {
            val r = TextView(this).apply { textSize = 14f; setTextColor(Color.WHITE); setPadding(dp(10f), dp(9f), dp(10f), dp(9f)) }
            fun show(v: String = value()) { r.text = android.text.SpannableString("$label\n$v").apply { setSpan(android.text.style.ForegroundColorSpan(0xFF8FB4FF.toInt()), label.length + 1, length, 0) } }
            show(); r.tag = { v: String? -> show(v ?: value()) }
            val go = { _: Int -> act(r) }
            r.setOnClickListener { advSel = advRows.indexOfFirst { it.first === r }; paintAdv(); act(r) }
            advRows.add(r to { act(r) }); rowStep[r] = go; list.addView(r); return r
        }
        @Suppress("UNCHECKED_CAST") fun refresh() { for ((r, _) in advRows) (r.tag as? (String?) -> Unit)?.invoke(null) }
        val pre = Controls.preset(sys, gameName)
        row("Layout", { ctlName() }) {
            if (Controls.mode(this, sys, ctlKey(), gameName) == 0 || pre == null) Controls.useSystem(this, ctlKey()) else Controls.usePreset(this, ctlKey())
            loadLayout(); refresh()
        }
        for (t in Controls.targets(sys)) {
            val lb = Controls.label(sys, gameName, t)
            row(lb, { Controls.whoDoes(layout, t.key) }) { r ->
                @Suppress("UNCHECKED_CAST") (r.tag as? (String?) -> Unit)?.invoke("Press a button\u2026")
                ctlCapture = { p -> Controls.assign(this, sys, ctlKey(), gameName, p, t.key); loadLayout(); refresh(); note("${Controls.physName(p)} is now $lb") }
                ui.postDelayed({ if (ctlCapture != null) { ctlCapture = null; refresh() } }, 6000)
            }
        }
        row("Reset", { if (pre != null) "Back to ${pre.name}" else "Back to the standard controls" }) {
            android.app.AlertDialog.Builder(this).setTitle("Reset this game\u2019s controls?").setMessage("Your button changes for $gameName are undone")
                .setNegativeButton("Keep them", null).setPositiveButton("Reset") { _, _ -> Controls.usePreset(this, ctlKey()); loadLayout(); refresh() }.show()
        }
        list.addView(TextView(this).apply { text = "Back"; textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(dp(10f), dp(11f), dp(10f), dp(11f))
            background = GradientDrawable().apply { setColor(0x29FFFFFF); cornerRadius = 999f }; setOnClickListener { ctlCapture = null; closeAdvanced() } }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) })
        val box = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(list)
            background = GradientDrawable().apply { setColor(0xF71C1F27.toInt()); cornerRadius = 40f }; clipToOutline = true; outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        val gap = dp(18f); val mw = minOf(dp(560f), (resources.displayMetrics.widthPixels * 0.7f).toInt())
        list.measure(View.MeasureSpec.makeMeasureSpec(mw, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val avail = (root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) - gap * 2
        root.addView(box, FrameLayout.LayoutParams(mw, minOf(list.measuredHeight, avail), Gravity.CENTER))
        (menuBox ?: menu)?.visibility = View.INVISIBLE
        adv = box; advSel = 0; paintAdv()
    }
    /** a controller button -> what goes to the game (Controls.NONE: nothing) */
    private fun mapKey(code: Int): Int = layout?.get(code) ?: retroKey(code)
    private fun retroKey(code: Int): Int {
        return if (comfy) when (code) {          // two-button consoles, comfortable: bottom (and right) jump, left (and top) run
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A
            KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_B
            else -> code
        } else when (code) {
            KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_B; KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A
            KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_BUTTON_Y; KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_X
            else -> code
        }
    }
    private val trig = HashMap<Int, Int>()          // device -> analog triggers held (bit 1 left, bit 2 right)
    // "Your controls: Player 2": you take over the second player (a 2-player game saved mid-way, with nobody else here now: in Super
    // Mario Bros. it's Luigi's turn and only the second controller moves him). Player 2's controls (a party guest) become Player 1's
    private var swapP12 = false
    /** let go of every button on the first two players (so nothing stays held down when they swap) */
    private fun releaseAll() {
        val v = retro ?: return
        for (port in 0..1) {
            for (k in PAD_KEYS) v.sendKeyEvent(KeyEvent.ACTION_UP, k, port)
            v.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, 0f, 0f, port); v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, 0f, 0f, port); v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, 0f, 0f, port)
        }
    }
    private fun sw(p: Int) = if (!swapP12) p else when (p) { 0 -> 1; 1 -> 0; else -> p }
    private val TWO_PLAYER = setOf("nes", "snes", "n64", "genesis", "sms", "pce", "psx", "atari2600", "atari7800", "arcade", "gb", "gbc", "gba")
    /** a controller's sticks, D-pad (as a hat) and analog triggers */
    private val STICK_SYSTEMS = setOf("n64", "psx", "psp", "3ds")          // these games use the stick as a stick
    private fun padMotion(e: MotionEvent): Boolean {
        val v = retro ?: return false
        if (partyPad(e.device)) return true
        if ((e.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return false
        val port = sw(portOf(e.device))
        fun dz(x: Float) = if (abs(x) < 0.12f) 0f else x
        // consoles with no stick (NES, SNES, Game Boy, Genesis, DS…): the left stick works as the D-pad too, together with the real D-pad
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X); val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val hk = Math.round(hx) * 3 + Math.round(hy); if (hk != 0 && hk != lastHat) logInput("D-pad ${Math.round(hx)},${Math.round(hy)} as player ${port + 1} (${e.device?.name})"); lastHat = hk
        if (sys !in STICK_SYSTEMS) {
            fun dig(x: Float) = if (x > 0.5f) 1f else if (x < -0.5f) -1f else 0f
            val sx = dig(e.getAxisValue(MotionEvent.AXIS_X)); val sy = dig(e.getAxisValue(MotionEvent.AXIS_Y))
            v.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, if (hx != 0f) hx else sx, if (hy != 0f) hy else sy, port)
        } else v.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, hx, hy, port)
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, dz(e.getAxisValue(MotionEvent.AXIS_X)), dz(e.getAxisValue(MotionEvent.AXIS_Y)), port)
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, dz(e.getAxisValue(MotionEvent.AXIS_Z)), dz(e.getAxisValue(MotionEvent.AXIS_RZ)), port)
        // analog triggers (controllers whose L2 / R2 are axes, not buttons): pressed past halfway
        val l = maxOf(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)) > 0.5f
        val r = maxOf(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS)) > 0.5f
        val was = trig[e.deviceId] ?: 0; val now = (if (l) 1 else 0) or (if (r) 2 else 0)
        if (was != now) {
            if ((was xor now) and 1 != 0) mapKey(KeyEvent.KEYCODE_BUTTON_L2).let { mk -> if (mk != Controls.NONE) v.sendKeyEvent(if (l) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, mk, port) }
            if ((was xor now) and 2 != 0) mapKey(KeyEvent.KEYCODE_BUTTON_R2).let { mk -> if (mk != Controls.NONE) v.sendKeyEvent(if (r) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, mk, port) }
            trig[e.deviceId] = now
        }
        return true
    }

    // ---------- touch controls: only when no controller is connected ----------
    /** a real controller: plugged in or Bluetooth, not one of the phone's own built-in inputs (some phones report their buttons as a "gamepad")
     *  and not the party's virtual ones */
    private val padWatch = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(id: Int) {
            if (touch == null || !hasPad()) return
            root.removeView(touch); touch = null; if (mini) setMiniOpen(miniOpen)
            note("Controller connected: touch controls hidden (Menu > Touch controls brings them back)")
        }
        override fun onInputDeviceRemoved(id: Int) {          // the controller went away (turned off, out of range, unplugged): the touch controls come back
            ui.postDelayed({
                if (isFinishing || touch != null || hasPad()) return@postDelayed
                refreshTouch()
                if (touch != null) note("Controller disconnected: touch controls are back")
            }, 400)
        }
        override fun onInputDeviceChanged(id: Int) {}
    }
    private fun hasPad() = InputDevice.getDeviceIds().any { id -> InputDevice.getDevice(id)?.let { d ->
        !d.isVirtual && d.isExternal && !d.name.startsWith("ArmPlay") &&
            ((d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (d.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) } == true }
    /** a finger on the screen with no touch controls showing: they come back (a controller that was mistaken for one, or one that just went to sleep) */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && helpAway()) return true          // a tap anywhere just puts the note away
        if (menu != null && padNav && e.actionMasked == MotionEvent.ACTION_DOWN && !hasPad()) { padNav = false; paintMenu() }          // touching the menu: no controller highlight
        return super.dispatchTouchEvent(e)
    }
    private fun refreshTouch() {
        val want = !hasPad()
        if (want && touch == null) { touch = TouchPad(this).also { root.addView(it, if (mini || monitorCopy) 2 else 1, FrameLayout.LayoutParams(-1, -1)) } }
        else if (!want && touch != null) { root.removeView(touch); touch = null }
        if (mini) setMiniOpen(miniOpen)
    }

    /** each console's own controller, drawn on the screen: only the buttons it really had, named as on it */
    private inner class TouchPad(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        /** key: a RetroPad button; -1 the menu; -2..-5 the N64's C buttons (up, down, left, right: sent as the right stick) */
        private inner class Btn(val label: String, val key: Int, var x: Float = 0f, var y: Float = 0f, var r: Float = 0f)
        private val A = KeyEvent.KEYCODE_BUTTON_A; private val B = KeyEvent.KEYCODE_BUTTON_B; private val X = KeyEvent.KEYCODE_BUTTON_X; private val Y = KeyEvent.KEYCODE_BUTTON_Y
        private val L = KeyEvent.KEYCODE_BUTTON_L1; private val R = KeyEvent.KEYCODE_BUTTON_R1; private val L2 = KeyEvent.KEYCODE_BUTTON_L2; private val R2 = KeyEvent.KEYCODE_BUTTON_R2
        private val SEL = KeyEvent.KEYCODE_BUTTON_SELECT; private val ST = KeyEvent.KEYCODE_BUTTON_START
        private val stick = sys in setOf("n64", "psp", "3ds")          // these games steer with the analog stick (the rest have a D-pad)
        // face buttons, right to left as they sat on the pad (2: side by side; 3: a row; 4: a diamond)
        private val face: List<Btn> = when (sys) {
            "nes", "gb", "gbc", "gba", "lynx", "ngp", "wswan", "atari7800" -> listOf(Btn("A", A), Btn("B", B))
            "pce" -> listOf(Btn("I", A), Btn("II", B))
            "sms", "gg" -> listOf(Btn("2", A), Btn("1", B))
            "atari2600" -> listOf(Btn("FIRE", B))
            "genesis", "segacd" -> listOf(Btn("C", A), Btn("B", B), Btn("A", Y))
            "n64" -> listOf(Btn("A", B), Btn("B", Y))
            "psx", "psp" -> listOf(Btn("\u25CB", A), Btn("\u2715", B), Btn("\u25B3", X), Btn("\u25A1", Y))
            "arcade" -> listOf(Btn("1", B), Btn("2", A), Btn("3", Y), Btn("4", X))
            else -> listOf(Btn("A", A), Btn("B", B), Btn("X", X), Btn("Y", Y))          // SNES, DS, 3DS
        }
        private val shoulders: List<Btn> = when (sys) {
            "snes", "gba", "ds" -> listOf(Btn("L", L), Btn("R", R))
            "n64" -> listOf(Btn("L", L), Btn("R", R), Btn("Z", L2))
            "psx" -> listOf(Btn("L1", L), Btn("R1", R), Btn("L2", L2), Btn("R2", R2))
            "psp" -> listOf(Btn("L", L), Btn("R", R))
            "3ds" -> listOf(Btn("L", L), Btn("R", R), Btn("ZL", L2), Btn("ZR", R2))
            else -> emptyList()
        }
        private val middle: List<Btn> = when (sys) {
            "atari2600" -> listOf(Btn("SELECT", SEL), Btn("RESET", ST))
            "sms" -> listOf(Btn("PAUSE", ST))
            "gg", "ngp", "wswan", "n64", "genesis", "segacd" -> listOf(Btn("START", ST))
            "pce" -> listOf(Btn("SELECT", SEL), Btn("RUN", ST))
            "lynx" -> listOf(Btn("OPT", SEL), Btn("PAUSE", ST))
            "arcade" -> listOf(Btn("COIN", SEL), Btn("START", ST))
            else -> listOf(Btn("SELECT", SEL), Btn("START", ST))
        }
        private val cPad = if (sys == "n64") listOf(Btn("C\u25B2", -2), Btn("C\u25BC", -3), Btn("C\u25C0", -4), Btn("C\u25B6", -5)) else emptyList()
        private val menuBtn = Btn("\u2261", -1)
        private val btns = face + shoulders + middle + cPad
        private var dx = 0f; private var dy = 0f; private var dr = 0f; private var dirId = -1; private var dirX = 0f; private var dirY = 0f
        private val owner = HashMap<Int, Btn>()
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            val u = minOf(w / 190f, h / 100f)
            dr = 17 * u; dx = 24 * u + dr * 0.4f; dy = h - 26 * u - dr * 0.3f
            val fx = w - 30 * u; val fy = h - 30 * u; val d = 13 * u; val fr = 8.5f * u
            // laid out like the real controller
            when {
                face.size == 1 -> face[0].apply { x = fx; y = fy; r = fr * 1.25f }
                sys == "n64" -> { face[0].apply { x = fx - d * 0.2f; y = fy + d * 0.55f; r = fr * 1.1f }; face[1].apply { x = fx - d * 1.6f; y = fy - d * 0.25f; r = fr } }          // big A, B up and to its left
                face.size == 2 && sys in setOf("nes", "sms", "pce", "atari7800", "wswan") ->          // side by side, level (NES, Master System, TurboGrafx)
                    { face[0].apply { x = fx + d * 0.75f; y = fy; r = fr }; face[1].apply { x = fx - d * 1.15f; y = fy; r = fr } }
                face.size == 2 -> { face[0].apply { x = fx + d * 0.6f; y = fy - d * 0.5f; r = fr }; face[1].apply { x = fx - d * 1.0f; y = fy + d * 0.4f; r = fr } }          // on a slant, B low-left, A high-right (Game Boy, GBA, Game Gear, Lynx, Neo Geo Pocket)
                face.size == 3 -> face.forEachIndexed { i, b -> b.x = fx + d * 0.9f - i * d * 1.45f; b.y = fy - d * 0.3f + i * d * 0.3f; b.r = fr * 0.92f }          // Genesis: A B C in a row, rising a little to C
                else -> { face[0].apply { x = fx + d; y = fy; r = fr }; face[1].apply { x = fx; y = fy + d; r = fr }; face[2].apply { x = fx; y = fy - d; r = fr }; face[3].apply { x = fx - d; y = fy; r = fr } }
            }
            // shoulders: L / R in the top corners, the second pair (L2 R2, ZL ZR) just under them; the N64's Z under L (it sat under the stick)
            for (b in shoulders) when (b.key) {
                L -> b.apply { x = 16 * u; y = 26 * u; r = 8 * u }; R -> b.apply { x = w - 16 * u; y = 26 * u; r = 8 * u }
                L2 -> b.apply { x = 16 * u; y = 44 * u; r = 7 * u }; R2 -> b.apply { x = w - 16 * u; y = 44 * u; r = 7 * u }
            }
            // Select (and the like) above the D-pad, Start above the face buttons: off the middle of the screen (the N64's Start stays in the middle, as on its pad)
            val sy = dy - dr - 11 * u
            if (sys == "n64") middle.forEachIndexed { i, b -> b.x = w / 2f; b.y = h - 8 * u; b.r = 6 * u }
            else if (middle.size == 1) middle[0].apply { x = fx - d * 0.2f; y = sy; r = 6 * u }
            else { middle[0].apply { x = dx; y = sy; r = 6 * u }; middle[1].apply { x = fx - d * 0.2f; y = sy; r = 6 * u } }
            if (cPad.isNotEmpty()) { val cx = fx - d * 0.2f; val cy = fy - d * 2.9f; val cd = 7.5f * u; val cr = 4.6f * u
                cPad[0].apply { x = cx; y = cy - cd; r = cr }; cPad[1].apply { x = cx; y = cy + cd; r = cr }; cPad[2].apply { x = cx - cd; y = cy; r = cr }; cPad[3].apply { x = cx + cd; y = cy; r = cr } }
            menuBtn.apply { x = w / 2f; y = 9 * u; r = 6 * u }
        }
        override fun onDraw(c: Canvas) {
            p.style = Paint.Style.FILL; p.color = 0x30FFFFFF; c.drawCircle(dx, dy, dr, p)
            p.color = 0x66FFFFFF
            if (stick) c.drawCircle(dx + dirX * dr * 0.55f, dy + dirY * dr * 0.55f, dr * 0.42f, p)
            else { val t = dr * 0.3f; c.drawRect(dx - t, dy - dr * 0.9f, dx + t, dy + dr * 0.9f, p); c.drawRect(dx - dr * 0.9f, dy - t, dx + dr * 0.9f, dy + t, p) }
            for (b in btns) {
                val on = owner.containsValue(b)
                p.color = if (on) 0x99FFFFFF.toInt() else 0x40FFFFFF; c.drawCircle(b.x, b.y, b.r, p)
                p.color = 0xD0FFFFFF.toInt(); p.textAlign = Paint.Align.CENTER; p.textSize = b.r * (if (b.label.length > 2) 0.5f else 0.85f)
                c.drawText(b.label, b.x, b.y + p.textSize * 0.36f, p)
            }
        }
        private fun dir(x: Float, y: Float) {
            var nx = (x - dx) / dr; var ny = (y - dy) / dr; val m = hypot(nx, ny); if (m > 1f) { nx /= m; ny /= m }
            dirX = nx; dirY = ny
            if (stick) retro?.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, nx, ny, sw(0))
            else retro?.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, if (abs(nx) > 0.4f) Math.signum(nx) else 0f, if (abs(ny) > 0.4f) Math.signum(ny) else 0f, sw(0))
        }
        private fun press(b: Btn, down: Boolean) {
            when (b.key) {
                -2, -3, -4, -5 -> {          // N64 C buttons: the right stick pushed that way
                    val (x, y) = if (!down) 0f to 0f else when (b.key) { -2 -> 0f to -1f; -3 -> 0f to 1f; -4 -> -1f to 0f; else -> 1f to 0f }
                    retro?.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, x, y, sw(0))
                }
                else -> { if (down) logInput("touch ${KeyEvent.keyCodeToString(b.key).removePrefix("KEYCODE_")} as player ${sw(0) + 1}"); retro?.sendKeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, b.key, sw(0)) }
            }
        }
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            var used = false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val i = e.actionIndex; val id = e.getPointerId(i); val x = e.getX(i); val y = e.getY(i)
                    if (dirId < 0 && hypot(x - dx, y - dy) < dr * 1.5f) { dirId = id; dir(x, y); used = true }
                    else btns.firstOrNull { hypot(x - it.x, y - it.y) < it.r * 1.35f }?.let { b ->
                        used = true
                        if (b.key == -1) openMenu() else { owner[id] = b; press(b, true) }
                    }
                }
                MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) if (e.getPointerId(i) == dirId) { dir(e.getX(i), e.getY(i)); used = true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    val ids = if (e.actionMasked == MotionEvent.ACTION_CANCEL) (0 until e.pointerCount).map { e.getPointerId(it) } else listOf(e.getPointerId(e.actionIndex))
                    for (id in ids) {
                        if (id == dirId) { dirId = -1; dir(dx, dy); used = true }
                        owner.remove(id)?.let { press(it, false); used = true }
                    }
                }
            }
            if (used) invalidate()
            return used || owner.isNotEmpty() || dirId >= 0          // a touch elsewhere goes to the game (the DS and 3DS touch screen)
        }
    }

    /** always there, top right: opens the menu (no need for the Back gesture) */
    private fun addMenuButton() {
        val b = TextView(this).apply {
            text = "\u2261"; textSize = 20f; setTextColor(0xE6FFFFFF.toInt()); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x661C1F27) }
            setOnClickListener { openMenu() }
        }
        val px = (40 * resources.displayMetrics.density).toInt(); val m = (10 * resources.displayMetrics.density).toInt()
        root.addView(b, FrameLayout.LayoutParams(px, px, Gravity.TOP or Gravity.END).apply { setMargins(m, m, m, m) })
        menuButton = b
    }
    private var menuButton: View? = null
    // the game's speed, small in the top-left corner (game menu > Show speed): frames per second, and how close that is to full speed
    private var speedLabel: TextView? = null
    private var lastStep: Pair<Float, Float>? = null
    // ---------- reading the game (GameWatch): every 2 seconds, and Discord is told only when the line changes ----------
    private var watch: GameWatch? = null
    private var statRec: GameStats.Recorder? = null
    private var watchLast: Pair<String?, String?>? = null
    /** a race just ended: onto the race board, "New best" if it was, and to the launcher (open challenges on that course) */
    private var detailLogs = 0; private var tickErr = false
    private fun raceDone(r: GameWatch.Race) {
        try { CrashLog.note(this, "Race finished: ${r.course}, place ${r.place}, time ${r.timeMs?.let { Races.fmt(it) }}, laps ${r.laps?.size ?: 0}${if (Races.on) "" else " (not saved: Save game records is off)"}") } catch (_: Throwable) { }
        if (!Races.on) return
        val key = sys + ":" + gameName.lowercase().filter { it.isLetterOrDigit() }
        val prev = r.timeMs?.let { Races.best(this, key, r.course) }
        Races.add(this, Races.Entry(key, gameName, r.course, r.place, r.timeMs, r.mode, net != null, System.currentTimeMillis(), r.laps))
        val t = r.timeMs
        if (t != null && (prev == null || t < prev))
            note(if (prev == null) "First time on ${r.course}: ${Races.fmt(t)}" else "New best on ${r.course}: ${Races.fmt(t)}, ${"%.1f".format((prev - t) / 1000.0)} s faster")
        if (t != null) try { sendBroadcast(Intent(Races.DONE).setPackage(packageName).putExtra("sys", sys).putExtra("name", gameName).putExtra("course", r.course).putExtra("ms", t)) } catch (_: Exception) { }
    }
    /** Discord's two lines kept even: a short top line over a long second one (“Koopa Village” over four things) shares them out,
     *  the second line's first things moving up while it has more than the top */
    private fun balance(d: Pair<String?, String?>): Pair<String?, String?> {
        val sep = " \u00B7 "
        val top = d.first?.split(sep)?.toMutableList() ?: return d
        val bot = d.second?.split(sep)?.toMutableList() ?: return d
        while (bot.size >= 3 && bot.size > top.size) top.add(bot.removeAt(0))
        return top.joinToString(sep) to bot.joinToString(sep)
    }
    private fun watchRegions(w: GameWatch) = try {
        if (w.mapped) LibretroDroid.memWatchMapped(w.offsets, w.lengths) else LibretroDroid.memWatch(w.offsets, w.lengths)
    } catch (_: Throwable) { }
    private val watchTick = object : Runnable { override fun run() {
        val w = watch ?: return
        if (!paused && menu == null) try {          // (a Link guest too: reading memory changes nothing in the game)
            val snap = LibretroDroid.memSnapshot()
            w.stat = null
            val d = if (snap != null) w.describe(snap) else null
            statRec?.look(d?.first, w.stat, d?.second)          // (the Stats page: time in each place, deaths, counters)
            if (w.changed) { w.changed = false; watchRegions(w) }          // (it followed a pointer: other bytes from now on)
            w.finished?.let { r -> w.finished = null; raceDone(r) }
            if (snap == null || d == null) { if (detailLogs < 12) { detailLogs++; CrashLog.note(this@PlayActivity, "Game details: nothing (snapshot ${snap?.size ?: -1} bytes)") } }
            else if (d != watchLast && detailLogs < 15) { detailLogs++; CrashLog.note(this@PlayActivity, "Game details: ${d.first} | ${d.second}") }
            if (d != null && d != watchLast) {
                watchLast = d
                val b = balance(d); sendBroadcast(Intent(DiscordPresence.DETAILS).setPackage(packageName).putExtra("details", b.first).putExtra("state", b.second))
            }
        } catch (e: Throwable) { if (!tickErr) { tickErr = true; try { CrashLog.note(this@PlayActivity, "Game details failed: $e") } catch (_: Throwable) { } } }
        ui.postDelayed(this, 500)          // (twice a second: level clear times to about half a second; Discord is still only told when its line changes)
    } }          // the emulator's own time per frame (average, slowest), for the overlay
    private fun showSpeed(on: Boolean) {
        speedLabel?.let { root.removeView(it) }; speedLabel = null
        if (!on) return
        val d = resources.displayMetrics.density
        val t = TextView(this).apply {
            textSize = 12f; setTextColor(0xF2FFFFFF.toInt()); text = "\u2026"
            setPadding((8 * d).toInt(), (3 * d).toInt(), (8 * d).toInt(), (3 * d).toInt())
            background = GradientDrawable().apply { cornerRadius = 6 * d; setColor(0x991C1F27.toInt()) }
            isClickable = false; isFocusable = false
        }
        val m = (10 * d).toInt()
        root.addView(t, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m, m, m, m) })
        speedLabel = t
    }

    // ---------- the menu ----------
    private fun pauseEmu() { if (paused) return; paused = true; try { LibretroDroid.pause() } catch (_: Throwable) { }; retro?.onPause(); tellPaused(true) }
    private fun resumeEmu() { if (!paused) return; paused = false; retro?.onResume(); try { LibretroDroid.resume() } catch (_: Throwable) { }; tellPaused(false) }
    // Discord: "Paused" (and its timer stopped at 0:00) while the game's paused; ArmPlay's main process says so
    private fun tellPaused(p: Boolean) = try { sendBroadcast(Intent(DiscordPresence.PAUSE).setPackage(packageName).putExtra("paused", p)) } catch (_: Exception) { }
    private fun openMenu() {
        if (menu != null || retro == null) return
        menuItems = listOf<Pair<String, () -> Unit>>("Resume" to { closeMenu() }) +
            slotNums().map { n -> "\u0000T$n" to { selectSlot(n) } } +          // looking at a slot: the buttons under it are for that slot (nothing loads until Load)
            listOf(
                "\u0000LB" to { loadSlot(slot) },
                "\u0000SB" to { saveSlot(slot) },
                "\u0000Q" to { helpAnchor?.let { showHelp(it) }; Unit },
                "\u0000A" to { Prefs.p.edit().putBoolean("autoResume", !Prefs.p.getBoolean("autoResume", true)).apply(); if (!Prefs.p.getBoolean("autoResume", true)) resumeFile.delete(); paintMenu() },
                "Start over" to { if (!netBusy()) { try { resumeFile.delete(); retro!!.reset(false) } catch (_: Throwable) { }; closeMenu(); note("Back to the start (your in-game saves are kept)") } },
                "Touch controls" to {
                    if (touch != null) { root.removeView(touch); touch = null } else touch = TouchPad(this).also { root.addView(it, if (mini) 2 else 1, FrameLayout.LayoutParams(-1, -1)) }
                    if (mini) setMiniOpen(miniOpen)
                    closeMenu() },
                "Controls" to { openControls() },
                "Advanced settings" to { if (!netBusy()) openAdvanced() },
            ) + netMenu() + (if (sys in TWO_PLAYER && net == null) listOf((if (swapP12) "Your controls: Player 2" else "Your controls: Player 1") to {
                releaseAll(); swapP12 = !swapP12; closeMenu(); note(if (swapP12) "You're Player 2 now" else "You're Player 1 again") }) else emptyList()) +
            (if (mini) listOf("Screens: " + layoutName(dsLayout) to { closeMenu(); nextLayout() }) else emptyList()) +
            (if (resKey != null) listOf("Resolution: " + resName(resNow()) to { pickRes() }) else emptyList()) +
            (if (sys == "ds" || sys == "3ds") listOf((if (Prefs.p.getBoolean("dualScreen", true)) "Top screen on a TV (when connected): on" else "Top screen on a TV (when connected): off") to {
                Prefs.p.edit().putBoolean("dualScreen", !Prefs.p.getBoolean("dualScreen", true)).apply(); closeMenu(); note("From the next game you start") }) else emptyList()) +
            listOf("Quit" to { quit(toArmPlay = true) })
        val dens = resources.displayMetrics.density
        fun dp(v: Float) = (v * dens).toInt()
        val views = HashMap<String, View>()
        // each option on the left with its icon in front (Quit in soft red)
        fun textRow(label: String) = IconRow(this, when (label) { "Resume" -> 0; "Start over" -> 1; "Touch controls" -> 2; "Controls" -> 2; "Quit" -> 4; "Advanced settings" -> 5; else -> if (label.startsWith("Your controls")) 2 else 3 }).apply {
            text = label; setTextColor(if (label == "Quit") 0xFFFF8A8A.toInt() else Color.WHITE); textSize = 16f
            setPadding(dp(40f), dp(11f), dp(10f), dp(11f)); maxLines = 2
        }
        // two columns: the options on the left, Save states on the right
        val m = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(dp(18f), dp(16f), dp(18f), dp(16f))
            background = GradientDrawable().apply { setColor(0xF01C1F27.toInt()); cornerRadius = 40f }
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(this).apply { text = gameName; setTextColor(0xA6FFFFFF.toInt()); textSize = 13f; setPadding(dp(8f), dp(2f), dp(8f), dp(6f)); maxLines = 2 })
        views["Resume"] = textRow("Resume").also { left.addView(it) }
        // ---- the Save states section ----
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14f), dp(12f), dp(14f), dp(14f))
            background = GradientDrawable().apply { setColor(0x12FFFFFF); cornerRadius = 30f }
            addView(TextView(this@PlayActivity).apply { text = "SAVE STATES"; letterSpacing = 0.1f; setTextColor(0x8CFFFFFF.toInt()); textSize = 11f; setPadding(dp(4f), 0, dp(4f), dp(8f)) })
        }
        // three slots side by side: a picture, the name, how long ago. Tap one to pick it (and go to it); hold one to delete it
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (n in slotNums()) {
            val tile = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(5f), dp(5f), dp(5f), dp(6f)) }
            val pic = android.widget.ImageView(this).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; clipToOutline = true
                outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            }
            thumbs[n] = pic
            tile.addView(pic, LinearLayout.LayoutParams(-1, dp(78f)))
            tile.addView(TextView(this).apply { text = slotName(n); setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD); gravity = Gravity.CENTER; setPadding(0, dp(6f), 0, 0) })
            tile.addView(TextView(this).apply { setTextColor(0x8CFFFFFF.toInt()); textSize = 11f; gravity = Gravity.CENTER; tag = "time" })
            tile.setOnClickListener { selectSlot(n); paintMenu() }
            tile.setOnLongClickListener { deleteSlot(n); true }
            views["\u0000T$n"] = tile
            tiles.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(5f), dp(5f), dp(5f), 0) })
        }
        card.addView(tiles)
        // two big buttons for the picked slot
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10f), 0, 0) }
        for ((k, icon) in listOf("\u0000SB" to 1, "\u0000LB" to 0)) {          // Save on the left, Load on the right
            val b = IconText(this, icon).apply { setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD); gravity = Gravity.CENTER; setPadding(dp(26f), dp(13f), dp(10f), dp(13f)) }
            views[k] = b
            bar.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(5f), 0, dp(5f), 0) })
        }
        card.addView(bar)
        // "Where I left off" with its ? and its switch, together in one pill
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(7f), dp(7f), dp(9f), dp(7f))
            background = GradientDrawable().apply { setColor(0x14FFFFFF); cornerRadius = 999f }
        }
        // the words and the ? are one thing to pick: it opens the note
        val help = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(9f), dp(2f), dp(2f), dp(2f)) }
        help.addView(TextView(this).apply { text = "Where I left off"; setTextColor(Color.WHITE); textSize = 14f })
        help.addView(HelpDot(this), LinearLayout.LayoutParams(dp(22f), dp(26f)))
        views["\u0000Q"] = help
        pill.addView(help)
        helpAnchor = pill
        val sw = Switch(this)
        views["\u0000A"] = sw
        pill.addView(sw, LinearLayout.LayoutParams(dp(40f), dp(24f)).apply { leftMargin = dp(10f) })
        card.addView(LinearLayout(this).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(12f), 0, 0); addView(pill) })
        // the options between Resume and Quit scroll inside the column when there are more than fit beside the save states (DS / 3DS have
        // several extra): the column is only as tall as the save-state card, and the rest were cut off
        val opts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (r in menuItems) if (!r.first.startsWith("\u0000") && r.first != "Resume" && r.first != "Quit") views[r.first] = textRow(r.first).also { opts.addView(it) }
        val optScroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = true; overScrollMode = View.OVER_SCROLL_NEVER; isFillViewport = false
            setOnScrollChangeListener { _, _, _, _, _ -> menu?.invalidate() }          // (the controller highlight moves with the rows)
            addView(opts)
        }
        left.addView(optScroll, LinearLayout.LayoutParams(-1, 0, 1f))          // Quit on its own at the bottom
        views["Quit"] = textRow("Quit").also { left.addView(it) }
        m.addView(left, LinearLayout.LayoutParams(0, -1, 0.32f))
        m.addView(card, LinearLayout.LayoutParams(0, -2, 0.68f).apply { leftMargin = dp(8f) })
        rowViews.clear(); for (r in menuItems) rowViews.add(views[r.first]!!)
        m.foreground = HiLayer(m)          // the controller ring (and the picked slot's white outline), drawn outside each thing
        for ((i, v) in rowViews.withIndex()) if (!menuItems[i].first.startsWith("\u0000T")) v.setOnClickListener { menuSel = i; pick() }
        menu = m; menuSel = 0
        slot = cur.takeIf { it > 0 } ?: 1          // start on the slot you're playing from
        padNav = hasPad()          // a controller connected: show where you are from the start
        refreshSlots()
        // the game dims behind it (a tap on the dimmed part goes back to the game)
        menuDim = View(this).apply { setBackgroundColor(0xA6000000.toInt()); alpha = 0f; setOnClickListener { closeMenu() } }
        root.addView(menuDim, FrameLayout.LayoutParams(-1, -1))
        // never touching the screen's edges: a gap all round, and if it's taller than that leaves, it scrolls inside the gap
        val mw = minOf(dp(780f), (resources.displayMetrics.widthPixels * 0.78f).toInt())
        val gap = dp(18f)
        val avail = root.height.takeIf { it > 0 }?.let { it - gap * 2 } ?: (resources.displayMetrics.heightPixels - gap * 2)
        m.measure(View.MeasureSpec.makeMeasureSpec(mw, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        // the rounded panel is the scrolling box itself (clipped to its corners), so the bottom is curved and padded even while it scrolls
        val panelBg = m.background; m.background = null
        m.setPadding(m.paddingLeft, m.paddingTop, m.paddingRight, dp(18f))
        m.measure(View.MeasureSpec.makeMeasureSpec(mw, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val box = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(m)
            background = panelBg; clipToOutline = true; outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        menuBox = box
        root.addView(box, FrameLayout.LayoutParams(mw, minOf(m.measuredHeight, avail), Gravity.CENTER))
        box.alpha = 0f; box.scaleX = 0.94f; box.scaleY = 0.94f
        // fade in on the next frame; the game pauses as the menu finishes appearing (asked a moment early: the pause itself takes a frame or two)
        val ease = android.view.animation.DecelerateInterpolator()
        box.post {
            menuDim?.animate()?.alpha(1f)?.setDuration(180)?.setInterpolator(ease)?.start()
            box.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(ease).start()
            box.postDelayed({ if (menu === m) grabThenPause() }, 150)
        }
    }
    private val rowViews = ArrayList<View>()
    private val thumbs = HashMap<Int, android.widget.ImageView>()
    private fun thumbFile(n: Int) = File(stateFileOf(n).path + ".png")
    /** the game's picture right now, taken just before it pauses for the menu (a paused game's screen can't be copied): it becomes the slot's picture if you save */
    private var menuShot: android.graphics.Bitmap? = null
    private fun grabThenPause() {
        val v = retro
        if (v == null || v.width == 0) { pauseEmu(); return }
        val bm = try { android.graphics.Bitmap.createBitmap(360, maxOf(1, 360 * v.height / maxOf(1, v.width)), android.graphics.Bitmap.Config.ARGB_8888) } catch (_: Throwable) { null }
        if (bm == null) { pauseEmu(); return }
        try {
            android.view.PixelCopy.request(v, bm, { r -> menuShot = if (r == android.view.PixelCopy.SUCCESS) bm else null; if (menu != null) pauseEmu() }, ui)
        } catch (_: Throwable) { pauseEmu() }
    }
    private fun selectSlot(n: Int) { if (slot != n) { slot = n; refreshSlots() } else paintMenu() }
    /** the slots' pictures, times and the buttons' words, as they are now */
    private fun refreshSlots() {
        for (n in slotNums()) {
            val tile = rowViews.getOrNull(menuItems.indexOfFirst { it.first == "\u0000T$n" }) as? LinearLayout ?: continue
            val has = stateFileOf(n).exists()
            thumbs[n]?.apply {
                background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = 22f; if (!has) setStroke(2, 0x4DFFFFFF, 10f, 7f) }
                setImageBitmap(if (has) thumbFile(n).takeIf { it.exists() }?.let { android.graphics.BitmapFactory.decodeFile(it.path) } else null)
            }
            (tile.findViewWithTag<TextView>("time"))?.text = slotInfo(n)
        }
        (rowViews.getOrNull(menuItems.indexOfFirst { it.first == "\u0000LB" }) as? TextView)?.apply { text = "Load " + slotName(slot).replaceFirstChar { it.lowercase() }; alpha = if (stateFileOf(slot).exists()) 1f else 0.4f }
        (rowViews.getOrNull(menuItems.indexOfFirst { it.first == "\u0000SB" }) as? TextView)?.text = if (slot == 4) "Save to the party copy" else "Save to slot $slot"
        paintMenu()
    }
    /** the ?: a short note that floats over the menu, centred over the pill (a tap anywhere puts it away) */
    private fun showHelp(anchor: View) {
        val dens = resources.displayMetrics.density
        val t = TextView(this).apply {
            text = "Automatically saves when you exit, separate from your 3 slots."; setTextColor(0xFF1C1F27.toInt()); textSize = 13f; gravity = Gravity.CENTER
            setPadding((14 * dens).toInt(), (10 * dens).toInt(), (14 * dens).toInt(), (10 * dens).toInt())
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = 22f }
        }
        val w = (240 * dens).toInt()
        t.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        // not a window that holds on to the controller: the next button, stick push or tap anywhere puts it away
        helpPop?.dismiss()
        val pw = android.widget.PopupWindow(t, w, t.measuredHeight, false).apply { elevation = 8 * dens; isTouchable = true }
        t.setOnClickListener { pw.dismiss() }
        helpPop = pw
        val loc = IntArray(2); anchor.getLocationInWindow(loc)
        pw.showAtLocation(root, Gravity.NO_GRAVITY, loc[0] + anchor.width / 2 - w / 2, loc[1] - t.measuredHeight - (8 * dens).toInt())
    }
    private var helpPop: android.widget.PopupWindow? = null
    private fun helpAway(): Boolean { val p = helpPop ?: return false; helpPop = null; if (!p.isShowing) return false; p.dismiss(); return true }
    private fun slotTime(f: File): String {
        val mm = (System.currentTimeMillis() - f.lastModified()) / 60_000
        fun x(k: Long, w: String) = "$k $w${if (k == 1L) "" else "s"} Ago"
        return when { mm < 1 -> "Just Now"; mm < 60 -> x(mm, "Minute"); mm < 60 * 24 -> x(mm / 60, "Hour"); else -> x(mm / 1440, "Day") }
    }
    /** save into slot n, with a picture of the game at that moment for its tile */
    private fun saveSlot(n: Int) {
        if (netHostIp != null && netBusy()) return          // (the host can save; a guest's slots are its own game's)
        val v = retro ?: return
        val ok = try { stateFileOf(n).writeBytes(v.serializeState(false)); stamp(stateFileOf(n)); true } catch (_: Throwable) { false }
        if (ok) try { val m = File(stateFileOf(n).path + ".party"); if (borrowed || n == 4) m.createNewFile() else m.delete() } catch (_: Exception) { }          // (a save made from a friend's game stays marked as one)
        val shot = menuShot
        if (ok && shot != null) { val f = thumbFile(n); Thread { try { f.outputStream().use { o -> shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, o) } } catch (_: Exception) { } }.start() }
        if (ok) cur = n
        closeMenu(); note(if (ok) "Saved to slot $n" else "Couldn’t save a state")
    }
    private fun loadSlot(n: Int) {
        if (net?.connected == true && netHostIp != null) { note("Only the host can change the save while you\u2019re linked up"); return }
        if (net?.connected == true && n == 4) { note("Not the party copy while you\u2019re linked up"); return }
        val f = stateFileOf(n)
        if (!f.exists()) { note("Slot $n is empty"); return }
        val ok = try { retro!!.unserializeState(f.readBytes(), false) } catch (_: Throwable) { false }
        if (ok) { cur = n; borrowed = n == 4 || File(f.path + ".party").exists()
            if (borrowed) note("Playing the party copy: its saves stay with it, yours aren\u2019t touched")
            net?.takeIf { it.connected }?.let { nn -> nn.shareNow(); note("Everyone\u2019s playing your slot $n now") } }          // (host, linked: everyone switches to this save, together)
        val older = if (ok) null else olderMaker(f)
        closeMenu()
        if (older != null) olderStateDialog(older, "slot $n") else note(if (ok) "Loaded slot $n" else "Couldn’t load slot $n")
    }
    private fun loadResume() {
        if (!resumeFile.exists()) { note("Nothing saved there yet"); return }
        val ok = try { retro!!.unserializeState(resumeFile.readBytes(), false) } catch (_: Throwable) { false }
        closeMenu(); note(if (ok) "Back where you left off" else "Couldn’t go back there")
    }
    /** Delete Slot N (hold its tile, or Y on a controller): asked twice, and the second Delete only works after a moment */
    private fun deleteSlot(n: Int) {
        val f = stateFileOf(n)
        if (!f.exists()) { note("Slot $n is already empty"); return }
        android.app.AlertDialog.Builder(this).setTitle("Delete Slot $n?").setMessage("Saved ${slotInfo(n).lowercase()}. This save state will be gone.")
            .setNegativeButton("Keep it", null)
            .setPositiveButton("Delete") { _, _ ->
                val d2 = android.app.AlertDialog.Builder(this).setTitle("Last check").setMessage("Delete Slot $n for good? This can’t be undone.")
                    .setNegativeButton("No, keep it", null)
                    .setPositiveButton("Delete for good") { _, _ -> f.delete(); thumbFile(n).delete(); note("Slot $n deleted"); refreshSlots() }
                    .create()
                d2.setOnShowListener { val b = d2.getButton(android.app.AlertDialog.BUTTON_POSITIVE); b.isEnabled = false; b.postDelayed({ b.isEnabled = true }, 1500) }
                d2.show()
            }.show()
    }
    /** a big button's word with its icon drawn in front of it (0: a play arrow, 1: a disk) */
    private class IconText(c: Context, val kind: Int) : TextView(c) {
        private val pt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            val tw = paint.measureText(text.toString()); val s = textSize
            val cx = (width + paddingLeft - paddingRight) / 2f - tw / 2f - s * 0.85f; val cy = height / 2f
            if (kind == 0) { pt.style = Paint.Style.FILL; val r = s * 0.36f
                c.drawPath(android.graphics.Path().apply { moveTo(cx - r * 0.6f, cy - r); lineTo(cx + r * 0.9f, cy); lineTo(cx - r * 0.6f, cy + r); close() }, pt) }
            else { pt.style = Paint.Style.STROKE; pt.strokeWidth = s * 0.11f; val r = s * 0.4f
                c.drawRoundRect(cx - r, cy - r, cx + r, cy + r, s * 0.08f, s * 0.08f, pt)
                c.drawRect(cx - r * 0.45f, cy - r, cx + r * 0.4f, cy - r * 0.35f, pt); c.drawRect(cx - r * 0.5f, cy + r * 0.15f, cx + r * 0.5f, cy + r, pt) }
        }
    }
    /** the little ? at the top right of "left off": a small white dot with a bold ?, inside a larger area that takes the tap */
    private class HelpDot(c: Context) : View(c) {
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val tx = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1C1F27.toInt(); textAlign = Paint.Align.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD; style = Paint.Style.FILL_AND_STROKE }
        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density; val r = 5.5f * d
            val cx = r + 4f * d; val cy = height / 2f - 2.5f * d          // raised, like a footnote mark
            c.drawCircle(cx, cy, r, bg)
            tx.textSize = r * 1.45f; tx.strokeWidth = r * 0.12f
            c.drawText("?", cx, cy + tx.textSize * 0.36f, tx)
        }
    }
    private var helpAnchor: View? = null
    /** a controller is in use: the highlight shows (the same purple-to-blue outline as the rest of ArmPlay); with touch, no highlight at all */
    private var padNav = false
    /** a fill (or none) with, when it's the one picked by the controller, ArmPlay's purple-to-blue outline */
    private class Ring(val fill: Int, val rad: Float, val ring: Boolean, val ringW: Float, val plainStroke: Int = 0) : android.graphics.drawable.Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(c: Canvas) {
            val b = RectF(bounds); val r = minOf(rad, minOf(b.width(), b.height()) / 2f)
            if (fill != 0) { p.style = Paint.Style.FILL; p.shader = null; p.color = fill; c.drawRoundRect(b, r, r, p) }
            if (ring || plainStroke != 0) {
                p.style = Paint.Style.STROKE; p.strokeWidth = ringW; val i = ringW / 2; b.inset(i, i)
                if (ring) { p.shader = android.graphics.LinearGradient(0f, b.top, 0f, b.bottom, 0xFF7C5CFF.toInt(), 0xFF3AB7FF.toInt(), android.graphics.Shader.TileMode.CLAMP) }
                else { p.shader = null; p.color = plainStroke }
                c.drawRoundRect(b, maxOf(0f, r - i), maxOf(0f, r - i), p)
            }
        }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(f: android.graphics.ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }
    /** the on / off switch */
    private class Switch(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val on = Prefs.p.getBoolean("autoResume", true); val h = height.toFloat(); val w = width.toFloat()
            p.color = if (on) 0xFF3D7BFF.toInt() else 0x4DFFFFFF; c.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, p)
            p.color = Color.WHITE; val r = h / 2 - h * 0.09f; c.drawCircle(if (on) w - h / 2 else h / 2, h / 2, r, p)
        }
    }
    // controller: up / down within a side; right goes from the options to the slots, left from the start of a line back to the options
    // ---------- Advanced settings: this console's emulator options (kept for every game on the console) ----------
    private var adv: View? = null; private var advRows = ArrayList<Pair<TextView, () -> Unit>>(); private var advSel = 0; private var advOpts: List<com.swordfish.libretrodroid.Variable> = emptyList()
    private fun optsFile() = File(filesDir, "coreopts_${core.name}.txt")
    /** the options you changed for this core ("key=value" lines), put back each time the core starts */
    fun savedOpts(): Map<String, String> = try { optsFile().readLines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap() } catch (_: Exception) { emptyMap() }
    private fun saveOpt(k: String, v: String) { val m = savedOpts().toMutableMap(); m[k] = v; try { optsFile().writeText(m.entries.joinToString("\n") { "${it.key}=${it.value}" }) } catch (_: Exception) { } }
    // ---------- the emulator's settings (game menu > Advanced settings) ----------
    // Sections down the left (Picture, Speed, Controls, Sound, Changed, and Expert for everything else), tiles on the right, each a plain
    // name, a line about it and its value. "Just this game" or "All <system> games" at the top. The controller: up / down through the
    // tiles, left / right or A change the one you're on, L1 / R1 the section, Y this game / every game, X puts the one you're on back
    private var advCat = 0
    private var advGame = true
    private val rowReset = HashMap<TextView, () -> Unit>()
    private fun openAdvanced(cat: Int = advCat) {
        val v = retro ?: return
        val raw = try { v.getVariables().toList() } catch (_: Throwable) { emptyList() }
        try { EmuOpts.saveCatalog(filesDir, core.name, raw.map { (it.key ?: "") to (it.description ?: "") }) } catch (_: Throwable) { }
        advOpts = raw.filter { (it.description ?: "").contains(';') && it.key !in OWN_MENU }
        val opts = EmuOpts.sorted(core.name, advOpts.mapNotNull { EmuOpts.parse(it.key ?: "", it.description ?: "") })
        val sysF = EmuOpts.systemFile(filesDir, core.name); val gameF = EmuOpts.gameFile(filesDir, core.name, ctlKey())
        val armDefaults = Cores.variables(core).associate { (it.key ?: "") to (it.value ?: "") }
        fun base(o: EmuOpts.Opt) = armDefaults[o.key] ?: o.choices.first()
        fun changed(o: EmuOpts.Opt): Boolean = if (advGame) EmuOpts.read(gameF).containsKey(o.key) else EmuOpts.read(sysF)[o.key]?.let { it != base(o) } == true
        val sysName = Systems.byId(sys)?.name ?: ""
        // the sections that have something in them
        val special = HashMap<String, Int>()          // ArmPlay's own rows in a section
        if (sys == "n64" && n64Code != null) special["Picture"] = 3
        if (sys in TWO_BUTTON) special["Controls"] = 1
        if (coreVer != Cores.version(this)) special[EmuOpts.EXPERT] = 1
        val cats = (EmuOpts.CATS.filter { c -> opts.any { EmuOpts.section(core.name, it) == c } || special.containsKey(c) } + "Changed" + EmuOpts.EXPERT)
        advCat = ((cat % cats.size) + cats.size) % cats.size
        val here = cats[advCat]

        val dens = resources.displayMetrics.density; fun dp(x: Float) = (x * dens).toInt()
        closeAdvancedView()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            background = GradientDrawable().apply { setColor(0xF71C1F27.toInt()); cornerRadius = 40f }
        }
        // left: the sections
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(this).apply { text = "$sysName settings"; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(dp(6f), 0, dp(6f), dp(8f)) })
        for ((i, c) in cats.withIndex()) {
            val n = when (c) { "Changed" -> opts.count { changed(it) }; EmuOpts.EXPERT -> opts.count { EmuOpts.section(core.name, it) == EmuOpts.EXPERT }; else -> -1 }
            left.addView(TextView(this).apply {
                text = if (n >= 0) "$c · $n" else c; textSize = 14f; setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
                setTextColor(if (i == advCat) 0xFF8FB4FF.toInt() else 0xB3FFFFFF.toInt())
                if (i == advCat) background = GradientDrawable().apply { setColor(0x268FB4FF); cornerRadius = 999f }
                setOnClickListener { openAdvanced(i) }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2f) })
        }
        left.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        left.addView(TextView(this).apply { text = "Back"; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = GradientDrawable().apply { setColor(0x29FFFFFF); cornerRadius = 999f }; setOnClickListener { closeAdvanced() } })
        panel.addView(left, LinearLayout.LayoutParams(dp(150f), -1))
        // right: this game / every game, then the tiles
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14f), 0, 0, 0) }
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((g, label) in listOf(true to "Just this game", false to "All $sysName games")) chips.addView(TextView(this).apply {
            text = label; textSize = 12.5f; setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
            setTextColor(if (advGame == g) 0xFF8FB4FF.toInt() else 0xB3FFFFFF.toInt())
            background = GradientDrawable().apply { setColor(if (advGame == g) 0x268FB4FF else 0x14FFFFFF); cornerRadius = 999f }
            setOnClickListener { if (advGame != g) { advGame = g; openAdvanced() } }
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6f) })
        right.addView(chips)
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        advRows.clear(); rowStep.clear(); rowReset.clear()
        val tiles = ArrayList<TextView>()
        fun tile(name: String, desc: String?, value: () -> String, mark: () -> String, step: (Int) -> Unit, reset: (() -> Unit)?) {
            val t = TextView(this).apply { textSize = 12.5f; setTextColor(0x99FFFFFF.toInt()); setPadding(dp(10f), dp(7f), dp(10f), dp(7f)); maxLines = 4
                background = GradientDrawable().apply { setColor(0x14FFFFFF); cornerRadius = dp(10f).toFloat() } }
            fun show() {
                val head = name + mark(); val mid = desc ?: ""; val vv = "‹ ${value()} ›"
                val all = head + (if (mid.isNotEmpty()) "\n$mid" else "") + "\n" + vv
                t.text = android.text.SpannableString(all).apply {
                    setSpan(android.text.style.ForegroundColorSpan(Color.WHITE), 0, head.length, 0)
                    setSpan(android.text.style.RelativeSizeSpan(1.12f), 0, head.length, 0)
                    setSpan(android.text.style.ForegroundColorSpan(0xFF8FB4FF.toInt()), all.length - vv.length, all.length, 0)
                }
            }
            show()
            val go = { d: Int -> step(d); show() }
            t.setOnClickListener { advSel = advRows.indexOfFirst { it.first === t }; paintAdv(); go(1) }
            advRows.add(t to { go(1) }); rowStep[t] = go
            if (reset != null) rowReset[t] = { reset(); show() }
            tiles.add(t)
        }
        // ArmPlay's own rows in this section
        if (here == "Picture" && sys == "n64" && n64Code != null) {
            tile("Trim black borders", "Bigger picture, never stretched", { if (borderTrim) "On" else "Off" }, { "" }, { _ ->
                borderTrim = !borderTrim
                if (borderTrim) { bordersApplied = null; borderLooks.clear(); borderNoted = false; n64Code?.let { c -> borders(c)?.let { applyBorders(it) } }; ui.removeCallbacks(borderTick); ui.postDelayed(borderTick, 500) } else { ui.removeCallbacks(borderTick); clearBorders() }
            }, null)
            tile("Follow screen changes", "The trim adjusts when a game's border changes (never in cutscenes)", { if (borderFollow) "On" else "Off" }, { "" }, { _ -> borderFollow = !borderFollow }, null)
            tile("Find this game’s border again", borders(n64Code!!)?.let { "Now: ${it[0]} top, ${it[1]} bottom, ${it[2]} left, ${it[3]} right" } ?: "Nothing trimmed for this game", { "Look again" }, { "" }, { _ ->
                android.app.AlertDialog.Builder(this).setTitle("Look for the border again?")
                    .setMessage("This game’s trim is undone and measured again as you play (a few seconds). Other games keep theirs")
                    .setNegativeButton("Keep it", null).setPositiveButton("Look again") { _, _ ->
                        n64Code?.let { c -> try { borderFile(c).delete() } catch (_: Exception) { } }
                        clearBorders(); borderLooks.clear(); borderNoted = false
                        if (borderTrim) { ui.removeCallbacks(borderTick); ui.postDelayed(borderTick, 500) }
                        closeAdvanced(); closeMenu()
                    }.show()
            }, null)
        }
        if (here == "Controls" && sys in TWO_BUTTON)
            tile("Run & jump buttons", "Which buttons run and jump", { if (comfy) "Y run, B jump" else "Original (B run, A jump)" }, { "" }, { _ ->
                val f = File(filesDir, "originalJump"); try { if (comfy) f.createNewFile() else f.delete() } catch (_: Exception) { }; readComfy() }, null)
        if (here == EmuOpts.EXPERT && coreVer != Cores.version(this))
            tile("Emulator version", "$coreVer (older, kept for your save states)", { "Use the newest" }, { "" }, { _ ->
                val d = android.app.AlertDialog.Builder(this).setTitle("Use the newest version?")
                    .setMessage("Save states made on the older version (including “Where I left off”) may not open on the newest one. They aren’t deleted, and in-game saves are kept.")
                    .setNegativeButton("Stay on the older one", null)
                    .setPositiveButton("Use the newest") { _, _ -> Cores.unpin(this, pinKey); closeAdvanced(); closeMenu(); restartGame("Opening on the newest version…") }.show()
                val b = d.getButton(android.app.AlertDialog.BUTTON_POSITIVE); b.isEnabled = false; ui.postDelayed({ b.isEnabled = true }, 1500)
            }, null)
        // the emulator's own settings in this section
        val shown = opts.filter { if (here == "Changed") changed(it) else EmuOpts.section(core.name, it) == here }
        for (o in shown) {
            fun sysV(): String? = EmuOpts.read(sysF)[o.key]
            fun gameV(): String? = EmuOpts.read(gameF)[o.key]
            fun cur(): String = (if (advGame) gameV() ?: sysV() else sysV()) ?: base(o)
            fun applyNow() { setVar(o.key, gameV() ?: sysV() ?: base(o)) }
            val desc = listOfNotNull(EmuOpts.desc(core.name, o), if (!advGame && gameV() != null) "This game has its own: ${EmuOpts.show(core.name, o, gameV()!!)}" else null).joinToString("\n").ifEmpty { null }
            tile(EmuOpts.name(core.name, o), desc, { EmuOpts.show(core.name, o, cur()) }, { (if (changed(o)) "  ●" else "") + (if (EmuOpts.restart(core.name, o)) "  ↻" else "") }, { d ->
                val c = o.choices; val nv = c[((c.indexOf(cur()).coerceAtLeast(0) + d) % c.size + c.size) % c.size]
                val fallback = if (advGame) sysV() ?: base(o) else base(o)
                EmuOpts.write(if (advGame) gameF else sysF, o.key, if (nv == fallback) null else nv)
                applyNow()
                if (EmuOpts.restart(core.name, o)) note("Changes the next time the game starts")
            }, { EmuOpts.write(if (advGame) gameF else sysF, o.key, null); applyNow() })
        }
        if (tiles.isEmpty()) grid.addView(TextView(this).apply {
            text = if (here == "Changed") "Nothing changed ${if (advGame) "for this game" else "for every $sysName game"} yet" else "Nothing here"
            setTextColor(0x99FFFFFF.toInt()); textSize = 13f; setPadding(dp(6f), dp(10f), dp(6f), dp(10f)) })
        for (i in tiles.indices step 2) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(tiles[i], LinearLayout.LayoutParams(0, -1, 1f).apply { rightMargin = dp(4f) })
            if (i + 1 < tiles.size) row.addView(tiles[i + 1], LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = dp(4f) }) else row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8f) })
        }
        val scroll = BounceScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; setPadding(0, dp(8f), 0, 0); clipToPadding = true; addView(grid) }          // (the gap under the chips stays as you scroll: the tiles are cut off below it, not at the chips)
        right.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        right.addView(TextView(this).apply { text = "● changed  ·  ↻ after a restart  ·  X puts it back  ·  L1 / R1 sections  ·  Y this game / all"
            setTextColor(0x80FFFFFF.toInt()); textSize = 11f; setPadding(dp(2f), dp(6f), 0, 0) })
        panel.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        val gap = dp(14f)
        val mw = minOf(dp(860f), resources.displayMetrics.widthPixels - gap * 2)
        val mh = (root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) - gap * 2
        root.addView(panel, FrameLayout.LayoutParams(mw, mh, Gravity.CENTER))
        (menuBox ?: menu)?.visibility = View.INVISIBLE
        adv = panel; advSel = 0; advCatOpen = true; paintAdv()
    }
    private fun closeAdvancedView() { adv?.let { root.removeView(it) }; adv = null }
    private val rowStep = HashMap<TextView, (Int) -> Unit>()
    private fun paintAdv() {
        val d = resources.displayMetrics.density; val w = 3f * d
        for ((i, r) in advRows.withIndex()) {
            val on = i == advSel && padNav
            r.first.background = if (advCatOpen) {          // (the settings page's tiles keep their own card, the ring goes round it)
                val bg = GradientDrawable().apply { setColor(if (on) 0x26FFFFFF else 0x14FFFFFF); cornerRadius = 10f * d }
                if (on) android.graphics.drawable.LayerDrawable(arrayOf(bg, Ring(0, 22f, true, w))) else bg
            } else if (on) Ring(0, 22f, true, w) else null
        }
    }
    /** a short list to pick one from (over the game menu, like Advanced settings): the controller moves through it, A or a tap picks */
    private fun openPicker(title: String, choices: List<String>, cur: Int, pick: (Int) -> Unit) {
        val dens = resources.displayMetrics.density; fun dp(x: Float) = (x * dens).toInt()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18f), dp(16f), dp(18f), dp(18f)) }
        list.addView(TextView(this).apply { text = title; setTextColor(Color.WHITE); textSize = 17f; setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(dp(6f), 0, dp(6f), dp(10f)) })
        advRows.clear(); rowStep.clear()
        for ((i, c) in choices.withIndex()) {
            val row = TextView(this).apply {
                textSize = 15f; setPadding(dp(10f), dp(11f), dp(10f), dp(11f))
                text = (if (i == cur) "\u2713  " else "     ") + c
                setTextColor(if (i == cur) 0xFF8FB4FF.toInt() else Color.WHITE)
            }
            val go = { closeAdvanced(); pick(i) }
            row.setOnClickListener { go() }
            advRows.add(row to { go() }); rowStep[row] = { d -> if (d > 0) go() }
            list.addView(row)
        }
        list.addView(TextView(this).apply { text = "Back"; textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(dp(10f), dp(11f), dp(10f), dp(11f))
            background = GradientDrawable().apply { setColor(0x29FFFFFF); cornerRadius = 999f }; setOnClickListener { closeAdvanced() } }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) })
        val box = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(list)
            background = GradientDrawable().apply { setColor(0xF71C1F27.toInt()); cornerRadius = 40f }; clipToOutline = true; outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        val mw = minOf(dp(420f), (resources.displayMetrics.widthPixels * 0.6f).toInt())
        list.measure(View.MeasureSpec.makeMeasureSpec(mw, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val avail = (root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) - dp(36f)
        root.addView(box, FrameLayout.LayoutParams(mw, minOf(list.measuredHeight, avail), Gravity.CENTER))
        (menuBox ?: menu)?.visibility = View.INVISIBLE
        adv = box; advSel = cur.coerceIn(0, choices.size - 1); paintAdv()
    }
    /** the highlight in the emulator's settings, one row up or down, kept in view */
    private fun advMove(d: Int) {
        if (advRows.isEmpty()) return
        padNav = true
        advSel = (advSel + d).coerceIn(0, advRows.size - 1); paintAdv()
        advRows.getOrNull(advSel)?.first?.let { r -> r.post { r.requestRectangleOnScreen(android.graphics.Rect(0, -r.height / 2, r.width, r.height + r.height / 2), false) } }
    }
    private fun closeAdvanced() { adv?.let { root.removeView(it) }; adv = null; rowStep.clear(); rowReset.clear(); advCatOpen = false; (menuBox ?: menu)?.visibility = View.VISIBLE }
    private var advCatOpen = false          // (the settings page is open, not one of the short pick lists that share its keys)
    private fun leftKeys() = menuItems.map { it.first }.filter { !it.startsWith("\u0000") }
    private fun rightLines() = listOf(slotNums().map { "\u0000T$it" }, listOf("\u0000SB", "\u0000LB"), listOf("\u0000Q", "\u0000A"))
    private fun idx(k: String) = menuItems.indexOfFirst { it.first == k }
    private var lastLeft = "Resume"
    private fun menuStepX(d: Int) {
        val k = menuItems.getOrNull(menuSel)?.first ?: return
        if (!k.startsWith("\u0000")) { if (d > 0) { lastLeft = k; menuSel = idx("\u0000T$slot") } }
        else {
            val line = rightLines().first { k in it }; val j = line.indexOf(k) + d
            if (j < 0) menuSel = idx(lastLeft)
            else if (j < line.size) { menuSel = idx(line[j]); if (line[j].startsWith("\u0000T")) selectSlot(line[j].last() - '0') }          // the buttons follow the slot you're on (nothing loads)
        }
        paintMenu()
    }
    private fun menuStepY(d: Int) {
        val k = menuItems.getOrNull(menuSel)?.first ?: return
        if (!k.startsWith("\u0000")) { val l = leftKeys(); menuSel = idx(l[((l.indexOf(k) + d) % l.size + l.size) % l.size]) }
        else {
            val ls = rightLines(); val li = ls.indexOfFirst { k in it }; val pos = ls[li].indexOf(k)
            val to = ls[((li + d) % ls.size + ls.size) % ls.size]
            menuSel = idx(if (to.size == 3) to[slot - 1] else to[minOf(pos, to.size - 1)])
        }
        paintMenu()
    }
    /** an option on the left: its icon drawn in front of the words (play, start over, the A B X Y buttons, two screens, power) */
    private class IconRow(c: Context, val kind: Int) : TextView(c) {
        private val pt = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            val s = textSize; val cx = paddingLeft / 2f + s * 0.15f; val cy = height / 2f; val r = s * 0.42f
            pt.color = currentTextColor; pt.strokeWidth = s * 0.09f; pt.style = Paint.Style.STROKE
            when (kind) {
                0 -> { pt.style = Paint.Style.FILL; c.drawPath(android.graphics.Path().apply { moveTo(cx - r * 0.55f, cy - r * 0.8f); lineTo(cx + r * 0.8f, cy); lineTo(cx - r * 0.55f, cy + r * 0.8f); close() }, pt) }
                1 -> { val o = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r); c.drawArc(o, -60f, 300f, false, pt)
                    pt.style = Paint.Style.FILL; val ax = cx + r * 0.5f; val ay = cy - r * 0.87f
                    c.drawPath(android.graphics.Path().apply { moveTo(ax + r * 0.45f, ay - r * 0.05f); lineTo(ax - r * 0.1f, ay - r * 0.45f); lineTo(ax - r * 0.05f, ay + r * 0.35f); close() }, pt) }
                2 -> { val q = r * 0.62f; val br = r * 0.34f
                    c.drawCircle(cx, cy - q, br, pt); c.drawCircle(cx - q, cy, br, pt); c.drawCircle(cx + q, cy, br, pt); c.drawCircle(cx, cy + q, br, pt) }
                3 -> { c.drawRect(cx - r, cy - r * 0.75f, cx + r * 0.15f, cy + r * 0.1f, pt); c.drawRect(cx - r * 0.15f, cy - r * 0.1f, cx + r, cy + r * 0.75f, pt) }
                5 -> { for ((k, at) in listOf(-0.6f to -0.35f, 0f to 0.45f, 0.6f to -0.1f)) { val y = cy + k * r; c.drawLine(cx - r, y, cx + r, y, pt); pt.style = Paint.Style.FILL; c.drawCircle(cx + at * r, y, r * 0.22f, pt); pt.style = Paint.Style.STROKE } }
                else -> { val o = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r); c.drawArc(o, -55f, 290f, false, pt); c.drawLine(cx, cy - r * 1.15f, cx, cy - r * 0.15f, pt) }
            }
        }
    }
    private fun paintMenu() {
        if (menu == null) return
        if (padNav) rowViews.getOrNull(menuSel)?.let { v -> if (v.height > 0) v.requestRectangleOnScreen(android.graphics.Rect(0, 0, v.width, v.height), false) }
        val d = resources.displayMetrics.density; val w = 3f * d; val pill = 999f
        for ((i, v) in rowViews.withIndex()) {
            val f = padNav && i == menuSel; val k = menuItems.getOrNull(i)?.first ?: ""
            v.background = when {
                k.startsWith("\u0000T") -> Ring(if (k.last() - '0' == cur) 0x403D7BFF else 0x0AFFFFFF, 26f, false, w)          // tinted blue (with its white outline) only when it's the slot you're playing from
                k == "\u0000LB" -> Ring(0x29FFFFFF, pill, false, w)
                k == "\u0000SB" -> Ring(0xFF3D7BFF.toInt(), pill, false, w)
                else -> null
            }
            if (k == "\u0000A") v.invalidate()
        }
        menu?.invalidate()
    }
    /** draws over the whole panel: an oval just outside the thing the controller is on (purple to blue), and a white one just outside the slot you're playing from (none if you have no saves).
     *  When both are on the same slot, the purple-blue one sits on top of the white. Left-side options get theirs at their own edge (they have room inside) */
    private inner class HiLayer(val m: android.view.ViewGroup) : android.graphics.drawable.Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private fun rectOf(v: View, out: Float): RectF? {
            if (v.width == 0) return null
            val r = android.graphics.Rect(0, 0, v.width, v.height)
            try { m.offsetDescendantRectToMyCoords(v, r) } catch (_: Exception) { return null }
            return RectF(r).apply { inset(-out, -out) }
        }
        private fun ring(c: Canvas, b: RectF, rad: Float, gradient: Boolean) {
            val d = resources.displayMetrics.density; p.strokeWidth = 2.5f * d
            if (gradient) p.shader = android.graphics.LinearGradient(0f, b.top, 0f, b.bottom, 0xFF7C5CFF.toInt(), 0xFF3AB7FF.toInt(), android.graphics.Shader.TileMode.CLAMP)
            else { p.shader = null; p.color = Color.WHITE }
            val i = p.strokeWidth / 2; val bb = RectF(b).apply { inset(i, i) }; val r = minOf(rad, minOf(bb.width(), bb.height()) / 2f)
            c.drawRoundRect(bb, r, r, p)
        }
        override fun draw(c: Canvas) {
            if (menu == null) return
            val d = resources.displayMetrics.density; val out = 4.5f * d
            fun spec(k: String): Pair<Float, Float> = when {          // how far outside, and how round
                k.startsWith("\u0000T") -> out to (26f + out)
                k.startsWith("\u0000") -> out to 999f
                else -> 0f to 999f
            }
            val cs = cur
            if (cs > 0) rowViews.getOrNull(menuItems.indexOfFirst { it.first == "\u0000T$cs" })?.let { v -> val (o, r) = spec("\u0000T$cs"); rectOf(v, o)?.let { ring(c, it, r, false) } }
            if (padNav) rowViews.getOrNull(menuSel)?.let { v -> val k = menuItems[menuSel].first; val (o, r) = spec(k); rectOf(v, o)?.let { ring(c, it, r, true) } }
        }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(f: android.graphics.ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }
    private fun pick() { if (!paused) pauseEmu(); menuItems.getOrNull(menuSel)?.second?.invoke() }          // (chosen before the fade finished: the game is paused first, so a state is never saved mid-frame)
    private var menuDim: View? = null
    /** the menu fades away and the game carries on (it starts again as the fade begins, so it's moving by the time you see it) */
    private var menuBox: View? = null
    private fun closeMenu() {
        helpAway()
        if (menu == null) return
        closeAdvanced()
        val m = menuBox ?: menu!!; val d = menuDim
        menu = null; menuDim = null; menuBox = null
        resumeEmu(); retro?.requestFocus()
        val ease = android.view.animation.AccelerateInterpolator()
        d?.animate()?.cancel(); m.animate().cancel()
        d?.animate()?.alpha(0f)?.setDuration(160)?.setInterpolator(ease)?.withEndAction { root.removeView(d) }?.start()
        m.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(140).setInterpolator(ease).withEndAction { root.removeView(m) }.start()
    }
    /** a short note at the bottom of the screen (out of the way of the game), fading out by itself */
    private var noteView: TextView? = null
    private fun note(s: String) {
        val t = noteView ?: TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; setPadding(36, 16, 36, 16)
            background = GradientDrawable().apply { setColor(0xCC1C1F27.toInt()); cornerRadius = 60f }
            root.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 40 })
        }.also { noteView = it }
        t.text = s; t.bringToFront(); t.animate().cancel(); t.alpha = 1f
        t.animate().alpha(0f).setStartDelay(2200).setDuration(500).start()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val k = e.keyCode
        ctlCapture?.let { cb -> if (k in Controls.PHYS) { if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) { ctlCapture = null; cb(k) }; return true } }          // (Controls: the button you pressed)
        if (e.action == KeyEvent.ACTION_DOWN && helpPop != null) {          // the "?" note: any button puts it away (A and B only do that; the D-pad also moves on)
            helpAway()
            if (k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_B || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_BACK) return true
        }
        if (adv != null) {
            if (e.action == KeyEvent.ACTION_DOWN) { padNav = true; when (k) {
                KeyEvent.KEYCODE_DPAD_UP -> advMove(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> advMove(1)
                KeyEvent.KEYCODE_DPAD_LEFT -> advRows.getOrNull(advSel)?.first?.let { rowStep[it]?.invoke(-1) }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> advRows.getOrNull(advSel)?.first?.let { rowStep[it]?.invoke(1) }
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> closeAdvanced()
                KeyEvent.KEYCODE_BUTTON_L1 -> if (advCatOpen) openAdvanced(advCat - 1)
                KeyEvent.KEYCODE_BUTTON_R1 -> if (advCatOpen) openAdvanced(advCat + 1)
                KeyEvent.KEYCODE_BUTTON_Y -> if (advCatOpen) { advGame = !advGame; openAdvanced() }
                KeyEvent.KEYCODE_BUTTON_X -> advRows.getOrNull(advSel)?.first?.let { r -> rowReset[r]?.let { it(); note("Put back") } }
            } }
            return true
        }
        if (menu != null) {
            if (!padNav && e.action == KeyEvent.ACTION_DOWN && k != KeyEvent.KEYCODE_BACK) { padNav = true; paintMenu(); if (k != KeyEvent.KEYCODE_BUTTON_START) return true }          // the first press just shows where you are
            if (e.action == KeyEvent.ACTION_DOWN) when (k) {
                KeyEvent.KEYCODE_DPAD_UP -> menuStepY(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> menuStepY(1)
                KeyEvent.KEYCODE_DPAD_LEFT -> menuStepX(-1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> menuStepX(1)
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> pick()
                KeyEvent.KEYCODE_BUTTON_Y -> menuItems.getOrNull(menuSel)?.first?.let { if (it.startsWith("\u0000T")) deleteSlot(it.last() - '0') }          // Y on a slot: delete it (asked twice)
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_START -> closeMenu()
            }
            return true
        }
        // Select + Start together (or a controller's Back / Escape): the menu
        if (k == KeyEvent.KEYCODE_BUTTON_SELECT || k == KeyEvent.KEYCODE_BUTTON_START) {
            if (e.action == KeyEvent.ACTION_DOWN) held.add(k) else held.remove(k)
            if (held.containsAll(listOf(KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START))) {
                held.clear()
                retro?.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_SELECT, 0); retro?.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_START, 0)
                openMenu(); return true
            }
        }
        if ((k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) && e.action == KeyEvent.ACTION_DOWN) { openMenu(); return true }
        if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) return true
        if (padKey(e)) return true
        return super.dispatchKeyEvent(e)
    }

    // ---------- saving and leaving ----------
    /** the game's own save (its battery save / memory card): kept with every pause, every 30 seconds, and on the way out */
    @Synchronized private fun saveSram(onEmuThread: Boolean) {
        if (netHostIp != null) return          // NetPlay guest: this is the host's game, not ours
        if (borrowed) return          // (the party copy: in-game saves aren't written over yours)
        val v = retro ?: return
        try { val b = v.serializeSRAM(onEmuThread); if (b.isNotEmpty()) { val t = File(sramFile.path + ".tmp"); t.writeBytes(b); t.renameTo(sramFile) } } catch (_: Throwable) { }
    }
    private var kept = false
    /** toArmPlay: back to ArmPlay itself afterwards (the game has its own task, so closing it alone would show whatever app was
     *  behind it, often the phone's own home screen if you'd been elsewhere in between) */
    // ---------- a Free to share game a friend sent for this session: keep it, or delete it (asked twice) ----------
    @Volatile private var romReceived = false
    private var keepAsked = false
    private fun askKeep(then: () -> Unit) {
        keepAsked = true
        val f = File(path)
        if (!f.exists()) { then(); return }
        if (!paused) pauseEmu()
        android.app.AlertDialog.Builder(this).setTitle("Keep $gameName?")
            .setMessage("Your friend sent it for this session (${(f.length() + 524287) / 1048576} MB). Keep it to play any time, or delete it from your phone.")
            .setPositiveButton("Keep it") { _, _ -> then() }
            .setNegativeButton("Delete") { _, _ ->
                val d = android.app.AlertDialog.Builder(this).setTitle("Delete $gameName?")
                    .setMessage("The game file is removed from your phone (${f.parentFile?.name}/${f.name}). You can get it again from a friend next time you Link up.")
                    .setNegativeButton("Keep it") { _, _ -> then() }
                    .setPositiveButton("Delete it") { _, _ -> try { f.delete() } catch (_: Exception) { }; then() }
                    .setCancelable(false).show()
                val b = d.getButton(android.app.AlertDialog.BUTTON_POSITIVE); b.isEnabled = false; ui.postDelayed({ b.isEnabled = true }, 1500)
            }
            .setCancelable(false).show()
    }
    private var copyAsked = false
    /** a Link guest leaving: keep a copy of the host's save as its own slot ("From a party"), never over slots 1 to 3 */
    private fun askCopy(then: () -> Unit) {
        copyAsked = true
        val v = retro ?: run { then(); return }
        val b = try { v.serializeState(false) } catch (_: Throwable) { null }
        if (b == null || b.isEmpty()) { then(); return }
        android.app.AlertDialog.Builder(this).setTitle("Keep a copy of this save?")
            .setMessage("It becomes its own slot, \u201CFrom a party\u201D, in the game menu. Your slots 1 to 3 and your in-game saves stay as they are." +
                if (stateFileOf(4).exists()) " (It replaces the party copy you kept before.)" else "")
            .setNegativeButton("No thanks") { _, _ -> then() }
            .setPositiveButton("Keep it") { _, _ -> try { stateFileOf(4).writeBytes(b); stamp(stateFileOf(4)); menuShot?.let { s2 -> thumbFile(4).outputStream().use { o -> s2.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, o) } } } catch (_: Throwable) { }; then() }
            .setOnCancelListener { then() }.show()
    }
    private fun quit(toArmPlay: Boolean = false) {
        if (romReceived && !keepAsked) { askKeep { quit(toArmPlay) }; return }
        if (netHostIp != null && frameAt != 0L && !copyAsked && retro != null) { askCopy { quit(toArmPlay) }; return }
        net?.let { n -> net = null; Thread { n.close(true) }.start() }
        if (menu != null) { (menuBox ?: menu)?.let { root.removeView(it) }; menuBox = null; menuDim?.let { root.removeView(it) }; menu = null; menuDim = null }
        if (!paused) pauseEmu(); saveSram(false); keepResume(); kept = true
        if (toArmPlay) try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } catch (_: Exception) { }
        finishAndRemoveTask()          // (gone from Recents too, like closing an app)
    }
    override fun onPause() { super.onPause(); try { statRec?.save() } catch (_: Throwable) { }; saveSram(false); if (!kept) keepResume() }          // (the game is already paused by now)
    override fun onResume() { kept = false; super.onResume(); immersive(); inputLogLeft = 30; loadLayout() }
    // for tracking down controls that stop working: the first presses after coming back to the game are written to Settings > Party > Party log
    private var inputLogLeft = 30; private var lastHat = 0
    private fun logInput(s: String) { if (inputLogLeft <= 0) return; inputLogLeft--; CrashLog.note(this, "Input: $s") }
    override fun onDestroy() {
        ui.removeCallbacks(watchTick); ui.removeCallbacks(borderTick); if (watch != null) try { LibretroDroid.memWatch(IntArray(0), IntArray(0)) } catch (_: Throwable) { }          // (the next game in this process watches nothing until it says so)
        ui.removeCallbacksAndMessages(null)
        try { android.view.Choreographer.getInstance().removeFrameCallback(copier); pres?.dismiss() } catch (_: Exception) { }
        try { unregisterReceiver(closer) } catch (_: Exception) { }
        aliveFile(this).delete()
        net?.let { n -> net = null; Thread { n.close(true) }.start() }
        try { getSystemService(InputManager::class.java).unregisterInputDeviceListener(padWatch) } catch (_: Exception) { }
        try { getSystemService(android.hardware.display.DisplayManager::class.java).unregisterDisplayListener(screenWatch) } catch (_: Exception) { }
        guestSock?.let { guestSock = null; try { it.close() } catch (_: Exception) { } }
        try { partyOut?.send(android.os.Message.obtain(null, CouchService.G_OFF)) } catch (_: Exception) { }
        try { unbindService(party) } catch (_: Exception) { }
        streamSurf = null
        super.onDestroy()
    }
    private fun immersive() {
        try { window.setDecorFitsSystemWindows(false); window.insetsController?.let { it.hide(WindowInsets.Type.systemBars()); it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE } } catch (_: Throwable) { }
    }
}
