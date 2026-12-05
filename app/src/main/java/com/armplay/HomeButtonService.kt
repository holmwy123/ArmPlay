package com.armplay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Two jobs, both off until you use them:
 *  1. The controller's Home / Guide button opens ArmPlay from anywhere.
 *  2. Mouse mode (hold Select + Start, like WinPlay's View + Menu): the controller drives a pointer over any app.
 *     Left stick moves, right stick scrolls, A taps (hold + move drags), X long-presses, B is Back.
 * When mouse mode is off, every other button goes straight to your game untouched.
 */
class HomeButtonService : AccessibilityService() {
    companion object { @Volatile var instance: HomeButtonService? = null }
    private val ui = Handler(Looper.getMainLooper())
    val loading by lazy { LoadingCover(this) }       // ArmPlay's loading screen over the emulator while it starts
    val quick by lazy { QuickMenu(this) }            // hold Home: the quick menu; Select + Y: the performance display

    private var watch: SessionWatch? = null      // phone temperature during a session, and achievement banners
    /** Android sends every controller button through this service while it reads keys (that is what makes Home / mouse mode work), which can add a delay in games. Off = buttons go straight to the game. */
    fun applyKeyFilter() {
        try {
            val on = Prefs.p.getBoolean("padShortcuts", true)
            serviceInfo = serviceInfo?.also { it.flags = if (on) it.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS else it.flags and android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv() }
            if (!on) mouseOff(false)
        } catch (_: Exception) {}
    }
    override fun onServiceConnected() { super.onServiceConnected(); listenReady(); applyKeyFilter(); Prefs.init(this); watch = SessionWatch(this).also { it.start() }; instance = this
        Adb.init(this); Adb.ensure { quick.restore() }; Adb.keepHelperOn(this) }
    /** ArmPlay's own game says its first picture is up (it waits, paused, while this loading screen fades away) */
    private val gameReady = object : android.content.BroadcastReceiver() { override fun onReceive(c: android.content.Context?, i: android.content.Intent?) { loading.hide(true) } }
    private var readyOn = false
    private val emuSpeed = object : android.content.BroadcastReceiver() { override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
        Perf.emuSpeed = i?.getFloatExtra("speed", -1f) ?: -1f; Perf.emuFps = i?.getFloatExtra("fps", -1f) ?: -1f
        Perf.emuMs = i?.getFloatExtra("emuMs", -1f) ?: -1f; Perf.emuMax = i?.getFloatExtra("emuMax", -1f) ?: -1f; Perf.emuBudget = i?.getFloatExtra("budget", 16.7f) ?: 16.7f
        Perf.emuAt = android.os.SystemClock.uptimeMillis() } }
    private fun listenReady() { if (readyOn) return; readyOn = true; try {
        registerReceiver(gameReady, android.content.IntentFilter(PlayActivity.READY), android.content.Context.RECEIVER_NOT_EXPORTED)
        registerReceiver(emuSpeed, android.content.IntentFilter(PlayActivity.SPEED), android.content.Context.RECEIVER_NOT_EXPORTED)
    } catch (_: Exception) { readyOn = false } }
    override fun onDestroy() { if (readyOn) try { unregisterReceiver(gameReady); unregisterReceiver(emuSpeed) } catch (_: Exception) { }; instance = null; loading.hide(false); quick.close(); watch?.stop(); mouseOff(false); super.onDestroy() }
    // which app is in front (only its package name): lets the Home button behave differently inside Moonlight
    private var fgPkg: String? = null
    private var gameFront = false
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) loading.onEvent(event)
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) event.packageName?.toString()?.let {
            if (it != "com.android.systemui") fgPkg = it
            // ArmPlay's own emulator in front: no mouse mode there (Select + Start opens the game's menu instead)
            // (only screens count: ArmPlay's own overlays, like the loading cover and the performance display, also send these, and
            // used to make it look as if the game had gone)
            val cls = event.className?.toString() ?: ""
            if (it == packageName) { if (cls.endsWith("Activity")) { gameFront = cls == PlayActivity::class.java.name; if (gameFront && mouse) mouseOff(false) } }
            else if (it != "com.android.systemui") gameFront = false
            // My PC was just started: once the stream is up, remind about the volume tap (Moonlight's phone rumble needs it)
            if (inMoonlight() && System.currentTimeMillis() - Prefs.p.getLong("pcLaunchAt", 0) < 60_000) {
                Prefs.p.edit().putLong("pcLaunchAt", 0).apply()
                ui.postDelayed({ Toast.makeText(this, "Tap volume once to turn on rumble", Toast.LENGTH_LONG).show() }, 4000)
            }
        }
    }
    private val longHome = Runnable { openArmPlay() }
    private var homeHeld = false
    private val holdHome = Runnable { homeHeld = true; quick.show() }
    private fun inMoonlight() = fgPkg != null && fgPkg in Emus.MOONLIGHT.packages

    override fun onInterrupt() {}

    private fun isPad(e: KeyEvent): Boolean {
        if ((e.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (e.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) return true
        // a controller's D-pad buttons arrive marked "D-pad" rather than "gamepad": still the controller
        val dev = e.device ?: return false
        return (e.source and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD && (dev.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
    }

    // ---------------------------------------------------------------- keys
    private var selDown = false; private var startDown = false
    private var comboUsed = false                       // Select/Start were part of the on/off combo: swallow their release
    private var swallowUps = false                      // turning mouse mode OFF: those presses were ours, so their releases are too
    private val comboHold = Runnable { if (gameFront) return@Runnable; comboUsed = true; swallowUps = mouse; if (mouse) mouseOff(true) else mouseOn() }
    private var padId = -1

    override fun onKeyEvent(e: KeyEvent): Boolean {
        if (!isPad(e)) return false
        padId = e.deviceId
        val down = e.action == KeyEvent.ACTION_DOWN
        val k = e.keyCode
        if (quick.open()) return quick.key(e)          // the quick menu has the controller while it's open

        // Home / Guide: ArmPlay
        if (k == KeyEvent.KEYCODE_BUTTON_MODE) {
            // streaming your PC in Moonlight: a quick press goes to the PC (WinPlay's Home); hold it to come back to ArmPlay
            if (!mouse && fgPkg != null && fgPkg in Emus.MOONLIGHT.packages) {
                if (down && e.repeatCount == 0) ui.postDelayed(longHome, 700) else if (!down) ui.removeCallbacks(longHome)
                return false
            }
            // a press: ArmPlay. Held: the quick menu over the game
            if (down && e.repeatCount == 0) { homeHeld = false; ui.postDelayed(holdHome, 550) }
            else if (!down) { ui.removeCallbacks(holdHome); if (!homeHeld) openArmPlay(); homeHeld = false }
            return true
        }
        return onKeyRest(e, down, k)
    }

    // ---------------------------------------------------------------- screenshots
    private var shotAt = 0L; private var volAt = 0L
    fun screenshotNow() = screenshot()
    /** a clip: the next 15 seconds of the game's screen, recorded by the phone's own screen recorder through the helper
     *  (nothing runs before you ask, so the game never pays for it). Saved in Movies > ArmPlay > the game's name */
    @Volatile var clipping = false
    fun clipNow() {
        if (clipping) return
        if (!Adb.ready()) { watch?.banner("Recording needs the helper", "Settings \u203A Wireless debugging helper", "", null); return }
        clipping = true
        val live = Sessions.liveId() != null
        val name = (if (live) Prefs.p.getString("live:name", null) else null)
            ?: fgPkg?.let { p -> try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { null } }
            ?: "Clips"
        val disp = if (live) Prefs.p.getInt("live:display", android.view.Display.DEFAULT_DISPLAY) else android.view.Display.DEFAULT_DISPLAY
        buzz(Rumble.Fx.CLICK)
        watch?.banner("Recording the next 15 seconds", name, "", null)
        Thread {
            var ok = false
            val folder = Shots.folder(name).replace("'", "")
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date())
            val rel = "Movies/ArmPlay/$folder/Clip $stamp.mp4"
            try {
                // a game on the TV (its own screen): record that screen, not the phone's (screenrecord wants the TV's hardware id)
                var dflag = ""
                if (disp != android.view.Display.DEFAULT_DISPLAY) {
                    val ids = Regex("Display (\\d+)").findAll(Adb.exec("dumpsys SurfaceFlinger --display-id", 4000) ?: "").map { it.groupValues[1] }.toList()
                    ids.getOrNull(1)?.let { dflag = "--display-id $it " }
                }
                Adb.exec("mkdir -p '/sdcard/Movies/ArmPlay/$folder'", 4000)
                // its own stream (not the helper's queue): it stays open the whole 15 seconds
                Adb.stream("screenrecord --time-limit 15 --bit-rate 16000000 $dflag'/sdcard/$rel'")?.let { st -> try { st.openInputStream().use { it.readBytes() } } finally { try { st.close() } catch (_: Exception) { } } }
                val f = java.io.File(android.os.Environment.getExternalStorageDirectory(), rel)
                ok = f.exists() && f.length() > 0
                if (ok) android.media.MediaScannerConnection.scanFile(this, arrayOf(f.path), arrayOf("video/mp4"), null)
            } catch (_: Exception) { }
            clipping = false
            ui.post { buzz(Rumble.Fx.CLICK); watch?.banner(if (ok) "Clip saved" else "Couldn\u2019t record the clip", name, if (ok) "Movies \u203A ArmPlay \u203A $folder" else "", null) }
        }.start()
    }
    /** the app in front right now (the quick menu and performance display measure it) */
    fun frontPackage(): String? = fgPkg?.takeIf { it != packageName }
    /** a small, quiet notification over the game (from ArmPlay's notification reader) */
    fun miniNote(app: String, text: String, icon: android.graphics.Bitmap?) { watch?.mini(app, text, icon) }
    fun openArmPlayNow() = openArmPlay()
    private fun screenshot() {
        val now = SystemClock.uptimeMillis(); if (now - shotAt < 1200) return; shotAt = now
        val live = Sessions.liveId() != null
        val name = (if (live) Prefs.p.getString("live:name", null) else null)
            ?: fgPkg?.let { p -> try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { null } }
            ?: "Screenshots"
        val disp = if (live) Prefs.p.getInt("live:display", android.view.Display.DEFAULT_DISPLAY) else android.view.Display.DEFAULT_DISPLAY
        try {
            takeScreenshot(disp, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    val hw = android.graphics.Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                    val bm = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    r.hardwareBuffer.close()
                    if (bm == null) return
                    buzz(Rumble.Fx.CLICK)
                    Thread {
                        val ok = Shots.save(this@HomeButtonService, bm, name)
                        val thumb = if (ok) android.graphics.Bitmap.createScaledBitmap(bm, 192, max(1, 192 * bm.height / max(1, bm.width)), true) else null
                        ui.post { watch?.banner(if (ok) "Screenshot saved" else "Couldn\u2019t save the screenshot", name,
                            if (ok) "Pictures \u203A ArmPlay \u203A ${Shots.folder(name)}" else "", thumb) }
                    }.start()
                }
                override fun onFailure(code: Int) {
                    ui.post { Toast.makeText(this@HomeButtonService, "Couldn\u2019t take a screenshot. Switch the ArmPlay Home button off and on in Accessibility", Toast.LENGTH_LONG).show() }
                }
            })
        } catch (_: Exception) {}
    }

    private fun openArmPlay() {
                val i = Intent(this, MainActivity::class.java)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                i.putExtra(MainActivity.EXTRA_FROM_HOME_BUTTON, true)
                val asked = SystemClock.uptimeMillis()
                try { startActivity(i) } catch (_: Exception) {}
                // the phone blocked it: the wireless-debugging helper opens it instead (like a computer running adb would)
                ui.postDelayed({
                    if (MainActivity.resumedAt < asked && Adb.ready())
                        Adb.run("am start -n $packageName/${MainActivity::class.java.name} --ez ${MainActivity.EXTRA_FROM_HOME_BUTTON} true -f 0x30020000")
                }, 600)
                // if ArmPlay still didn't come up, say what to allow, instead of silently doing nothing
                ui.postDelayed({
                    if (MainActivity.resumedAt < asked) Toast.makeText(this,
                        "Your phone blocked ArmPlay from opening. In ArmPlay: Settings > Home button setup", Toast.LENGTH_LONG).show()
                }, 2200)
    }

    private fun onKeyRest(e: KeyEvent, down: Boolean, k: Int): Boolean {

        // inside Moonlight, Select + Start belongs to the PC (WinPlay's own mouse mode), so ArmPlay stays out of it
        if (!mouse && inMoonlight()) { ui.removeCallbacks(comboHold); selDown = false; startDown = false; return false }

        // Volume: hold Start (right thumb) or Select, then D-pad up / down (held: keeps going), left: mute.
        // Many controllers send their D-pad as an axis, which Android never shows to ArmPlay in a game, so with Start held the shoulder buttons do it too: R1 up, L1 down.
        val vUp = k == KeyEvent.KEYCODE_DPAD_UP || (startDown && !selDown && k == KeyEvent.KEYCODE_BUTTON_R1)
        val vDown = k == KeyEvent.KEYCODE_DPAD_DOWN || (startDown && !selDown && k == KeyEvent.KEYCODE_BUTTON_L1)
        if (!mouse && (selDown || startDown) && (vUp || vDown || k == KeyEvent.KEYCODE_DPAD_LEFT)) {
            if (down) {
                val now = SystemClock.uptimeMillis()
                if (e.repeatCount == 0 || now - volAt > 90) {
                    volAt = now
                    val am = getSystemService(android.media.AudioManager::class.java)
                    when {
                        vUp -> am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
                        vDown -> am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
                        else -> if (e.repeatCount == 0) am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_TOGGLE_MUTE, android.media.AudioManager.FLAG_SHOW_UI)
                    }
                    buzz(Rumble.Fx.TICK)
                }
            }
            return true
        }
        // Select + Y (the left-hand buttons, like WinPlay's): the performance display on / off
        if (!mouse && k == KeyEvent.KEYCODE_BUTTON_Y && selDown) {
            if (down && e.repeatCount == 0) { quick.hudOn = !quick.hudOn; buzz(Rumble.Fx.CLICK) }
            return true
        }
        // Select + R1: screenshot (saved to Pictures/ArmPlay/<game>)
        if (!mouse && k == KeyEvent.KEYCODE_BUTTON_R1 && selDown) {
            if (down && e.repeatCount == 0) screenshot()
            return true
        }

        // hold Select + Start for 0.6 s: mouse mode on / off
        if (k == KeyEvent.KEYCODE_BUTTON_SELECT || k == KeyEvent.KEYCODE_BUTTON_START) {
            if (e.repeatCount == 0) {
                if (k == KeyEvent.KEYCODE_BUTTON_SELECT) selDown = down else startDown = down
                if (selDown && startDown && !gameFront) ui.postDelayed(comboHold, 600) else ui.removeCallbacks(comboHold)
            }
            if (!down && comboUsed) {
                val eat = swallowUps
                if (!selDown && !startDown) { comboUsed = false; swallowUps = false }
                return eat          // turning it ON: the game saw the presses, so it gets the releases too (no stuck buttons)
            }
            if (!mouse) return false
        }
        if (!mouse) return false
        return mouseKey(e, down, k)
    }

    // ---------------------------------------------------------------- mouse mode
    private var mouse = false
    private var hidMouse = false                                // mouse mode as a real virtual mouse (helper), not ArmPlay's own pointer
    private var hBtn = 0; private var hRemX = 0f; private var hRemY = 0f; private var hWheel = 0f
    private fun hidSend(dx: Int, dy: Int, wheel: Int) = MouseHid.report(hBtn, dx, dy, wheel)
    // one see-through layer per screen (phone + any external display). The pointer is drawn on the screen it's on;
    // every layer can catch the sticks, so it keeps working whichever screen Android treats as "in front".
    private inner class Screen(val id: Int, val wm: WindowManager, val view: PointerView, val w: Float, val h: Float)
    private val screens = ArrayList<Screen>()
    private var cur = 0                                         // index into screens
    private var px = 0f; private var py = 0f                  // pointer position on that screen (pixels)
    private val sw get() = screens.getOrNull(cur)?.w ?: 1080f
    private val sh get() = screens.getOrNull(cur)?.h ?: 2400f
    private var lx = 0f; private var ly = 0f; private var rx = 0f; private var ry = 0f; private var lt = 0f
    private var dpx = 0; private var dpy = 0
    private var aDownAt = 0L; private var aStartX = 0f; private var aStartY = 0f; private var aMoved = false; private var aHeld = false
    private var scrollAcc = 0f; private var scrollAccX = 0f; private var lastFrame = 0L
    private var edgePush = 0f                                   // how hard you've pushed against a screen edge (to cross to the next screen)

    private fun buzz(fx: Rumble.Fx) = Rumble.play(this, fx, padId, true)

    private val displays by lazy { getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager }
    private val displayWatch = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) { if (mouse) rebuildScreens(true) }
        override fun onDisplayRemoved(id: Int) { if (mouse) rebuildScreens(false) }
        override fun onDisplayChanged(id: Int) {}
    }

    private fun addScreen(d: android.view.Display): Screen? = try {
        val ctx = if (d.displayId == android.view.Display.DEFAULT_DISPLAY) this
                  else createWindowContext(d, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
        val wm = ctx.getSystemService(WindowManager::class.java)
        val b = wm.currentWindowMetrics.bounds
        val v = PointerView(ctx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // touches pass through to the app underneath; the window still takes focus so the sticks reach us
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        wm.addView(v, lp)
        v.isFocusable = true; v.isFocusableInTouchMode = true; v.requestFocus()
        Screen(d.displayId, wm, v, b.width().toFloat(), b.height().toFloat())
    } catch (_: Exception) { null }

    private fun removeScreens() {
        for (sc in screens) try { sc.wm.removeView(sc.view) } catch (_: Exception) {}
        screens.clear()
    }

    /** phone first, then external displays. jumpToNew: a display was just plugged in, so the pointer goes there */
    private fun rebuildScreens(jumpToNew: Boolean) {
        val keepId = screens.getOrNull(cur)?.id
        removeScreens()
        val list = displays.displays.filter { d ->
            d.displayId == android.view.Display.DEFAULT_DISPLAY ||
                Screens.usable(d)   // real screens only (not a phone's small rear display)
        }.sortedBy { if (it.displayId == android.view.Display.DEFAULT_DISPLAY) 0 else 1 }
        for (d in list) addScreen(d)?.let { screens.add(it) }
        cur = if (jumpToNew || keepId == null) screens.size - 1 else screens.indexOfFirst { it.id == keepId }.takeIf { it >= 0 } ?: 0
        cur = cur.coerceIn(0, max(0, screens.size - 1))
        px = sw / 2; py = sh / 2
        screens.forEach { it.view.invalidate() }
    }

    /** move the pointer to another screen (edge crossing or a stick click) */
    private fun goScreen(to: Int, fromRight: Boolean?) {
        if (screens.size < 2) return
        val n = (to + screens.size) % screens.size
        if (n == cur) return
        val ry = py / sh
        val old = cur; cur = n; aHeld = false
        px = when (fromRight) { true -> sw - 2f; false -> 1f; null -> sw / 2 }
        py = if (fromRight == null) sh / 2 else ry * sh
        screens.getOrNull(old)?.view?.invalidate(); screens[cur].view.requestFocus()
        buzz(Rumble.Fx.CLICK)
    }

    private fun mouseOn() {
        if (mouse) return
        mouse = true
        rebuildScreens(true)                    // starts on the external display when one is connected
        if (screens.isEmpty()) { mouse = false; return }
        hidMouse = false; hBtn = 0; hRemX = 0f; hRemY = 0f; hWheel = 0f
        if (MouseHid.usable()) Thread { val ok = MouseHid.start(); ui.post { if (mouse) { hidMouse = ok; screens.forEach { it.view.invalidate() } } } }.start()
        try { displays.registerDisplayListener(displayWatch, ui) } catch (_: Exception) {}
        lastFrame = 0; Choreographer.getInstance().postFrameCallback(frame)
        buzz(Rumble.Fx.HEAVY)
        val where = if (screens.size > 1) " \u2022 on the external display" else ""
        Toast.makeText(this, "Mouse mode on$where \u2022 hold Select + Start to turn it off", Toast.LENGTH_SHORT).show()
    }

    private fun mouseOff(announce: Boolean) {
        if (!mouse) return
        mouse = false
        Choreographer.getInstance().removeFrameCallback(frame)
        try { displays.unregisterDisplayListener(displayWatch) } catch (_: Exception) {}
        removeScreens()
        if (hidMouse) { hidSend(0, 0, 0); hBtn = 0 }
        hidMouse = false; MouseHid.stop()
        lx = 0f; ly = 0f; rx = 0f; ry = 0f; lt = 0f; dpx = 0; dpy = 0
        if (announce) { buzz(Rumble.Fx.CLICK); Toast.makeText(this, "Mouse mode off", Toast.LENGTH_SHORT).show() }
    }

    private fun mouseKey(e: KeyEvent, down: Boolean, k: Int): Boolean {
        val first = e.repeatCount == 0
        when (k) {
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_R2 -> if (hidMouse) {
                if (first || !down) { hBtn = if (down) hBtn or 1 else hBtn and 1.inv(); hidSend(0, 0, 0); if (!down) buzz(Rumble.Fx.CLICK) }
            } else {
                if (down && first) { aDownAt = SystemClock.uptimeMillis(); aStartX = px; aStartY = py; aMoved = false; aHeld = true }
                else if (!down && aHeld) {
                    aHeld = false
                    val held = SystemClock.uptimeMillis() - aDownAt
                    when {
                        aMoved -> swipe(aStartX, aStartY, px, py, held.coerceIn(150, 1500))    // drag
                        held > 550 -> press(px, py, 650)                                        // held still: long-press
                        else -> press(px, py, 40)                                               // tap
                    }
                    buzz(Rumble.Fx.CLICK)
                }
            }
            KeyEvent.KEYCODE_BUTTON_X -> if (hidMouse) { if (first || !down) { hBtn = if (down) hBtn or 2 else hBtn and 2.inv(); hidSend(0, 0, 0); if (!down) buzz(Rumble.Fx.CLICK) } }
                else if (down && first) { press(px, py, 650); buzz(Rumble.Fx.CLICK) }
            KeyEvent.KEYCODE_BUTTON_B -> if (down && first) { performGlobalAction(GLOBAL_ACTION_BACK); buzz(Rumble.Fx.TICK) }
            KeyEvent.KEYCODE_BUTTON_Y -> if (down && first) { performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); buzz(Rumble.Fx.TICK) }
            KeyEvent.KEYCODE_BUTTON_START -> if (!down && !comboUsed) { performGlobalAction(GLOBAL_ACTION_HOME); buzz(Rumble.Fx.TICK) }
            KeyEvent.KEYCODE_BUTTON_SELECT -> if (!down && !comboUsed) { performGlobalAction(GLOBAL_ACTION_RECENTS); buzz(Rumble.Fx.TICK) }
            KeyEvent.KEYCODE_BUTTON_L2 -> lt = if (down) 1f else 0f
            KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR -> if (hidMouse) { if (first || !down) { hBtn = if (down) hBtn or 4 else hBtn and 4.inv(); hidSend(0, 0, 0) } }
                else if (down && first) goScreen(cur + 1, null)   // stick click: next screen
            KeyEvent.KEYCODE_DPAD_LEFT -> dpx = if (down) -1 else 0
            KeyEvent.KEYCODE_DPAD_RIGHT -> dpx = if (down) 1 else 0
            KeyEvent.KEYCODE_DPAD_UP -> dpy = if (down) -1 else 0
            KeyEvent.KEYCODE_DPAD_DOWN -> dpy = if (down) 1 else 0
        }
        return true          // in mouse mode the controller is ours
    }

    /** sticks arrive at the overlay (it has focus while mouse mode is on) */
    fun onStick(e: MotionEvent) {
        fun dz(v: Float) = if (abs(v) < 0.15f) 0f else v
        lx = dz(e.getAxisValue(MotionEvent.AXIS_X)); ly = dz(e.getAxisValue(MotionEvent.AXIS_Y))
        val dev = e.device
        val useZ = dev?.getMotionRange(MotionEvent.AXIS_RZ, e.source)?.let { it.min < -0.5f } ?: true
        rx = dz(e.getAxisValue(if (useZ) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX))
        ry = dz(e.getAxisValue(if (useZ) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY))
        lt = max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE))
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X); val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
        dpx = if (hx > 0.5f) 1 else if (hx < -0.5f) -1 else 0
        dpy = if (hy > 0.5f) 1 else if (hy < -0.5f) -1 else 0
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(nanos: Long) {
            if (!mouse) return
            val now = nanos / 1_000_000
            val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
            lastFrame = now
            val slow = 1f - 0.7f * lt.coerceIn(0f, 1f)
            if (hidMouse) {
                // the real mouse: Android moves its own pointer by what is sent here (counts of pixels, with its pointer-speed setting on top)
                val spd = floatArrayOf(0.5f, 0.8f, 1.2f)[Prefs.pointerSpeed.coerceIn(0, 2)] * min(sw, sh) * 1.0f
                var mx = lx; var my = ly
                val mm = hypot(mx, my).coerceAtMost(1f)
                if (mm > 0f) { val cv = mm * mm; mx = mx / hypot(lx, ly) * cv; my = my / hypot(lx, ly) * cv } else { mx = 0f; my = 0f }
                mx += dpx * 0.25f; my += dpy * 0.25f
                hRemX += mx * spd * slow * dt; hRemY += my * spd * slow * dt
                val ix = hRemX.toInt(); val iy = hRemY.toInt(); hRemX -= ix; hRemY -= iy
                hWheel += -ry * dt * 9f
                val iw = hWheel.toInt(); hWheel -= iw
                if (ix != 0 || iy != 0 || iw != 0) hidSend(ix, iy, iw)
                if (ry == 0f) hWheel = 0f
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            val speed = floatArrayOf(0.7f, 1f, 1.5f)[Prefs.pointerSpeed.coerceIn(0, 2)] * min(sw, sh) * 1.6f   // px per second at full tilt
            val m = hypot(lx, ly).coerceAtMost(1f)
            if (m > 0f) {
                val curve = m * m                                  // gentle near the centre, fast at the edge
                px += lx / m * curve * speed * slow * dt; py += ly / m * curve * speed * slow * dt
            }
            if (dpx != 0 || dpy != 0) { px += dpx * speed * 0.25f * slow * dt; py += dpy * speed * 0.25f * slow * dt }
            // push past the left/right edge to cross to the next screen (phone <-> external display)
            if (screens.size > 1 && !aHeld) {
                val pushing = (px < 0f && lx < -0.5f) || (px > sw - 1 && lx > 0.5f)
                edgePush = if (pushing) edgePush + dt else 0f
                if (edgePush > 0.12f) { edgePush = 0f; if (px < 0f) goScreen(cur - 1, true) else goScreen(cur + 1, false) }
            }
            px = px.coerceIn(0f, sw - 1); py = py.coerceIn(0f, sh - 1)
            if (aHeld && hypot(px - aStartX, py - aStartY) > 24) aMoved = true

            // right stick: scroll by short swipes at the pointer
            scrollAcc += ry * dt * 6f; scrollAccX += rx * dt * 6f
            if (abs(scrollAcc) >= 1f || abs(scrollAccX) >= 1f) {
                val dist = min(sw, sh) * 0.22f * slow
                val dy = if (abs(scrollAcc) >= 1f) -Math.signum(scrollAcc) * dist else 0f
                val dx = if (abs(scrollAccX) >= 1f && abs(rx) > 0.55f) -Math.signum(scrollAccX) * dist else 0f
                scrollAcc = 0f; scrollAccX = 0f
                if (dx != 0f || dy != 0f) {
                    val sx = px.coerceIn(dist, sw - dist); val sy = py.coerceIn(dist, sh - dist)
                    swipe(sx, sy, sx + dx, sy + dy, 110)
                }
            }
            if (rx == 0f && ry == 0f) { scrollAcc = 0f; scrollAccX = 0f }
            screens.getOrNull(cur)?.view?.invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // taps and swipes go to the screen the pointer is on
    private fun gesture(p: Path, ms: Long) {
        val b = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, ms))
        screens.getOrNull(cur)?.let { b.setDisplayId(it.id) }
        try { dispatchGesture(b.build(), null, null) } catch (_: Exception) {}
    }
    private fun press(x: Float, y: Float, ms: Long) = gesture(Path().apply { moveTo(x, y) }, ms)
    private fun swipe(x0: Float, y0: Float, x1: Float, y1: Float, ms: Long) = gesture(Path().apply { moveTo(x0, y0); lineTo(x1, y1) }, ms)

    /** the pointer: a white arrow with a dark edge, drawn on a see-through window over everything */
    inner class PointerView(ctx: Context) : View(ctx) {
        private val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val edgeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101218.toInt(); style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
        private val arrow = Path()
        override fun onDraw(c: Canvas) {
            if (screens.getOrNull(cur)?.view !== this || hidMouse) return          // (the real mouse has Android's own pointer)
            val s = resources.displayMetrics.density * 22f
            edgeP.strokeWidth = s * 0.09f
            arrow.reset()
            arrow.moveTo(px, py); arrow.lineTo(px, py + s); arrow.lineTo(px + s * 0.27f, py + s * 0.74f)
            arrow.lineTo(px + s * 0.47f, py + s * 1.12f); arrow.lineTo(px + s * 0.62f, py + s * 1.05f)
            arrow.lineTo(px + s * 0.43f, py + s * 0.68f); arrow.lineTo(px + s * 0.78f, py + s * 0.68f); arrow.close()
            c.drawPath(arrow, fillP); c.drawPath(arrow, edgeP)
        }
        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            if ((e.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) { onStick(e); return true }
            return super.onGenericMotionEvent(e)
        }
    }
}
