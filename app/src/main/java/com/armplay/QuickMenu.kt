package com.armplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Frames per second and CPU temperature, through the wireless-debugging helper (games don't tell other apps their FPS).
 * FPS comes from the screen compositor's own timing of the game's layer (when its frames actually reached the screen),
 * with a phone-wide frame counter as the fallback.
 */
object Perf {
    /** ArmPlay's own emulator: how fast the game is running (100% = full speed), and when it last said so */
    @Volatile var emuSpeed = -1f; @Volatile var emuFps = -1f; @Volatile var emuAt = 0L
    /** and how long the emulator itself takes per frame (average, slowest) against the frame's budget (about 16.7 ms) */
    @Volatile var emuMs = -1f; @Volatile var emuMax = -1f; @Volatile var emuBudget = 16.7f
    /** a game in ArmPlay's own emulator said how it's running in the last few seconds */
    fun emuLive() = android.os.SystemClock.uptimeMillis() - emuAt < 3000
    @Volatile var fps = -1f; @Volatile var cpuTemp = -1f
    private var lastFrames = -1L; private var lastT = 0L; private var n = 0
    private var layer: String? = null; private var layerFor = ""; private var layerAt = 0L
    // the session's average FPS (only while the game is on screen)
    @Volatile var sessId: String? = null; @Volatile var fpsSum = 0.0; @Volatile var fpsN = 0
    fun avg(id: String): Float = if (sessId == id && fpsN > 0) (fpsSum / fpsN).toFloat() else -1f

    /** one reading (off the main thread); pkg = the app in front */
    fun sample(front: String?) {
        val pkg = front ?: (Prefs.p.getString("live:pkg", "") ?: "").ifEmpty { null }
        // ArmPlay's own emulator reports its frame rate itself (its screen belongs to ArmPlay, so it can't be measured like another app's)
        val f = if (emuLive() && emuFps >= 0) emuFps else if (pkg != null) layerFps(pkg) else null
        fps = f ?: counterFps() ?: -1f
        if (n++ % 4 == 0) {    // CPU temperature: the hottest "cpu" zone. A reading that doesn't come back keeps the last one
            val t = Adb.exec("for z in /sys/class/thermal/thermal_zone*; do echo \$(cat \$z/type) \$(cat \$z/temp); done", 3000)
            // every zone named "cpu..." (not the throttling "step"/"limit" ones), in °C, the middle reading of them all:
            // one odd sensor (95) no longer wins
            val vals = t?.lines()?.mapNotNull { l ->
                val p = l.trim().split(' ')
                if (p.size != 2 || !p[0].contains("cpu", true) || p[0].contains("step", true) || p[0].contains("limit", true)) null
                else p[1].toFloatOrNull()?.let { v -> when { v > 1000 -> v / 1000f; v > 150 -> v / 10f; else -> v } }?.takeIf { it in 15f..120f }
            }?.sorted()
            if (!vals.isNullOrEmpty()) cpuTemp = vals[vals.size / 2]
        }
        val live = Sessions.liveId()
        if (live != null && fps > 0 && pkg != null && pkg == Prefs.p.getString("live:pkg", "")) {
            if (sessId != live) { sessId = live; fpsSum = 0.0; fpsN = 0 }
            fpsSum += fps; fpsN++
        }
    }

    /** the game's own layer: when each of its last frames was shown; FPS over the last second */
    private fun layerFps(pkg: String): Float? {
        val now = SystemClock.elapsedRealtime()
        if (layer == null || layerFor != pkg || now - layerAt > 8000) {
            layerFor = pkg; layerAt = now; layer = null
            val names = Adb.exec("dumpsys SurfaceFlinger --list", 3000)?.lines()?.map { it.trim() }?.filter { it.contains(pkg) } ?: emptyList()
            lastLayers = names
            // the layer that receives the game's frames: a SurfaceView's buffer layer ("(BLAST)") first, then the others
            val ordered = names.filter { it.contains("SurfaceView") && it.contains("BLAST") } +
                names.filter { it.contains("SurfaceView") && !it.contains("BLAST") && !it.contains("Background") } +
                names.filter { it.contains("BLAST") && !it.contains("SurfaceView") } +
                names.filter { !it.contains("SurfaceView") && !it.contains("BLAST") && !it.contains("Splash") && !it.contains("Background") && !it.startsWith("Bounds") }
            for (cand in ordered.distinct()) if (latency(cand).isNotEmpty()) { layer = cand; break }
        }
        val l = layer ?: return null
        val times = latency(l)
        if (times.isEmpty()) { layerAt = 0L; return null }           // a different layer next time
        val nowNs = System.nanoTime()
        val recent = times.filter { it > nowNs - 1_000_000_000L }
        return when {
            recent.size >= 2 -> (recent.size - 1) * 1e9f / (recent.last() - recent.first()).coerceAtLeast(1L)
            nowNs - times.last() > 1_000_000_000L -> 0f                 // nothing new: paused
            else -> null
        }
    }
    @Volatile var lastLayers: List<String> = emptyList()
    /** when each of the layer's last frames reached the screen (ns), oldest first; empty if it tracks none */
    fun latency(l: String): List<Long> {
        val out = Adb.exec("dumpsys SurfaceFlinger --latency '" + l.replace("'", "") + "'", 2000) ?: return emptyList()
        return out.lines().drop(1).mapNotNull { line ->
            val p = line.trim().split(Regex("\\s+")); if (p.size < 3) null else p[1].toLongOrNull()
        }.filter { it in 1 until Long.MAX_VALUE / 2 }.sorted()
    }
    /** Settings > Phone > "Check FPS": what ArmPlay sees, to work out why a game shows no FPS */
    fun diagnose(pkg: String): List<String> {
        val out = ArrayList<String>()
        out.add("App: $pkg")
        layer = null; layerFor = ""; sample(pkg)
        out.add("Layers: " + lastLayers.size + if (lastLayers.isEmpty()) " (none: is the game open?)" else "")
        for (l in lastLayers.take(6)) out.add("  " + l.take(80) + "  \u2192 " + latency(l).size + " frames")
        out.add("Chosen: " + (layer ?: "none"))
        out.add("FPS: " + (if (fps >= 0) fps.roundToInt().toString() else "no reading"))
        val c = Adb.exec("service call SurfaceFlinger 1013", 1500)
        out.add("Frame counter: " + (c?.trim()?.take(60) ?: "no answer"))
        return out
    }
    /** fallback: frames the whole screen showed */
    private fun counterFps(): Float? {
        val out = Adb.exec("service call SurfaceFlinger 1013", 1500) ?: return null
        val m = Regex("""Parcel\(\s*[0-9a-fA-F]{8}\s+([0-9a-fA-F]{8})""").find(out) ?: return null
        val frames = m.groupValues[1].toLong(16); val now = SystemClock.elapsedRealtime()
        val r = if (lastFrames in 0..frames && now > lastT) (frames - lastFrames) * 1000f / (now - lastT) else null
        lastFrames = frames; lastT = now
        return r
    }
}

/**
 * The quick menu over a game (hold Home), like the Switch's: the time and status icons, the game you're in, brightness
 * and volume, quick switches with icons, and an App volumes page (each app's own volume). Plus the small performance
 * display in the corner (Select + Y). Both live in the Home-button helper.
 */
class QuickMenu(private val svc: HomeButtonService) {
    private val ui = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor { r -> Thread(r, "perf") }
    private var menu: MenuView? = null
    private var hud: HudView? = null
    fun open() = menu != null

    // ---------------------------------------------------------------- the performance display + sampling
    var hudOn: Boolean
        get() = Prefs.p.getBoolean("perfHud", false)
        set(v) { Prefs.p.edit().putBoolean("perfHud", v).apply(); if (v) showHud() else hideHud() }

    private var sampling = false; private var ticks = 0
    private val sampler = object : Runnable {
        override fun run() {
            val party = Couch.info.running && Couch.info.guests.isNotEmpty()
            if (party && hud == null) showHud() else if (!party && !hudOn && hud != null) hideHud()      // the cast fps tag shows by itself while guests are in the party
            val need = hud != null || menu != null || Sessions.liveId() != null || party
            if (!need) { sampling = false; return }
            if (Adb.ready()) {
                // reading the FPS costs a little each time: every second only while you're looking at it; during a session
                // otherwise every 15 seconds (enough for the session's average FPS)
                val looking = hud != null || menu != null
                val pkg = svc.frontPackage()
                bg.execute { Perf.sample(pkg); if (ticks++ % (if (looking) 30 else 2) == 0) AppVolume.reapply(svc); ui.post { hud?.invalidate(); menu?.invalidate() } }
                ui.postDelayed(this, if (looking) 1000 else 15_000)
            } else { Perf.fps = -1f; hud?.invalidate(); ui.postDelayed(this, 15_000) }
        }
    }
    fun startSampling() { if (!sampling) { sampling = true; ui.post(sampler) } }

    fun restore() { if (hudOn) showHud() }
    private fun showHud() {
        if (hud != null) return
        val wm = svc.getSystemService(WindowManager::class.java) ?: return
        val v = HudView(svc)
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        try { wm.addView(v, lp); hud = v } catch (_: Exception) {}
        Adb.ensure(); startSampling()
    }
    private fun hideHud() { hud?.let { v -> try { svc.getSystemService(WindowManager::class.java)?.removeView(v) } catch (_: Exception) {} }; hud = null }

    private class HudView(c: Context) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.MONOSPACE, 700, false); textSize = 12 * d }
        private val r = RectF()
        private fun text(): String {
            val parts = ArrayList<String>()
            val party = Couch.info.running && Couch.info.guests.isNotEmpty()
            if (party) {
                val got = Couch.info.rx.values.toList()
                parts.add("Sent ${Couch.castFps()}" + (if (got.isNotEmpty()) "  Got " + got.joinToString("/") else ""))
            }
            if (!Prefs.p.getBoolean("perfHud", false)) return parts.joinToString("  ")
            parts.add(if (Perf.emuLive() && Perf.emuFps >= 0) "${Perf.emuFps.roundToInt()} FPS" else if (Perf.fps >= 0) "${Perf.fps.roundToInt()} FPS" else if (Adb.ready()) "\u2014 FPS" else "FPS: needs helper")
            if (Perf.emuLive() && Perf.emuSpeed >= 0) parts.add("Speed ${Perf.emuSpeed.roundToInt()}%")          // a game in ArmPlay's own emulator
            if (Perf.emuLive() && Perf.emuMs >= 0) parts.add("Emu ${Perf.emuMs.roundToInt()}/${Perf.emuBudget.roundToInt()} ms (max ${Perf.emuMax.roundToInt()})")          // over the budget: the emulator itself is too slow
            if (Adb.ready()) parts.add("CPU " + (if (Perf.cpuTemp > 0) "${Perf.cpuTemp.roundToInt()}\u00B0C" else "\u2014"))
            return parts.joinToString("  ")
        }
        override fun onMeasure(w: Int, h: Int) { setMeasuredDimension((p.measureText(text()) + 40 * d).toInt(), (34 * d).toInt()) }
        override fun onDraw(c: Canvas) {
            val t = text()
            val need = (p.measureText(t) + 40 * d).toInt()
            if (abs(need - width) > 4 * d) requestLayout()
            r.set(12 * d, 8 * d, 12 * d + p.measureText(t) + 16 * d, 30 * d)
            p.color = 0xB3000000.toInt(); c.drawRoundRect(r, 11 * d, 11 * d, p)
            p.color = if (Perf.fps in 0f..29f) 0xFFFF9F0A.toInt() else 0xFF5BE37D.toInt()
            c.drawText(t, 20 * d, 23.5f * d, p)
        }
    }

    // ---------------------------------------------------------------- brightness and volume (steps of 10%)
    private val LEVELS = floatArrayOf(0.01f, 0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1f)
    private fun nearest(v: Float) = LEVELS.indices.minByOrNull { abs(LEVELS[it] - v) } ?: 5
    private var bright = 0.5f
    private fun readBrightness() {
        bright = try { Settings.System.getInt(svc.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f } catch (_: Exception) { 0.5f }
        Adb.run("settings get system screen_brightness_float") { r -> r?.trim()?.toFloatOrNull()?.let { if (it in 0f..1f) { bright = it; menu?.invalidate() } } }
    }
    /** a step of brightness. Doesn't touch auto-brightness: with it on, this is a nudge it learns from, like the phone's slider */
    private fun stepBrightness(d: Int) {
        bright = LEVELS[(nearest(bright) + d).coerceIn(0, LEVELS.size - 1)]
        Adb.run("cmd display set-brightness $bright")
    }
    private fun audio() = svc.getSystemService(AudioManager::class.java)
    private fun volume(): Float { val a = audio(); return a.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) }
    private fun stepVolume(d: Int) {
        val a = audio(); val mx = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val want = LEVELS[(nearest(volume()) + d).coerceIn(0, LEVELS.size - 1)].let { if (it < 0.05f) 0f else it }
        a.setStreamVolume(AudioManager.STREAM_MUSIC, (want * mx).roundToInt(), 0)
    }
    private fun global(key: String) = try { Settings.Global.getInt(svc.contentResolver, key, 0) } catch (_: Exception) { 0 }
    private var dnd = false

    // ---------------------------------------------------------------- the menu: two sliders, then tiles
    private class Tile(val label: String, val icon: Int, val needsHelper: Boolean, val on: () -> Boolean, val act: () -> Unit)
    private val tiles: List<Tile> by lazy {
        listOf(
            Tile("Do not disturb", I_MOON, true, { dnd }) { dnd = !dnd; Adb.run("cmd notification set_dnd ${if (dnd) "priority" else "off"}") },
            Tile("Airplane", I_PLANE, true, { global(Settings.Global.AIRPLANE_MODE_ON) == 1 }) {
                val on = global(Settings.Global.AIRPLANE_MODE_ON) == 1
                Adb.run("cmd connectivity airplane-mode ${if (on) "disable" else "enable"}") { ui.postDelayed({ menu?.invalidate() }, 700) }
            },
            Tile("Performance", I_CHART, false, { hudOn }) { hudOn = !hudOn },
            Tile("Screenshot", I_CAMERA, false, { false }) { close(); ui.postDelayed({ svc.screenshotNow() }, 350) },
            Tile("Record 15 s", I_REC, true, { svc.clipping }) { close(); ui.postDelayed({ svc.clipNow() }, 350) },
            Tile("App volumes", I_MIXER, true, { false }) { openMixer() },
            Tile("ArmPlay", I_HOME, false, { false }) { close(); svc.openArmPlayNow() },
            Tile("Close game", I_POWER, false, { false }) {
                val pkg = (Prefs.p.getString("live:pkg", "") ?: "").ifEmpty { Prefs.p.getString("playingPkg", "") ?: "" }
                if (pkg.isNotEmpty() && (Adb.ready() || pkg == PlayActivity.PKG)) { Adb.closeApp(svc, pkg); Prefs.playing = ""; close(); ui.postDelayed({ svc.openArmPlayNow() }, 300) }
            },
        )
    }
    private val COLS = 4
    private var sel = 0                 // 0 brightness, 1 volume, 2.. tiles
    private fun count() = 2 + tiles.size
    private fun usable(i: Int) = when { i == 0 -> Adb.ready(); i == 1 -> true; else -> !tiles[i - 2].needsHelper || Adb.ready() }

    // App volumes page
    private var mixer = false; private var mixSel = 0
    private var mixApps: List<AppVolume.App> = emptyList(); private var mixLoading = false
    private fun openMixer() {
        mixer = true; mixSel = 0; mixLoading = true; menu?.invalidate()
        AppVolume.playing(svc) { list -> mixApps = list; mixLoading = false; menu?.invalidate() }
    }

    private var homeStillHeld = false
    fun toggle() { if (menu != null) close() else show() }
    fun show() {
        if (menu != null) return
        val wm = svc.getSystemService(WindowManager::class.java) ?: return
        val v = MenuView(svc)
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // takes focus (the game pauses, the sticks come here); taps outside the panel close it
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        try { wm.addView(v, lp); menu = v } catch (_: Exception) { return }
        v.isFocusable = true; v.isFocusableInTouchMode = true; v.requestFocus()
        dnd = global("zen_mode") != 0; mixer = false
        sel = (0 until count()).firstOrNull { usable(it) } ?: 1; homeStillHeld = true
        readBrightness(); Adb.ensure { menu?.invalidate() }; startSampling()
        Rumble.play(svc, Rumble.Fx.CLICK, -1, true)
    }
    fun close() {
        val v = menu ?: return; menu = null
        val wm = svc.getSystemService(WindowManager::class.java)
        v.animate().alpha(0f).setDuration(160)          // a fade only: sliding the whole window moved the dimming too, leaving a bright strip down the left
            .withEndAction { try { wm?.removeView(v) } catch (_: Exception) {} }.start()
    }

    /** controller buttons while the menu is open (the helper hands them all here) */
    fun key(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            if (!down) { if (homeStillHeld) homeStillHeld = false else close() }   // the release of the hold that opened it doesn't count
            return true
        }
        if (!down) return true
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> nav(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> nav(0, 1)
            KeyEvent.KEYCODE_DPAD_LEFT -> nav(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> nav(1, 0)
            KeyEvent.KEYCODE_BUTTON_A -> if (e.repeatCount == 0) activate()
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> if (e.repeatCount == 0) { if (mixer) { mixer = false; menu?.invalidate() } else close() }
        }
        return true
    }
    private fun tick() = Rumble.play(svc, Rumble.Fx.TICK, -1, true)
    private fun nav(dx: Int, dy: Int) {
        if (mixer) {
            if (dy != 0 && mixApps.isNotEmpty()) { mixSel = (mixSel + dy).coerceIn(0, mixApps.size - 1); tick() }
            else if (dx != 0) mixApps.getOrNull(mixSel)?.let { a -> AppVolume.step(svc, a, dx); Rumble.play(svc, Rumble.Fx.DETENT, -1, true) }
            menu?.invalidate(); return
        }
        if (sel < 2) {
            when {
                dx != 0 -> { if (!usable(sel)) return; if (sel == 0) stepBrightness(dx) else stepVolume(dx); Rumble.play(svc, Rumble.Fx.DETENT, -1, true) }
                dy < 0 && sel == 1 && usable(0) -> { sel = 0; tick() }
                dy > 0 -> { sel = if (sel == 0) 1 else 2; tick() }
            }
        } else {
            val t = sel - 2; val col = t % COLS; val row = t / COLS
            when {
                dx != 0 -> { val n = t + dx; if (n in tiles.indices && n / COLS == row) { sel = n + 2; tick() } }
                dy < 0 -> { if (row == 0) { sel = 1; tick() } else { sel -= COLS; tick() } }
                dy > 0 -> { val n = t + COLS; if (n < tiles.size) { sel = n + 2; tick() } else if (row < (tiles.size - 1) / COLS) { sel = tiles.size - 1 + 2; tick() } }
            }
        }
        menu?.invalidate()
    }
    private fun activate() {
        if (mixer) return
        if (!usable(sel)) return
        Rumble.play(svc, Rumble.Fx.CLICK, -1, true)
        if (sel >= 2) tiles[sel - 2].act() else if (sel == 0) stepBrightness(1) else stepVolume(1)
        menu?.invalidate()
    }
    // the D-pad on many controllers arrives as a stick (hat) movement, not as button presses
    private var hatX = 0; private var hatY = 0; private var stickY = 0; private var stickX = 0
    fun motion(e: MotionEvent) {
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X); val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val nx = if (hx > 0.5f) 1 else if (hx < -0.5f) -1 else 0; val ny = if (hy > 0.5f) 1 else if (hy < -0.5f) -1 else 0
        if (ny != hatY) { hatY = ny; if (ny != 0) nav(0, ny) }
        if (nx != hatX) { hatX = nx; if (nx != 0) nav(nx, 0) }
        val y = e.getAxisValue(MotionEvent.AXIS_Y); val x = e.getAxisValue(MotionEvent.AXIS_X)
        val sy = if (y > 0.6f) 1 else if (y < -0.6f) -1 else 0; val sx = if (x > 0.6f) 1 else if (x < -0.6f) -1 else 0
        if (sy != stickY) { stickY = sy; if (sy != 0) nav(0, sy) }
        if (sx != stickX) { stickX = sx; if (sx != 0) nav(sx, 0) }
    }

    // ---------------------------------------------------------------- drawing
    private inner class MenuView(c: Context) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val r = RectF(); private val path = Path()
        private val bold = Typeface.create(Typeface.SANS_SERIF, 700, false)
        private val heavy = Typeface.create(Typeface.SANS_SERIF, 800, false)
        private val semiTf = Typeface.create(Typeface.SANS_SERIF, 600, false)
        private val t0 = SystemClock.uptimeMillis()
        // where things are (panel coordinates, before scaling), for taps
        private val tileRects = Array(16) { RectF() }; private val sliderRects = arrayOf(RectF(), RectF())
        private var scale = 1f; private var panelX = 0f

        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            if ((e.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) { motion(e); return true }
            return super.onGenericMotionEvent(e)
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action != MotionEvent.ACTION_UP) return true
            if (e.x < panelX) { close(); return true }
            val x = (e.x - panelX) / scale; val y = e.y / scale
            if (mixer) { close(); return true }
            for (i in 0..1) if (sliderRects[i].contains(x, y)) {
                sel = i; if (usable(i)) { if (i == 0) stepBrightness(if (x > sliderRects[i].centerX()) 1 else -1) else stepVolume(if (x > sliderRects[i].centerX()) 1 else -1) }
                invalidate(); return true
            }
            for (i in tiles.indices) if (tileRects[i].contains(x, y)) { sel = i + 2; activate(); return true }
            return true
        }

        private fun pw() = min(width * 0.36f, 320 * d)
        override fun onDraw(cv: Canvas) {
            val k = ((SystemClock.uptimeMillis() - t0) / 240f).coerceIn(0f, 1f); val e = 1f - (1f - k) * (1f - k) * (1f - k)
            if (k < 1f) postInvalidateOnAnimation() else postInvalidateDelayed(1000)    // the clock and readings tick over
            val w = width.toFloat(); val h = height.toFloat()
            p.color = Color.BLACK; p.alpha = (0x8C * e).toInt(); cv.drawRect(0f, 0f, w, h, p); p.alpha = 255   // the game, dimmed
            // everything below is drawn in the panel's own space, so all of it slides in together; and it's scaled down
            // as a whole if it would be taller than the screen
            val pwid = pw(); val need = (if (mixer) 340f else 352f) * d
            scale = min(1f, (h - 16 * d) / need)
            val wid = pwid / scale
            panelX = w - pwid + (1f - e) * (pwid * 0.35f)
            cv.save(); cv.translate(panelX, 0f); cv.scale(scale, scale)
            val a = (255 * e).toInt()
            val ph = h / scale
            p.color = 0xF51A1D25.toInt(); p.alpha = (0xF5 * e).toInt(); r.set(0f, 0f, wid + 40 * d, ph); cv.drawRoundRect(r, 24 * d, 24 * d, p)
            val pad = 18 * d; var y = 40 * d
            // time + the same status icons as Home
            // the same sizes as on Home (Home's unit: 1/360 of the screen's short side; undo this panel's own scaling)
            val u = min(h / 360f, w / 640f) / scale
            p.color = Color.WHITE; p.alpha = a; p.typeface = semiTf; p.textSize = 14.5f * u; p.textAlign = Paint.Align.LEFT
            cv.drawText(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date()), pad, y - 5 * u, p)
            StatusIcons.drawRow(cv, wid - pad, y - 10 * u, u, StatusIcons.read(context), a)
            y += 12 * d
            if (mixer) { drawMixer(cv, wid, pad, y, a); cv.restore(); return }
            // the game you're in
            val live = Sessions.liveId()
            if (live != null) {
                val name = Prefs.p.getString("live:name", "") ?: ""
                val mins = ((System.currentTimeMillis() - Prefs.p.getLong("live:start", System.currentTimeMillis())) / 60000).toInt()
                r.set(pad - 6 * d, y, wid - pad + 6 * d, y + 50 * d); p.color = 0x14FFFFFF; p.alpha = (0x14 * e).toInt(); cv.drawRoundRect(r, 14 * d, 14 * d, p)
                p.typeface = heavy; p.textSize = 15 * d; p.color = Color.WHITE; p.alpha = a
                cv.drawText(fit(name, wid - 2 * pad - 8 * d), pad + 6 * d, y + 21 * d, p)
                p.typeface = bold; p.textSize = 11.5f * d; p.color = 0xB3FFFFFF.toInt(); p.alpha = (0xB3 * e).toInt()
                val bits = ArrayList<String>()
                bits.add(if (mins >= 60) "${mins / 60} h ${mins % 60} m" else "$mins min")
                if (Perf.fps >= 0) bits.add("${Perf.fps.roundToInt()} FPS")
                if (Perf.cpuTemp > 0) bits.add("CPU ${Perf.cpuTemp.roundToInt()}\u00B0C")
                cv.drawText(bits.joinToString("  •  "), pad + 6 * d, y + 39 * d, p)
                y += 60 * d
            } else y += 6 * d
            // brightness, volume
            for (i in 0..1) {
                val ok = usable(i); val v = if (i == 0) bright else volume()
                r.set(pad - 6 * d, y, wid - pad + 6 * d, y + 40 * d); sliderRects[i].set(r)
                if (sel == i) { p.color = 0x24FFFFFF; p.alpha = (0x24 * e).toInt(); cv.drawRoundRect(r, 12 * d, 12 * d, p); ring(cv, r, 12 * d, a) }
                val iconA = if (ok) a else a * 2 / 5
                if (i == 0) sun(cv, pad + 10 * d, y + 20 * d, 7.5f * d, iconA) else speaker(cv, pad + 10 * d, y + 20 * d, 8 * d, iconA)
                val bx = pad + 30 * d; val bw = wid - pad - 46 * d - bx; val byy = y + 20 * d
                p.color = 0x33FFFFFF; p.alpha = (0x33 * e).toInt(); r.set(bx, byy - 3 * d, bx + bw, byy + 3 * d); cv.drawRoundRect(r, 3 * d, 3 * d, p)
                if (ok) { p.color = Color.WHITE; p.alpha = a; r.set(bx, byy - 3 * d, bx + bw * v.coerceIn(0f, 1f), byy + 3 * d); cv.drawRoundRect(r, 3 * d, 3 * d, p)
                    cv.drawCircle(bx + bw * v.coerceIn(0f, 1f), byy, 6 * d, p) }
                p.typeface = bold; p.textSize = 12 * d; p.textAlign = Paint.Align.RIGHT; p.color = if (ok) 0xFFC9BEFF.toInt() else 0x66FFFFFF; p.alpha = if (ok) a else a * 2 / 5
                cv.drawText(if (ok) "${(v * 100).roundToInt()}%" else "Helper", wid - pad, y + 24.5f * d, p); p.textAlign = Paint.Align.LEFT
                y += 44 * d
            }
            y += 6 * d
            // tiles, four across, each an icon with its name
            val gap = 8 * d; val tw = (wid - 2 * pad - (COLS - 1) * gap) / COLS; val th = tw * 0.92f
            for ((i, t) in tiles.withIndex()) {
                val col = i % COLS; val row = i / COLS
                val x = pad + col * (tw + gap); val ty = y + row * (th + gap)
                r.set(x, ty, x + tw, ty + th); tileRects[i].set(r)
                val ok = usable(i + 2); val on = ok && t.on()
                if (on) { p.shader = LinearGradient(x, ty, x, ty + th, 0xFF7C5CFF.toInt(), 0xFF3AB7FF.toInt(), Shader.TileMode.CLAMP); p.alpha = a }
                else { p.color = if (sel == i + 2) 0x33FFFFFF else 0x1AFFFFFF; p.alpha = ((if (sel == i + 2) 0x33 else 0x1A) * e).toInt() }
                cv.drawRoundRect(r, 14 * d, 14 * d, p); p.shader = null
                if (sel == i + 2) ring(cv, r, 14 * d, a)
                icon(cv, t.icon, x + tw / 2, ty + th * 0.40f, tw * 0.17f, if (ok) a else a * 2 / 5)
                p.typeface = bold; p.textSize = 9.5f * d; p.textAlign = Paint.Align.CENTER; p.color = Color.WHITE; p.alpha = if (ok) a else a * 2 / 5
                cv.drawText(fit(t.label, tw - 6 * d), x + tw / 2, ty + th - 9 * d, p); p.textAlign = Paint.Align.LEFT
            }
            val rows = (tiles.size + COLS - 1) / COLS
            y += rows * (th + gap) + 4 * d
            p.typeface = Typeface.DEFAULT; p.textSize = 10.5f * d; p.color = 0x80FFFFFF.toInt(); p.alpha = (0x80 * e).toInt()
            val hint = if (sel in 2 until count() && !usable(sel)) "Needs the wireless-debugging helper (Settings › Phone)" else "Hold Home: this menu  •  Select + Y: performance"
            cv.drawText(fit(hint, wid - 2 * pad), pad, min(ph - 14 * d, y + 14 * d), p)
            cv.restore()
        }

        private fun drawMixer(cv: Canvas, wid: Float, pad: Float, y0: Float, a: Int) {
            var y = y0 + 8 * d
            p.typeface = heavy; p.textSize = 17 * d; p.color = Color.WHITE; p.alpha = a; cv.drawText("App volumes", pad, y + 12 * d, p)
            p.typeface = Typeface.DEFAULT; p.textSize = 11 * d; p.color = 0x99FFFFFF.toInt(); p.alpha = a * 3 / 5
            cv.drawText("Each app’s own volume  •  B: back", pad, y + 30 * d, p)
            y += 46 * d
            if (mixLoading) { p.textSize = 13 * d; p.color = Color.WHITE; p.alpha = a; cv.drawText("Looking for apps playing sound…", pad, y + 20 * d, p); return }
            if (mixApps.isEmpty()) { p.textSize = 13 * d; p.color = Color.WHITE; p.alpha = a; cv.drawText("Nothing is playing sound right now", pad, y + 20 * d, p); return }
            for ((i, app) in mixApps.withIndex()) {
                if (y > height / scale - 50 * d) break
                r.set(pad - 6 * d, y, wid - pad + 6 * d, y + 46 * d)
                if (i == mixSel) { p.color = 0x24FFFFFF; p.alpha = a / 7; cv.drawRoundRect(r, 12 * d, 12 * d, p); ring(cv, r, 12 * d, a) }
                app.icon?.let { ic -> r.set(pad, y + 9 * d, pad + 28 * d, y + 37 * d); p.alpha = a; cv.drawBitmap(ic, null, r, p) }
                val tx = pad + 38 * d
                p.typeface = bold; p.textSize = 13 * d; p.color = Color.WHITE; p.alpha = a; cv.drawText(fit(app.label, wid - tx - pad - 40 * d), tx, y + 19 * d, p)
                val v = AppVolume.get(app.pkg); val bw = wid - pad - 44 * d - tx; val byy = y + 32 * d
                p.color = 0x33FFFFFF; p.alpha = a / 5; r.set(tx, byy - 2.5f * d, tx + bw, byy + 2.5f * d); cv.drawRoundRect(r, 3 * d, 3 * d, p)
                p.color = Color.WHITE; p.alpha = a; r.set(tx, byy - 2.5f * d, tx + bw * v, byy + 2.5f * d); cv.drawRoundRect(r, 3 * d, 3 * d, p)
                p.textSize = 12 * d; p.textAlign = Paint.Align.RIGHT; p.color = 0xFFC9BEFF.toInt(); p.alpha = a
                cv.drawText("${(v * 100).roundToInt()}%", wid - pad, y + 28 * d, p); p.textAlign = Paint.Align.LEFT
                y += 50 * d
            }
        }

        private fun ring(cv: Canvas, rr: RectF, rad: Float, a: Int) {
            p.style = Paint.Style.STROKE; p.strokeWidth = 2.2f * d
            p.shader = LinearGradient(0f, rr.top, 0f, rr.bottom, 0xFF7C5CFF.toInt(), 0xFF3AB7FF.toInt(), Shader.TileMode.CLAMP); p.alpha = a
            cv.drawRoundRect(rr, rad, rad, p); p.shader = null; p.style = Paint.Style.FILL
        }
        private fun fit(s: String, wmax: Float): String {
            if (p.measureText(s) <= wmax) return s
            var n = s.length; while (n > 1 && p.measureText(s.substring(0, n) + "…") > wmax) n--
            return s.substring(0, n) + "…"
        }

        // ---- icons, drawn (white), centred on (cx, cy), about 2s across
        private fun sun(cv: Canvas, cx: Float, cy: Float, s: Float, a: Int) {
            p.color = Color.WHITE; p.alpha = a; cv.drawCircle(cx, cy, s * 0.48f, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.2f; p.strokeCap = Paint.Cap.ROUND
            for (k in 0 until 8) { val an = k * Math.PI / 4; val c1 = Math.cos(an).toFloat(); val s1 = Math.sin(an).toFloat()
                cv.drawLine(cx + c1 * s * 0.78f, cy + s1 * s * 0.78f, cx + c1 * s * 1.05f, cy + s1 * s * 1.05f, p) }
            p.style = Paint.Style.FILL; p.strokeCap = Paint.Cap.BUTT
        }
        private fun speaker(cv: Canvas, cx: Float, cy: Float, s: Float, a: Int) {
            p.color = Color.WHITE; p.alpha = a
            path.reset(); path.moveTo(cx - s, cy - s * 0.35f); path.lineTo(cx - s * 0.5f, cy - s * 0.35f); path.lineTo(cx, cy - s * 0.85f)
            path.lineTo(cx, cy + s * 0.85f); path.lineTo(cx - s * 0.5f, cy + s * 0.35f); path.lineTo(cx - s, cy + s * 0.35f); path.close(); cv.drawPath(path, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.17f; p.strokeCap = Paint.Cap.ROUND
            r.set(cx - s * 0.35f, cy - s * 0.45f, cx + s * 0.45f, cy + s * 0.45f); cv.drawArc(r, -50f, 100f, false, p)
            r.set(cx - s * 0.5f, cy - s * 0.85f, cx + s * 0.85f, cy + s * 0.85f); cv.drawArc(r, -50f, 100f, false, p)
            p.style = Paint.Style.FILL; p.strokeCap = Paint.Cap.BUTT
        }
        private fun icon(cv: Canvas, which: Int, cx: Float, cy: Float, s: Float, a: Int) {
            p.color = Color.WHITE; p.alpha = a
            when (which) {
                I_MOON -> { path.reset(); path.addCircle(cx, cy, s, Path.Direction.CW)
                    val cut = Path().apply { addCircle(cx + s * 0.55f, cy - s * 0.45f, s * 0.85f, Path.Direction.CW) }
                    path.op(cut, Path.Op.DIFFERENCE); cv.drawPath(path, p) }
                I_PLANE -> StatusIcons.plane(cv, cx, cy, s * 1.05f, a)
                I_REC -> { p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.16f; cv.drawCircle(cx, cy, s * 0.95f, p); p.style = Paint.Style.FILL
                    p.color = 0xFFFF4B4B.toInt(); p.alpha = a; cv.drawCircle(cx, cy, s * 0.55f, p); p.color = Color.WHITE; p.alpha = a }
                I_CHART -> { val bw = s * 0.42f; val hs = floatArrayOf(0.8f, 1.4f, 1.05f, 1.75f)
                    for (k in 0..3) { val x = cx - s + k * (bw + s * 0.13f); r.set(x, cy + s - hs[k] * s, x + bw, cy + s); cv.drawRoundRect(r, bw * 0.3f, bw * 0.3f, p) } }
                I_CAMERA -> { r.set(cx - s, cy - s * 0.55f, cx + s, cy + s * 0.85f); cv.drawRoundRect(r, s * 0.25f, s * 0.25f, p)
                    r.set(cx - s * 0.4f, cy - s * 0.85f, cx + s * 0.4f, cy - s * 0.4f); cv.drawRoundRect(r, s * 0.12f, s * 0.12f, p)
                    p.color = 0xFF1A1D25.toInt(); cv.drawCircle(cx, cy + s * 0.15f, s * 0.45f, p); p.color = Color.WHITE; p.alpha = a; cv.drawCircle(cx, cy + s * 0.15f, s * 0.26f, p) }
                I_MIXER -> { p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.16f; p.strokeCap = Paint.Cap.ROUND
                    val ys = floatArrayOf(-0.1f, 0.35f, -0.45f)
                    for (k in 0..2) { val x = cx - s * 0.75f + k * s * 0.75f; cv.drawLine(x, cy - s, x, cy + s, p) }
                    p.style = Paint.Style.FILL; p.strokeCap = Paint.Cap.BUTT
                    for (k in 0..2) { val x = cx - s * 0.75f + k * s * 0.75f; r.set(x - s * 0.28f, cy + ys[k] * s - s * 0.18f, x + s * 0.28f, cy + ys[k] * s + s * 0.18f); cv.drawRoundRect(r, s * 0.1f, s * 0.1f, p) } }
                I_HOME -> { r.set(cx - s * 1.1f, cy - s * 0.66f, cx + s * 1.1f, cy + s * 0.66f); cv.drawRoundRect(r, s * 0.32f, s * 0.32f, p)
                    p.color = 0xFF1A1D25.toInt(); val t = s * 0.14f; val l = s * 0.4f; val px = cx - s * 0.5f
                    cv.drawRect(px - l, cy - t, px + l, cy + t, p); cv.drawRect(px - t, cy - l, px + t, cy + l, p)
                    cv.drawCircle(cx + s * 0.42f, cy - s * 0.17f, s * 0.14f, p); cv.drawCircle(cx + s * 0.7f, cy + s * 0.13f, s * 0.14f, p) }
                I_ZOOM -> { p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.2f; p.strokeCap = Paint.Cap.ROUND
                    cv.drawCircle(cx - s * 0.15f, cy - s * 0.15f, s * 0.7f, p); cv.drawLine(cx + s * 0.38f, cy + s * 0.38f, cx + s * 0.95f, cy + s * 0.95f, p)
                    p.style = Paint.Style.FILL; p.strokeCap = Paint.Cap.BUTT }
                I_POWER -> { p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.2f; p.strokeCap = Paint.Cap.ROUND
                    r.set(cx - s * 0.85f, cy - s * 0.75f, cx + s * 0.85f, cy + s * 0.95f); cv.drawArc(r, -60f, 300f, false, p)
                    cv.drawLine(cx, cy - s, cx, cy - s * 0.05f, p); p.style = Paint.Style.FILL; p.strokeCap = Paint.Cap.BUTT }
            }
            p.alpha = 255
        }
    }

    private companion object { const val I_MOON = 0; const val I_PLANE = 1; const val I_CHART = 2; const val I_CAMERA = 3; const val I_MIXER = 4; const val I_HOME = 5; const val I_POWER = 6; const val I_ZOOM = 7; const val I_REC = 8 }
}

/** each app's own volume (through ShellMain, with the helper): kept per app and put back when the app's sound restarts */
object AppVolume {
    class App(val pkg: String, val uid: Int, val label: String, val icon: Bitmap?)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "appvol") }
    private val main = Handler(Looper.getMainLooper())
    private val STEPS = floatArrayOf(0f, 0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1f)

    fun get(pkg: String) = Prefs.p.getFloat("appvol:$pkg", 1f)
    private fun shell(ctx: Context, args: String): String? =
        Adb.exec("CLASSPATH=${ctx.applicationInfo.sourceDir} app_process /system/bin ${ShellMain::class.java.name} $args", 6000)

    /** the apps playing sound right now */
    fun playing(ctx: Context, done: (List<App>) -> Unit) {
        io.execute {
            val uids = shell(ctx, "list")?.lines()?.mapNotNull { it.trim().toIntOrNull() }?.distinct() ?: emptyList()
            val pm = ctx.packageManager
            val apps = uids.filter { it >= 10000 }.mapNotNull { uid ->
                val pkg = pm.getPackagesForUid(uid)?.firstOrNull() ?: return@mapNotNull null
                val ai = try { pm.getApplicationInfo(pkg, 0) } catch (_: Exception) { return@mapNotNull null }
                val icon = try {
                    val dr = pm.getApplicationIcon(ai); val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                    val cv = Canvas(b); dr.setBounds(0, 0, 96, 96); dr.draw(cv); b
                } catch (_: Exception) { null }
                App(pkg, uid, pm.getApplicationLabel(ai).toString(), icon)
            }
            main.post { done(apps) }
        }
    }
    fun step(ctx: Context, a: App, d: Int) {
        val i = STEPS.indices.minByOrNull { abs(STEPS[it] - get(a.pkg)) } ?: 10
        val v = STEPS[(i + d).coerceIn(0, STEPS.size - 1)]
        Prefs.p.edit().putFloat("appvol:${a.pkg}", v).apply()
        io.execute { shell(ctx, "set ${a.uid} $v") }
    }
    /** apps you turned down get their volume again (a new song or sound can start at full volume) */
    fun reapply(ctx: Context) {
        val set = Prefs.p.all.filter { it.key.startsWith("appvol:") && (it.value as? Float ?: 1f) < 0.999f }
        if (set.isEmpty()) return
        for ((k, v) in set) {
            val pkg = k.removePrefix("appvol:")
            val uid = try { ctx.packageManager.getApplicationInfo(pkg, 0).uid } catch (_: Exception) { continue }
            shell(ctx, "set $uid ${v as Float}")
        }
    }
}
