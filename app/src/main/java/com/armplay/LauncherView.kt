package com.armplay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.view.*
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.*

/**
 * The whole ArmPlay screen, drawn by hand on one View: no layouts, no RecyclerView, no image library.
 * It only redraws while something is moving; when nothing moves it costs nothing.
 *
 * Everything works two ways:
 *   controller: D-pad / left stick move, A select, B back, X options, Y filter, L1/R1 tabs, Start settings
 *   touch:      tap to select, tap again (or the Play button) to start, swipe to scroll, long-press for options
 */
@SuppressLint("ViewConstructor")
class LauncherView(private val act: MainActivity) : View(act) {

    // ------------------------------------------------------------ state
    private var all: List<Game> = emptyList()
    private var home: List<Game> = emptyList()      // recent + favourites, then the rest
    private var lib: List<Game> = emptyList()       // sorted + filtered
    private var scanned = false
    private var filter: String? = null              // system id, or null for everything

    private var tab = 0                              // 0 Home, 1 Library
    private var zone = 1                             // 0 top bar, 1 content
    private var topSel = 0                           // 0 Home, 1 Library, 2 Settings
    private var homeSel = 0
    private var homeBtn = -1                         // -1 the card, 0 Play, 1 Options (controller: down from the card)
    private var libSel = 0
    private var hdrSel = 0                           // Library header (zone 2): 0 Sort, 1 Filter

    // Library layout: rows of games, with a header row per console when sorted by System
    private class LRow(val y: Float, val header: String?, val start: Int, val count: Int)
    private var lrows: List<LRow> = emptyList()
    private var libTotalH = 0f
    private fun libHdrRowH() = 38 * u
    private fun layoutLib() {
        val cols = libCols(); val out = ArrayList<LRow>(); var y = 0f
        var i = 0
        val sections = Prefs.sort == 1 && filter == null
        while (i < lib.size) {
            var end = lib.size
            if (sections) {
                val sys = lib[i].system; end = i
                while (end < lib.size && lib[end].system == sys) end++
                val n = end - i
                out.add(LRow(y, "${Systems.byId(sys)?.name ?: sys}\u0000$n", -1, 0)); y += libHdrRowH()
            }
            var k = i
            while (k < end) { val c = min(cols, end - k); out.add(LRow(y, null, k, c)); y += libRowH(); k += c }
            i = end
        }
        lrows = out; libTotalH = y
    }
    private fun rowIndexOf(i: Int): Int = lrows.indexOfFirst { it.header == null && i >= it.start && i < it.start + it.count }
    private var setup = false                        // no file access yet

    // animation
    private var scroll = 0f                          // home carousel position (in cards)
    private var libY = 0f; private var libYTarget = 0f
    private var tabX = 0f                            // 0..1 pill slide between tabs
    private var bgFade = 1f
    private var bgPrev: Game? = null; private var bgCur: Game? = null
    private var launchA = 0f; private var launchGame: Game? = null; private var launchEmu: String? = null; private var launchOn = false
    private var lastFrame = 0L

    // menus (settings, game options, pickers) are a stack of simple lists
    private class Item(val label: String, val value: (() -> String?)? = null, val sub: String? = null,
                       val left: (() -> Unit)? = null, val right: (() -> Unit)? = null, val pick: (() -> Unit)? = null,
                       val dot: (() -> Boolean)? = null)   // dot: a yellow dot on the tile (something new)
    private class Menu(val title: String, val items: List<Item>) { var sel = 0; var top = 0f; var topTarget = 0f; var follow = true }  // follow: keep the selected row in view (controller); off while you scroll with a finger
    private val menus = ArrayList<Menu>()
    private var menuA = 0f

    // the Settings page: categories down the left, settings as tiles in columns on the right (fits a wide, short screen)
    private class SetPage(val cats: List<Pair<String, List<Item>>>) { var cat = 0; var col = 0; var sel = 0; var top = 0f; var topTarget = 0f; var follow = true }
    private var setPage: SetPage? = null

    // art picker (Options > Choose cover / Choose background), like WinPlay
    private class Picker(val g: Game, val kind: Int, val opts: List<Art.Opt>) {
        var sel = 0; var top = 0f; var topTarget = 0f; val thumbs = HashMap<Int, Bitmap>()
    }
    private var picker: Picker? = null
    private val thumbPool = Executors.newFixedThreadPool(3)

    // your own picture for a cover / background: moved and zoomed into the right shape before it's saved
    private class Crop(val g: Game, val kind: Int, val bm: Bitmap, val restore: FloatArray? = null, val fromOrig: Boolean = false) {
        var s = 1f; var ox = 0f; var oy = 0f; var fit = false; var ready = false
        var vx = 0f; var vy = 0f                                     // controller stick (continuous)
        val tiny: Bitmap = Bitmap.createScaledBitmap(bm, 6, 9, true)  // its colours, blurred, behind "fit whole picture"
    }
    private var cropper: Crop? = null

    // a game's own page (X / long-press / Options): its cover and stats on the left, everything you can do as tiles in sections
    private class GPSec(val title: String, val items: List<Item>, val wide: Boolean = false)
    private class GamePage(val g: Game, val secs: List<GPSec>) {
        val items = secs.flatMap { it.items }
        var sel = 0; var top = 0f; var topTarget = 0f; var follow = true
        var xs = FloatArray(0); var ys = FloatArray(0); var ws = FloatArray(0); var rowOf = IntArray(0); var colOf = IntArray(0)
        val heads = ArrayList<Pair<String, Float>>(); var totalH = 0f; var layoutKey = ""
    }
    private var gamePage: GamePage? = null

    // RetroAchievements: the game's list (Options > Achievements)
    private class AchView(val g: Game) { var sel = 0; var top = 0f; var topTarget = 0f; var follow = true }
    private var achView: AchView? = null

    private var toastText: String? = null; private var toastUntil = 0L

    private var padMode = false                      // last input came from a controller -> show button hints
    private val ui = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------ sizes (everything in u: 1u = 1/360 of the short side)
    private var u = 3f
    private var W = 0f; private var H = 0f
    private val topH get() = 50 * u
    private val hintH get() = if (padMode) 30 * u else 0f
    private val barH get() = 44 * u                 // Home: Play / Options and the button hints share this bottom strip
    private val barLift get() = 5 * u               // ...lifted a little off the bottom edge

    // ------------------------------------------------------------ paints (made once)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val art = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val blur = Paint(Paint.FILTER_BITMAP_FLAG)
    private val txt = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val bold = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.create("sans-serif", Typeface.BOLD) }
    // game names: a heavier weight, with a soft dark glow so they read on any picture
    private val heavy = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.create(Typeface.SANS_SERIF, 800, false) }
    private val semi = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.create(Typeface.SANS_SERIF, 600, false) }
    private val path = Path(); private val mtx = Matrix(); private val crop = Matrix()
    private val rf = RectF(); private val dst = FloatArray(8); private val src = FloatArray(8)
    private var shade: LinearGradient? = null

    // small Android app icons (for apps with no box art)
    private class AppArt(val icon: Bitmap, val bg: Bitmap, val full: Bitmap)   // bg: the icon's background, stretched; full: the whole icon edge to edge (square cards)
    private val icons = LruCache<String, AppArt>(48)
    private val iconPending = HashSet<String>()
    private val iconPool = Executors.newSingleThreadExecutor()

    // clock + battery, refreshed twice a minute while visible
    private var clock = ""; private var battery = -1; private var charging = false
    private val tick = object : Runnable { override fun run() { readStatus(); invalidate(); ui.postDelayed(this, 30_000) } }

    init {
        isFocusable = true; isFocusableInTouchMode = true
        setBackgroundColor(Color.BLACK)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); requestFocus(); ui.post(tick); statusStart() }

    // ---------- status corner: Wi-Fi, phone signal (+ 5G / 4G) and the controller's battery, like the phone's own bar ----------
    private var wifiLevel = -1; private var cellLevel = -1; private var cellType = ""; private var padBat = -1; private var padChg = false
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null
    private var telCb: Any? = null
    private var inputCb: android.hardware.input.InputManager.InputDeviceListener? = null

    private fun wifiLevelOf(rssi: Int): Int {
        if (rssi == android.net.NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) return 3
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager ?: return 3
        val mx = wm.maxSignalLevel.coerceAtLeast(1)
        return ((wm.calculateSignalLevel(rssi) * 3 + mx / 2) / mx).coerceIn(0, 3)
    }
    private fun netTypeLabel(net: Int, over: Int): String = when (over) {
        android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA, 4 /* NR_NSA_MMWAVE */ -> "5G"
        5 /* NR_ADVANCED */ -> "5G+"
        android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA, android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO -> "4G+"
        else -> when (net) {
            android.telephony.TelephonyManager.NETWORK_TYPE_NR -> "5G"
            android.telephony.TelephonyManager.NETWORK_TYPE_LTE -> "4G"
            android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP, android.telephony.TelephonyManager.NETWORK_TYPE_HSPA,
            android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA, android.telephony.TelephonyManager.NETWORK_TYPE_HSUPA,
            android.telephony.TelephonyManager.NETWORK_TYPE_UMTS, android.telephony.TelephonyManager.NETWORK_TYPE_TD_SCDMA,
            android.telephony.TelephonyManager.NETWORK_TYPE_EHRPD -> "3G"
            android.telephony.TelephonyManager.NETWORK_TYPE_EDGE -> "E"
            android.telephony.TelephonyManager.NETWORK_TYPE_GPRS -> "G"
            else -> ""
        }
    }
    private fun statusStart() {
        statusStop()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        if (cm != null) try {
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(n: android.net.Network, caps: android.net.NetworkCapabilities) {
                    val lv = wifiLevelOf(caps.signalStrength); ui.post { if (wifiLevel != lv) { wifiLevel = lv; invalidate() } }
                }
                override fun onLost(n: android.net.Network) { ui.post { wifiLevel = -1; invalidate() } }
            }
            cm.registerNetworkCallback(android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build(), cb)
            netCb = cb
        } catch (_: Exception) {}
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        if (tm != null && android.os.Build.VERSION.SDK_INT >= 31) {
            val withType = object : android.telephony.TelephonyCallback(), android.telephony.TelephonyCallback.SignalStrengthsListener,
                android.telephony.TelephonyCallback.DisplayInfoListener {
                override fun onSignalStrengthsChanged(ss: android.telephony.SignalStrength) { val l = ss.level; ui.post { cellLevel = l; invalidate() } }
                override fun onDisplayInfoChanged(d: android.telephony.TelephonyDisplayInfo) { val t = netTypeLabel(d.networkType, d.overrideNetworkType); ui.post { cellType = t; invalidate() } }
            }
            try { tm.registerTelephonyCallback(context.mainExecutor, withType); telCb = withType }
            catch (_: Exception) {
                // no permission for the network type: just the bars
                val barsOnly = object : android.telephony.TelephonyCallback(), android.telephony.TelephonyCallback.SignalStrengthsListener {
                    override fun onSignalStrengthsChanged(ss: android.telephony.SignalStrength) { val l = ss.level; ui.post { cellLevel = l; invalidate() } }
                }
                try { tm.registerTelephonyCallback(context.mainExecutor, barsOnly); telCb = barsOnly } catch (_: Exception) {}
            }
        }
        val im = context.getSystemService(Context.INPUT_SERVICE) as? android.hardware.input.InputManager
        if (im != null) {
            val l = object : android.hardware.input.InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(id: Int) { readPad(); invalidate() }
                override fun onInputDeviceRemoved(id: Int) { readPad(); invalidate() }
                override fun onInputDeviceChanged(id: Int) { readPad(); invalidate() }
            }
            im.registerInputDeviceListener(l, ui); inputCb = l
        }
        readStatus()
    }
    private fun statusStop() {
        try { netCb?.let { (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager)?.unregisterNetworkCallback(it) } } catch (_: Exception) {}
        netCb = null
        if (android.os.Build.VERSION.SDK_INT >= 31) try {
            (telCb as? android.telephony.TelephonyCallback)?.let { (context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager)?.unregisterTelephonyCallback(it) }
        } catch (_: Exception) {}
        telCb = null
        try { inputCb?.let { (context.getSystemService(Context.INPUT_SERVICE) as? android.hardware.input.InputManager)?.unregisterInputDeviceListener(it) } } catch (_: Exception) {}
        inputCb = null
    }
    /** the phone-state permission was just answered: listen again (now with 5G / 4G, if allowed) */
    fun statusRestart() { if (isAttachedToWindow) statusStart() }

    /** the controller's battery (the one used last, else any connected one that reports it) */
    private fun readPad() {
        padBat = -1; padChg = false
        if (android.os.Build.VERSION.SDK_INT < 31) return
        try { readPadInput() } catch (_: Exception) {}
        if (padBat < 0) padBat = Bt.padBattery(context)      // the controller only reports it over Bluetooth (like the phone's settings show it)
    }
    private fun readPadInput() {
        try {
            val ids = (listOf(lastPadId) + InputDevice.getDeviceIds().toList()).distinct()
            for (id in ids) {
                val d = InputDevice.getDevice(id) ?: continue
                if ((d.sources and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) continue
                val b = d.batteryState
                if (!b.isPresent) continue
                val cap = b.capacity
                if (cap.isNaN() || cap < 0f) continue
                padBat = (cap * 100).roundToInt().coerceIn(0, 100)
                padChg = b.status == android.hardware.BatteryState.STATUS_CHARGING
                return
            }
        } catch (_: Exception) {}
    }

    // how far in from the left/right edges things sit, so the phone's rounded corners and camera don't cut them off
    private var cornerR = 0f; private var cutL = 0f; private var cutR = 0f
    private val edge get() = max(max(18 * u, cornerR * 0.42f + 6 * u), max(cutL, cutR) + 8 * u)   // clear of corners and the camera
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val rc = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT) ?: insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)
                cornerR = rc?.radius?.toFloat() ?: 0f
            }
            insets.displayCutout?.let { cutL = it.safeInsetLeft.toFloat(); cutR = it.safeInsetRight.toFloat() }
        } catch (_: Exception) {}
        kick()
        return super.onApplyWindowInsets(insets)
    }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); ui.removeCallbacks(tick); ui.removeCallbacks(stickRepeat); statusStop() }
    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        ui.removeCallbacks(tick); if (v == VISIBLE) ui.post(tick)
        if (v == VISIBLE) { if (isAttachedToWindow && netCb == null) statusStart() } else statusStop()   // nothing listening while a game runs
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        W = w.toFloat(); H = h.toFloat()
        u = min(W, H) / 360f
        shade = LinearGradient(0f, 0f, 0f, H, intArrayOf(0x55000000, 0x22000000, 0xEE000000.toInt()), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
        Art.targetH = (cardH() * 1.05f).toInt().coerceAtLeast(200)
        layoutLib(); clampLib(); libY = libYTarget
    }

    private fun readStatus() {
        clock = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        charging = bm?.isCharging ?: false
        // mobile signal: no SIM, no bars. (Android 11 has no live callback: read it here.)
        try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            if (tm == null || tm.simState != android.telephony.TelephonyManager.SIM_STATE_READY) cellLevel = -1
            else if (telCb == null || cellLevel < 0) cellLevel = tm.signalStrength?.level ?: cellLevel
        } catch (_: Exception) {}
        readPad()
    }

    // ------------------------------------------------------------ data in
    fun setGames(list: List<Game>) {
        val keepHome = home.getOrNull(homeSel)?.id
        val keepLib = lib.getOrNull(libSel)?.id
        all = list; scanned = true
        rebuild()
        homeSel = home.indexOfFirst { it.id == keepHome }.takeIf { it >= 0 } ?: 0.coerceAtMost(home.size - 1).coerceAtLeast(0)
        libSel = lib.indexOfFirst { it.id == keepLib }.takeIf { it >= 0 } ?: 0
        if (keepHome == null) scroll = homeSel.toFloat()
        setup = false
        kick()
    }

    private fun homeLast() = home.size + 1               // the last tile on Home: All Games (home.size), then the Trophy Room
    private fun visible() = all.filter { Prefs.showHidden || !it.hidden }
    fun gameById(id: String): Game? = all.firstOrNull { it.id == id }
    /** play state changed (a game started or closed): order Home again */
    fun refresh() { rebuild(); kick() }

    private fun rebuild() {
        val v = visible()
        val pinned = v.filter { it.lastPlayed > 0 || it.favorite }
            .sortedWith(compareByDescending<Game> { it.lastPlayed }.thenByDescending { it.favorite }.thenBy { it.name.lowercase() })
        val rest = v.filter { it.lastPlayed == 0L && !it.favorite }.sortedBy { it.name.lowercase() }
        // the game that's playing first (far left), then by when you last played (My PC is ordered like any game)
        val playing = Prefs.playing
        val now = v.filter { it.id == playing }
        home = (now + (pinned + rest).filter { it.id != playing }).take(40)
        val f = v.filter { filter == null || it.system == filter }
        lib = when (Prefs.sort) {
            1 -> f.sortedWith(compareBy<Game> { sysRank(it.system) }.thenBy { sysName(it) }.thenBy { it.name.lowercase() })
            2 -> f.sortedWith(compareByDescending<Game> { it.lastPlayed }.thenBy { it.name.lowercase() })
            else -> f.sortedBy { it.name.lowercase() }
        }
        homeSel = homeSel.coerceIn(0, homeLast())          // home.size = the "All games" tile, then the Trophy Room
        libSel = libSel.coerceIn(0, max(0, lib.size - 1))
        layoutLib()
        clampLib()
    }

    fun showSetup() { setup = true; kick() }
    fun kick() { details.clear(); lastFrame = 0; postInvalidateOnAnimation() }
    private val details = HashMap<String, String>()     // "GameCube • Dolphin • 3 h played", worked out once, not every frame
    /** a game is starting / ArmPlay went to the background: let go of every picture it can load again later */
    fun releaseCaches() {
        icons.evictAll(); shotThumbs.evictAll(); wrapCache.evictAll(); details.clear()
        gallery = null; picker?.thumbs?.clear(); trophy = null; story = null
    }

    fun toast(s: String) { toastText = s; toastUntil = SystemClock.uptimeMillis() + 3800; kick(); ui.postDelayed({ kick() }, 3900) }

    fun launching(g: Game, emu: String?) { rumble(Fx.HEAVY); launchGame = g; launchEmu = emu; launchOn = true; kick() }
    fun launchingDone() { launchOn = false; launchA = 0f; kick() }

    fun homePressed() {
        menus.clear(); menuA = 0f; setPage = null; picker = null; cropper = null; achView = null; gamePage = null; trophy = null; story = null; gallery = null
        tab = 0; zone = 1; homeBtn = -1
        if (home.isNotEmpty()) homeSel = 0
        kick()
    }

    /** B / back: close a menu, leave the top bar, or go from Library back to Home */
    fun back(): Boolean {
        when {
            cropper != null -> cropper = null
            story != null -> story = null
            gallery != null -> gallery = null
            achView != null -> achView = null
            picker != null -> closePicker()
            menus.isNotEmpty() -> { menus.removeAt(menus.size - 1) }
            gamePage != null -> gamePage = null
            trophy != null -> trophy = null
            setPage != null -> closeSettings()
            homeBtn >= 0 -> homeBtn = -1
            zone == 2 -> zone = 1
            zone == 0 -> zone = 1
            tab == 1 -> { tab = 0; zone = 1 }
            else -> return false
        }
        kick(); return true
    }

    // ------------------------------------------------------------ geometry
    private fun contentTop() = topH
    private fun contentBottom() = H                    // the Library has no key at the bottom (Sort / Filter float instead)
    // as tall as fits while leaving room above for the name + platform line (and the highlight glow) without overlap
    private fun cardH() = min((H - barH - contentTop()) * 0.64f, H - barH - 8 * u - contentTop() - 84 * u) * (if (Prefs.cardShape == 1) 0.84f else 1f)   // square cards a bit smaller: more background shows
    private val sq get() = Prefs.cardShape == 1           // square cards instead of tall ones
    private fun cardW() = cardH() * (if (sq) 1f else 2f / 3f)
    private fun libCols() = 5                        // five games across
    private fun libCardW() = (W - 2 * libSide() - (libCols() - 1) * libGap()) / libCols()   // sized so five fit inside the safe sides
    private fun libCardH() = if (sq) libCardW() else libCardW() * 1.5f
    private fun libGap() = 22 * u                   // the same space between games across as from one row to the next
    private fun libSide() = max(edge, 26 * u)       // at least this much at the sides (clear of the camera)
    private fun libX0() = (W - (libCols() * libCardW() + (libCols() - 1) * libGap())) / 2   // the grid is centred
    private fun libRowH() = libCardH() + libGap()
    private fun libHeaderH() = 4 * u

    private fun clampLib() {
        if (H == 0f) return
        val view = contentBottom() - contentTop() - libHeaderH()
        val r = rowIndexOf(libSel)
        if (r >= 0) {
            val row = lrows[r]
            val rowTop = if (r > 0 && lrows[r - 1].header != null) lrows[r - 1].y else row.y   // show the console's name with its first row
            val rowBot = row.y + libRowH()
            if (rowTop < libYTarget) libYTarget = rowTop
            if (rowBot > libYTarget + view) libYTarget = rowBot - view
        }
        libYTarget = libYTarget.coerceIn(0f, maxLibY())
    }

    // ------------------------------------------------------------ drawing
    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        var moving = false
        fun ease(v: Float, t: Float, k: Float): Float {
            val n = v + (t - v) * (1f - exp(-dt * k))
            if (abs(t - n) > 0.0015f) { moving = true; return n }
            return t
        }

        if (!dragging && !flinging) scroll = ease(scroll, homeSel.toFloat(), 14f)
        if (!dragging) libY = ease(libY / u, libYTarget / u, 16f) * u
        tabX = ease(tabX, tab.toFloat(), 18f)
        menuA = ease(menuA, if (menus.isEmpty()) 0f else 1f, 20f)
        launchA = ease(launchA, if (launchOn) 1f else 0f, 16f)
        if (flinging) moving = stepFling(dt) || moving

        // background: the selected game's colours, stretched from a 4x6 grid into a soft blur
        val sel = if (tab == 0) home.getOrNull(homeSel) else lib.getOrNull(libSel)
        if (sel !== bgCur) { bgPrev = bgCur; bgCur = sel; bgFade = 0f }
        // the other screen (TV / second screen) shows the game you're on
        if (sel != null) Screens.set(sel, sel.name, detail(sel))
        else if (tab == 0 && homeSel > home.size) Screens.set(null, "Trophy Room", "Your stats, achievements and recaps")
        else Screens.set(null, "All Games", "${visible().size} games in your library")
        bgFade = ease(bgFade, 1f, 6f)
        c.drawColor(0xFF0B0D12.toInt())
        drawBlur(c, bgPrev, 1f)
        drawBlur(c, bgCur, bgFade)
        if (tab == 0 && !setup) {
            // Home (row and carousel), like WinPlay: almost black underneath (just a hint of the game's colours), the game's
            // wide art across the top fading into it, and the bottom black where the names and games sit
            fill.color = 0xE0000000.toInt(); c.drawRect(0f, 0f, W, H, fill)
            drawHero(c, bgPrev, 1f - bgFade, main = false); drawHero(c, bgCur, bgFade)
            // the one you're on is showing: get the games either side ready, so the next step is instant
            if (bgFade > 0.98f) {
                val cur = bgCur
                if (cur != null && Art.hero(cur, heroW(), heroH()) != null) {
                    for (d in intArrayOf(1, -1)) { val n = home.getOrNull(homeSel + d); if (n != null) Art.hero(n, heroW(), heroH(), prefetch = true) }
                }
            }
            drawFade(c, Prefs.layout == 0)        // WinPlay's black fade: names always sit on dark
        }
        fill.shader = shade; c.drawRect(0f, 0f, W, H, fill); fill.shader = null

        if (setup) drawSetup(c)
        else if (scanned && all.isEmpty()) drawEmpty(c)
        else if (tab == 0 || tabX < 0.5f) drawHome(c, 1f - tabX * 2f) else drawLibrary(c, tabX * 2f - 1f)

        drawTopBar(c)
        if (padMode && cropper == null && achView == null && trophy == null && story == null && gallery == null) drawHints(c)
        setPage?.let { drawSettings(c, it) }
        trophy?.let { drawTrophyRoom(c, it) }
        gamePage?.let { drawGamePage(c, it) }
        if (menuA > 0.01f) drawMenu(c)
        picker?.let { drawPicker(c, it) }
        achView?.let { drawAch(c, it) }
        gallery?.let { drawGallery(c, it) }
        cropper?.let { if (drawCrop(c, it, dt)) moving = true }
        story?.let { drawStory(c, it) }
        drawToast(c, now)
        if (launchA > 0.01f) drawLaunch(c)

        if (moving) postInvalidateOnAnimation() else lastFrame = 0
    }

    private val HERO_H = 0.86f      // the wide art's height (share of the screen): down to about the middle of the games
    private fun heroW() = (W * 0.6f).toInt(); private fun heroH() = (H * HERO_H * 0.6f).toInt()
    private fun drawHero(c: Canvas, g: Game?, a: Float, main: Boolean = true) {
        if (g == null || a <= 0.01f) return
        // stored at 60% size and stretched: plenty sharp for a background, and a third of the memory
        val bm = Art.hero(g, heroW(), heroH(), prefetch = !main) ?: return   // the one fading out never jumps the queue
        art.alpha = (a * 235).toInt()
        rf.set(0f, 0f, W, H * HERO_H); c.drawBitmap(bm, null, rf, art)
        art.alpha = 255
    }

    private fun drawBlur(c: Canvas, g: Game?, a: Float) {
        if (g == null || a <= 0.01f) return
        val t = Art.tiny(g)
        if (t != null) {
            blur.alpha = (a * 255).toInt()
            rf.set(-W * 0.1f, -H * 0.1f, W * 1.1f, H * 1.1f)
            c.drawBitmap(t, null, rf, blur)
        } else {
            val aa = g.pkg?.let { icons.get(it) }
            if (aa != null) {
                blur.alpha = (a * 200).toInt(); rf.set(-W * 0.1f, -H * 0.1f, W * 1.1f, H * 1.1f); c.drawBitmap(aa.bg, null, rf, blur)
            } else { fill.color = sysColor(g.system); fill.alpha = (a * 150).toInt(); c.drawRect(0f, 0f, W, H, fill); fill.alpha = 255 }
        }
    }

    // --- top bar -------------------------------------------------
    private val tabRects = arrayOf(RectF(), RectF(), RectF())
    /** the top bar sits above the camera (that's at the side), so only the rounded corners matter up here */
    private fun topEdge() = max(16 * u, cornerR * 0.38f + 4 * u)
    private fun drawTopBar(c: Canvas) {
        val cy = topH / 2 + 2 * u
        // logo + name
        val lx = topEdge()
        drawLogo(c, lx + 13 * u, cy, 13 * u)
        bold.textSize = 21 * u; bold.textAlign = Paint.Align.LEFT
        c.drawText("ArmPlay", lx + 31 * u, cy + 7.5f * u, bold)
        val nameEnd = lx + 31 * u + bold.measureText("ArmPlay")

        // right side, like the phone's own status bar (right to left): gear | battery | Wi-Fi | signal | controller | clock
        val gx = W - topEdge() - 13 * u
        tabRects[2].set(gx - 18 * u, cy - 18 * u, gx + 18 * u, cy + 18 * u)
        drawGear(c, gx, cy, 11 * u)
        if (Updates.available()) dot(c, gx + 9 * u, cy - 9 * u, 5 * u)       // a new version of ArmPlay is out
        if (zone == 0 && topSel == 2 && menus.isEmpty()) outline(c, tabRects[2], 18 * u)
        // the same icons the quick menu shows (shared drawing), with a plane in place of the signal in airplane mode
        val st = StatusIcons.Status().also {
            it.battery = battery; it.charging = charging; it.wifi = wifiLevel; it.cell = cellLevel; it.cellType = cellType
            it.airplane = StatusIcons.airplaneOn(context); it.pad = padBat; it.padCharging = padChg
        }
        var rx = StatusIcons.drawRow(c, gx - 26 * u, cy, u, st)
        semi.textSize = 14.5f * u; semi.textAlign = Paint.Align.RIGHT
        c.drawText(clock, rx, cy + 5 * u, semi); rx -= semi.measureText(clock)
        semi.textAlign = Paint.Align.LEFT
        val rightStart = rx

        // tabs: centred, but never under the name or the status icons
        txt.textSize = 16 * u; txt.textAlign = Paint.Align.CENTER
        val labels = arrayOf("Home", "Library")
        val tw0 = txt.measureText(labels[0]) + 32 * u; val tw1 = txt.measureText(labels[1]) + 32 * u
        val tabsW = tw0 + tw1 + 8 * u
        var x = W / 2 - tabsW / 2
        x = min(x, rightStart - 18 * u - tabsW); x = max(x, nameEnd + 18 * u)
        tabRects[0].set(x, cy - 17 * u, x + tw0, cy + 17 * u)
        tabRects[1].set(x + tw0 + 8 * u, cy - 17 * u, x + tabsW, cy + 17 * u)
        // WinPlay's tabs: a dark pill behind both, the frosted one slides under the page you're on
        rf.set(tabRects[0].left - 5 * u, tabRects[0].top - 5 * u, tabRects[1].right + 5 * u, tabRects[1].bottom + 5 * u)
        fill.color = 0x47000000; c.drawRoundRect(rf, rf.height() / 2, rf.height() / 2, fill)
        val a = tabRects[0]; val b = tabRects[1]
        rf.set(a.left + (b.left - a.left) * tabX, a.top, a.right + (b.right - a.right) * tabX, a.bottom)
        fill.color = 0x29FFFFFF; c.drawRoundRect(rf, 17 * u, 17 * u, fill)
        for (i in 0..1) {
            txt.color = if (tab == i) Color.WHITE else 0xB3FFFFFF.toInt()
            c.drawText(labels[i], tabRects[i].centerX(), cy + 5.5f * u, txt)
            if (zone == 0 && topSel == i && menus.isEmpty()) outline(c, tabRects[i], 17 * u)
        }
        txt.color = Color.WHITE; txt.textAlign = Paint.Align.LEFT
    }

    /** a battery like the phone's: grey body, the level filled in, the number inside. Red when low, green while charging */
    private val BAT_W get() = 27.4f * u
    private fun drawBatPill(c: Canvas, x: Float, cy: Float, pct: Int, chg: Boolean) {
        val w = 25 * u; val h = 12.5f * u; val r = 4 * u
        val top = cy - h / 2; val bot = cy + h / 2
        rf.set(x, top, x + w, bot)
        fill.color = 0x59FFFFFF; c.drawRoundRect(rf, r, r, fill)
        c.drawRoundRect(x + w + 0.9f * u, cy - h * 0.2f, x + w + 2.4f * u, cy + h * 0.2f, 0.8f * u, 0.8f * u, fill)
        val col = if (pct <= 20 && !chg) 0xFFFF453A.toInt() else if (chg) 0xFF34C759.toInt() else Color.WHITE
        val fw = w * pct.coerceIn(0, 100) / 100f
        c.save(); c.clipRect(x, top, x + fw, bot); fill.color = col; c.drawRoundRect(rf, r, r, fill); c.restore()
        bold.textSize = 9.5f * u; bold.textAlign = Paint.Align.CENTER
        val s = pct.toString(); val ty = cy + 3.4f * u
        if (col == Color.WHITE) {   // dark on the white part, white on the grey part
            bold.color = 0xFF101218.toInt(); c.save(); c.clipRect(x, top, x + fw, bot); c.drawText(s, x + w / 2, ty, bold); c.restore()
            bold.color = Color.WHITE; c.save(); c.clipRect(x + fw, top, x + w, bot); c.drawText(s, x + w / 2, ty, bold); c.restore()
        } else { bold.color = Color.WHITE; c.drawText(s, x + w / 2, ty, bold) }
        bold.color = Color.WHITE; bold.textAlign = Paint.Align.LEFT; fill.color = Color.WHITE
    }

    /** Wi-Fi: a fan in three parts (a wedge and two bands), lit up to the level (0..3). The gaps between them are the
        same as the gaps between the signal bars. (cx, by) = the bottom point, r = its radius */
    private val wifiPath = Path()
    private val wifiP = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun drawWifi(c: Canvas, cx: Float, by: Float, level: Int, r: Float) {
        val gap = BAR_GAP; val t = (r - 2 * gap) / 3f
        val start = 225f; val sweep = 90f
        if (wifiP.pathEffect == null) wifiP.pathEffect = CornerPathEffect(0.9f * u)
        for (k in 0..2) {
            val r0 = k * (t + gap); val outer = r0 + t        // inner and outer radius of this part (the wedge starts at 0)
            wifiPath.reset()
            rf.set(cx - outer, by - outer, cx + outer, by + outer); wifiPath.arcTo(rf, start, sweep, true)
            if (r0 <= 0f) wifiPath.lineTo(cx, by)
            else { rf.set(cx - r0, by - r0, cx + r0, by + r0); wifiPath.arcTo(rf, start + sweep, -sweep, false) }
            wifiPath.close()
            wifiP.color = if (level >= k + 1) Color.WHITE else 0x59FFFFFF
            c.drawPath(wifiPath, wifiP)
        }
    }
    /** mobile signal: four bars, lit up to the level (0..4); (x, by) = bottom-left */
    private val BAR_GAP get() = 1.4f * u
    private fun barsW() = 4 * 2.6f * u + 3 * BAR_GAP
    private fun drawBars(c: Canvas, x: Float, by: Float, level: Int) {
        val bw = 2.6f * u; val gap = BAR_GAP
        for (i in 0 until 4) {
            val h = (3.6f + i * 2.4f) * u
            fill.color = if (i < level) Color.WHITE else 0x59FFFFFF
            rf.set(x + i * (bw + gap), by - h, x + i * (bw + gap) + bw, by); c.drawRoundRect(rf, 0.8f * u, 0.8f * u, fill)
        }
        fill.color = Color.WHITE
    }
    /** a small controller: a rounded rectangle with a D-pad and two buttons (like WinPlay's icon) */
    private fun drawPadIcon(c: Canvas, cx: Float, cy: Float, col: Int) {
        fill.color = col
        rf.set(cx - 8 * u, cy - 5 * u, cx + 8 * u, cy + 5 * u); c.drawRoundRect(rf, 3.6f * u, 3.6f * u, fill)
        fill.color = 0xFF0B0D12.toInt()
        val t = 0.65f * u; val l = 2.1f * u; val px = cx - 3.7f * u
        c.drawRect(px - l, cy - t, px + l, cy + t, fill); c.drawRect(px - t, cy - l, px + t, cy + l, fill)
        c.drawCircle(cx + 2.6f * u, cy + 0.9f * u, 1.05f * u, fill); c.drawCircle(cx + 4.6f * u, cy - 1.1f * u, 1.05f * u, fill)
        fill.color = Color.WHITE
    }

    private fun outline(c: Canvas, r: RectF, rad: Float) {
        rf.set(r.left - 2.5f * u, r.top - 2.5f * u, r.right + 2.5f * u, r.bottom + 2.5f * u)
        accentRing(c, rf, rad + 2.5f * u, 2.5f * u, false)
    }

    // WinPlay's highlight: purple at the top fading to blue at the bottom, with a soft glow around games
    private val ACC1 = 0xFF7C5CFF.toInt(); private val ACC2 = 0xFF3AB7FF.toInt()
    private val glowP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private fun accentRing(c: Canvas, r: RectF, rad: Float, width: Float, glow: Boolean) {
        val g = LinearGradient(0f, r.top, 0f, r.bottom, ACC1, ACC2, Shader.TileMode.CLAMP)
        if (false && glow) {      // glow removed: just the clean gradient outline
            glowP.shader = g
            for (k in 3 downTo 1) {            // a few wide, faint strokes = a cheap glow
                glowP.strokeWidth = width + k * 4 * u; glowP.alpha = 38
                c.drawRoundRect(r, rad, rad, glowP)
            }
            glowP.shader = null
        }
        stroke.shader = g; stroke.strokeWidth = width; stroke.color = Color.WHITE
        c.drawRoundRect(r, rad, rad, stroke); stroke.shader = null
    }

    /** the logo: a phone-shaped rounded rectangle with a d-pad and two buttons cut out */
    private fun drawLogo(c: Canvas, cx: Float, cy: Float, s: Float) {
        fill.color = Color.WHITE
        rf.set(cx - s, cy - s * 0.58f, cx + s, cy + s * 0.58f); c.drawRoundRect(rf, s * 0.3f, s * 0.3f, fill)
        fill.color = 0xFF0B0D12.toInt()
        val t = s * 0.13f; val l = s * 0.36f; val px = cx - s * 0.46f; val py = cy
        c.drawRect(px - l, py - t, px + l, py + t, fill); c.drawRect(px - t, py - l, px + t, py + l, fill)
        c.drawCircle(cx + s * 0.38f, cy - s * 0.16f, s * 0.13f, fill)
        c.drawCircle(cx + s * 0.64f, cy + s * 0.12f, s * 0.13f, fill)
        fill.color = Color.WHITE
    }

    /** the yellow "something new" dot (with a thin dark rim so it shows on any background) */
    private fun dot(c: Canvas, x: Float, y: Float, r: Float) {
        fill.color = 0xFF14141C.toInt(); c.drawCircle(x, y, r + 1.8f * u, fill)
        fill.color = 0xFFFFC83D.toInt(); c.drawCircle(x, y, r, fill)
    }

    // WinPlay's gear: eight rounded teeth on a solid ring with a hole (one path, made once per size)
    private val gearPath = Path(); private var gearR = -1f
    private fun drawGear(c: Canvas, cx: Float, cy: Float, r: Float) {
        if (gearR != r) {
            gearR = r; gearPath.reset(); gearPath.fillType = Path.FillType.EVEN_ODD
            val n = 240
            for (k in 0..n) {
                val a = k * 2 * PI / n
                val t = cos(8 * a)
                val rr = r * (if (t > 0.30) 1.0 else if (t > 0.0) 0.81 + 0.19 * (t / 0.30) else 0.81)
                val x = cx + (rr * cos(a)).toFloat(); val y = cy + (rr * sin(a)).toFloat()
                if (k == 0) gearPath.moveTo(x - cx, y - cy) else gearPath.lineTo(x - cx, y - cy)
            }
            gearPath.close()
            gearPath.addCircle(0f, 0f, r * 0.35f, Path.Direction.CW)
        }
        fill.color = Color.WHITE
        c.save(); c.translate(cx, cy); c.drawPath(gearPath, fill); c.restore()
    }

    private fun drawBattery(c: Canvas, x: Float, cy: Float, pct: Int, chg: Boolean) {
        val w = 26 * u; val h = 13 * u
        stroke.color = Color.WHITE; stroke.strokeWidth = 1.6f * u
        rf.set(x, cy - h / 2, x + w, cy + h / 2); c.drawRoundRect(rf, 3 * u, 3 * u, stroke)
        fill.color = Color.WHITE; c.drawRect(x + w + 1 * u, cy - h * 0.2f, x + w + 3 * u, cy + h * 0.2f, fill)
        fill.color = if (pct <= 15 && !chg) 0xFFFF5A5A.toInt() else if (chg) 0xFF5BE37D.toInt() else Color.WHITE
        rf.set(x + 2.4f * u, cy - h / 2 + 2.4f * u, x + 2.4f * u + (w - 4.8f * u) * pct / 100f, cy + h / 2 - 2.4f * u)
        c.drawRoundRect(rf, 1.5f * u, 1.5f * u, fill); fill.color = Color.WHITE
    }

    // --- home ----------------------------------------------------
    private val homeBtnRects = arrayOf(RectF(), RectF(), RectF())
    private val homeCardRects = HashMap<Int, RectF>()     // for touch: where each visible card is

    private fun drawHome(c: Canvas, alpha: Float) {
        if (alpha <= 0f) return
        homeCardRects.clear()
        val cw = cardW(); val ch = cardH()
        val top = contentTop()
        val cardBot = H - barH - 8 * u                       // games sit low, so more of the background art shows above
        val cy = cardBot - ch / 2
        val titleArea = cy - ch / 2 - top
        val carousel = Prefs.layout == 0
        val n = home.size + 2   // + "All games" + "Trophy Room"

        // cards, far ones first
        val order = (0 until n).filter { abs(it - scroll) < if (carousel) 7f else 9f }.sortedByDescending { abs(it - scroll) }
        for (i in order) {
            val d = i - scroll
            val e = max(0f, 1f - abs(d))                       // 1 = selected, eases smoothly in between
            val k = 0.86f + 0.14f * e
            if (carousel) placeDrum(d, cw * k, ch * k, W / 2, cy, cw) else placeRow(d, cw * k, ch * k, cy + ch * (1 - k) / 2, cw)
            c.save(); c.concat(mtx)
            val dim = 0f      // every game stays at full brightness
            val focused = i == homeSel          // the selected game keeps its outline even while you're on a button or menu (like WinPlay)
            if (i < home.size) drawCard(c, home[i], cw * k, ch * k, dim, focused)
            else if (i == home.size) drawAllTile(c, cw * k, ch * k, dim, focused)
            else drawTrophyTile(c, cw * k, ch * k, focused)
            c.restore()
            // remember the (rough) screen box for taps
            mtx.mapPoints(dst, floatArrayOf(0f, 0f, cw * k, 0f, cw * k, ch * k, 0f, ch * k))
            homeCardRects[i] = RectF(min(dst[0], dst[6]), min(dst[1], dst[3]), max(dst[2], dst[4]), max(dst[5], dst[7]))
        }

        // name + details above, buttons below
        val g = home.getOrNull(homeSel)
        val onTrophy = homeSel > home.size
        val name = g?.name ?: if (onTrophy) "Trophy Room" else "All Games"
        val sub = if (g != null) detail(g) else if (onTrophy) "Your stats, achievements and recaps" else "${visible().size} games in your library"
        heavy.textSize = 31 * u
        heavy.textAlign = if (carousel) Paint.Align.CENTER else Paint.Align.LEFT
        val tx = if (carousel) W / 2 else rowLeft(cw)
        // anchored to the top of the selected card, clear of its highlight ring and glow
        val subY = cy - ch / 2 - 20 * u
        val titleY = max(top + 28 * u, subY - 24 * u)
        val subY2 = max(subY, titleY + 21 * u)
        c.drawText(ellipsize(name, heavy, if (carousel) W - 60 * u else W - tx - 30 * u), tx, titleY, heavy)
        heavy.textAlign = Paint.Align.LEFT
        semi.textSize = 14 * u; semi.textAlign = if (carousel) Paint.Align.CENTER else Paint.Align.LEFT; semi.color = 0xE6FFFFFF.toInt()
        c.drawText(ellipsize(sub, semi, if (carousel) W - 60 * u else W - tx - 30 * u), tx, subY2, semi)
        semi.color = Color.WHITE; semi.textAlign = Paint.Align.LEFT

        // Play (A) / Options (X) in the bottom strip: the same buttons for touch and controller, so no separate key needed
        val bh = 26 * u
        val by = H - barH / 2 - bh / 2 - barLift
        txt.textSize = 13 * u
        val playingNow = g != null && g.id == Prefs.playing
        val l0 = if (g == null) (if (onTrophy) "Open" else "Open Library") else if (playingNow) "Resume" else "Play"; val l1 = "Options"; val l2 = "Close"
        val w0 = txt.measureText(l0) + 44 * u; val w1 = txt.measureText(l1) + 44 * u; val w2 = txt.measureText(l2) + 44 * u
        val total = if (g == null) w0 else w0 + w1 + 8 * u
        val bx = if (carousel) edge else rowLeft(cw)
        homeBtnRects[0].set(bx, by, bx + w0, by + bh)
        homeBtnRects[1].set(bx + w0 + 8 * u, by, bx + total, by + bh)
        pill(c, homeBtnRects[0], l0, true, homeBtn == 0 && menus.isEmpty(), badge = "A")
        if (g != null) pill(c, homeBtnRects[1], l1, false, homeBtn == 1 && menus.isEmpty(), badge = "X")
        else homeBtnRects[1].setEmpty()
        // the game that's open behind ArmPlay can be closed from here
        if (playingNow) { homeBtnRects[2].set(bx + total + 8 * u, by, bx + total + 8 * u + w2, by + bh); pill(c, homeBtnRects[2], l2, false, homeBtn == 2 && menus.isEmpty(), badge = "Y") }
        else homeBtnRects[2].setEmpty()
    }

    /** WinPlay's fade over the artwork: the bottom goes to black and the left side darkens, so names and buttons
        always sit on dark. Two smooth gradients over the whole screen (no edges, nothing to flicker). */
    private var fadeBottom: Shader? = null; private var fadeLeft: Shader? = null; private var fadeKey = ""
    private fun drawFade(c: Canvas, centered: Boolean) {
        val key = "$W $H"
        if (key != fadeKey || fadeBottom == null) {
            fadeKey = key
            fadeBottom = LinearGradient(0f, H * 0.50f, 0f, H * 0.97f, intArrayOf(0x00000000, 0x1A000000, 0x73000000, 0xE6000000.toInt()), floatArrayOf(0f, 0.3f, 0.65f, 1f), Shader.TileMode.CLAMP)
            fadeLeft = LinearGradient(0f, 0f, W * 0.70f, 0f, intArrayOf(0x40000000, 0x1A000000, 0x00000000), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
        }
        fill.shader = fadeBottom; c.drawRect(0f, 0f, W, H, fill)
        if (!centered) { fill.shader = fadeLeft; c.drawRect(0f, 0f, W, H, fill) }   // the carousel is centred: no side darker
        fill.shader = null
    }

    /** the drum: cards sit on a big, gently curved cylinder; each card is tilted with its own perspective */
    private fun placeDrum(d: Float, w: Float, h: Float, cx: Float, cy: Float, base: Float) {
        val R = base * 7f; val f = base * 3.2f; val step = base * 1.06f / R      // a little more curve: side cards turn away more
        val a = d * step; val half = (w / 2) / R
        fun px(t: Float): Float { val z = R * (1 - cos(t)); return cx + R * sin(t) * f / (f + z) }
        fun sc(t: Float): Float { val z = R * (1 - cos(t)); return f / (f + z) }
        val l = a - half; val r = a + half
        val xl = px(l); val xr = px(r); val sl = sc(l); val sr = sc(r)
        src[0] = 0f; src[1] = 0f; src[2] = w; src[3] = 0f; src[4] = w; src[5] = h; src[6] = 0f; src[7] = h
        dst[0] = xl; dst[1] = cy - h / 2 * sl; dst[2] = xr; dst[3] = cy - h / 2 * sr
        dst[4] = xr; dst[5] = cy + h / 2 * sr; dst[6] = xl; dst[7] = cy + h / 2 * sl
        mtx.setPolyToPoly(src, 0, dst, 0, 4)
    }

    /** the flat row: selected card at the left, the rest following to the right */
    private fun rowLeft(base: Float) = edge + base * 0.16f      // only a sliver of the game before shows; never under the camera

    private fun placeRow(d: Float, w: Float, h: Float, cy: Float, base: Float) {
        val sp = base * 0.92f
        val cx = rowLeft(base) + base / 2 + d * sp + sign(d) * min(abs(d), 1f) * base * 0.1f
        mtx.setTranslate(cx - w / 2, cy - h / 2)
    }

    private fun drawCard(c: Canvas, g: Game, w: Float, h: Float, dim: Float, focused: Boolean) {
        val rad = 8 * u          // gentle rounding: enough to soften, not enough to clip the art
        rf.set(0f, 0f, w, h)
        val bm = Art.cover(g)
        if (bm != null) {
            val ratio = (bm.width.toFloat() / bm.height) / (w / h)
            // artwork fills the card; a real game box is never cropped (shown whole unless it's almost exactly the card's shape)
            val fillRange = if (Prefs.boxCovers && Art.isBoxScan(g)) 0.94f..1.06f else 0.8f..1.25f
            if (ratio in fillRange) {
                // close to the card's shape: fill it. A taller box (PSP) is trimmed at the bottom so its console banner stays.
                val s = max(w / bm.width, h / bm.height)
                crop.setScale(s, s); crop.postTranslate((w - bm.width * s) / 2, if (ratio < 1f) 0f else (h - bm.height * s) / 2)
                val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
                art.shader = sh; c.drawRoundRect(rf, rad, rad, art); art.shader = null
            } else {
                // a different box shape (DS, 3DS, GBA, SNES...): the whole box, on a soft blur of its own colours
                val t = Art.tiny(g)
                if (t != null) {
                    val sh = BitmapShader(t, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    crop.setScale(w / t.width, h / t.height); sh.setLocalMatrix(crop)
                    art.shader = sh; c.drawRoundRect(rf, rad, rad, art); art.shader = null
                    fill.color = 0x40000000; c.drawRoundRect(rf, rad, rad, fill)
                } else { fill.color = 0xFF1A1D24.toInt(); c.drawRoundRect(rf, rad, rad, fill) }
                val pad = w * 0.06f
                val s = min((w - pad * 2) / bm.width, (h - pad * 2) / bm.height)
                val bw = bm.width * s; val bh = bm.height * s
                val l = (w - bw) / 2; val tp = (h - bh) / 2
                fill.color = 0x55000000; rf.set(l + 1.5f * u, tp + 4 * u, l + bw + 1.5f * u, tp + bh + 4 * u); c.drawRoundRect(rf, 5 * u, 5 * u, fill)
                crop.setScale(s, s); crop.postTranslate(l, tp)
                val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
                art.shader = sh; rf.set(l, tp, l + bw, tp + bh); c.drawRoundRect(rf, 5 * u, 5 * u, art); art.shader = null
                rf.set(0f, 0f, w, h)
            }
        } else {
            // no picture. Apps: their icon's own background fills the card, with the icon big in the middle.
            // Others: a coloured card with the name.
            val aa = g.pkg?.let { icon(it) }
            if (aa != null && sq) {
                // square cards: the app's own icon IS the cover, filling the card
                crop.setScale(w / aa.full.width, h / aa.full.height)
                val sh = BitmapShader(aa.full, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
                art.shader = sh; c.drawRoundRect(rf, rad, rad, art); art.shader = null
                if (g.favorite) { fill.color = 0xFFFFC93C.toInt(); drawStar(c, w - 18 * u, 18 * u, 10 * u) }
                if (g.id == Prefs.playing) { drawPlayingBadge(c); rf.set(0f, 0f, w, h) }
                if (dim > 0.01f) { fill.color = Color.argb((dim * 255).toInt(), 0, 0, 0); c.drawRoundRect(rf, rad, rad, fill) }
                if (focused) { rf.set(-2.6f * u, -2.6f * u, w + 2.6f * u, h + 2.6f * u); accentRing(c, rf, rad + 2.6f * u, 3.2f * u, true) }
                return
            }
            if (aa != null) {
                val sc = max(w / aa.bg.width, h / aa.bg.height)
                crop.setScale(sc, sc); crop.postTranslate((w - aa.bg.width * sc) / 2, (h - aa.bg.height * sc) / 2)
                val sh = BitmapShader(aa.bg, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
                art.shader = sh; c.drawRoundRect(rf, rad, rad, art); art.shader = null
                // darken the bottom so the name reads on any colour
                fill.shader = LinearGradient(0f, h * 0.5f, 0f, h, 0x00000000, 0xB0000000.toInt(), Shader.TileMode.CLAMP)
                c.drawRoundRect(rf, rad, rad, fill); fill.shader = null
            } else {
                fill.color = darken(sysColor(g.system), 0.55f); c.drawRoundRect(rf, rad, rad, fill)
            }
            // The icon and name are laid out at one fixed size and then scaled to the card, so while a card grows or
            // shrinks (selection animation) the words never re-wrap or jump between lines.
            val bw = 100 * u; val k = w / bw; val bh = h / k
            c.save(); c.scale(k, k)
            var ty = bh * 0.42f
            var lines = 3
            if (aa != null) {
                val s = min(bw * 0.5f, bh * 0.4f); val iy = bh * 0.12f
                fill.color = 0x40000000; rf.set(bw / 2 - s / 2 + 2 * u, iy + 4 * u, bw / 2 + s / 2 + 2 * u, iy + s + 4 * u); c.drawRoundRect(rf, s * 0.22f, s * 0.22f, fill)
                rf.set(bw / 2 - s / 2, iy, bw / 2 + s / 2, iy + s); c.drawBitmap(aa.icon, null, rf, art)
                ty = iy + s + 17 * u; lines = if (bh < 130 * u) 2 else 3
            } else {
                fill.color = 0x22FFFFFF; c.drawRect(0f, bh * 0.84f, bw, bh * 0.84f + 1.5f * u, fill)
            }
            bold.textSize = 11.5f * u; bold.textAlign = Paint.Align.CENTER
            wrap(c, g.name, bw * 0.84f, bw / 2, ty, bold, lines)
            txt.textSize = 7.5f * u; txt.textAlign = Paint.Align.CENTER; txt.color = 0xB3FFFFFF.toInt()
            c.drawText(ellipsize(sysName(g).uppercase(), txt, bw * 0.9f), bw / 2, bh * 0.93f, txt)
            txt.color = Color.WHITE; bold.textAlign = Paint.Align.LEFT; txt.textAlign = Paint.Align.LEFT
            c.restore()
            rf.set(0f, 0f, w, h)
        }
        if (g.favorite) { fill.color = 0xFFFFC93C.toInt(); drawStar(c, w - 18 * u, 18 * u, 10 * u) }
        if (g.id == Prefs.playing) drawPlayingBadge(c)
        rf.set(0f, 0f, w, h)
        if (dim > 0.01f) { fill.color = Color.argb((dim * 255).toInt(), 0, 0, 0); c.drawRoundRect(rf, rad, rad, fill) }
        if (focused) { rf.set(-2.6f * u, -2.6f * u, w + 2.6f * u, h + 2.6f * u); accentRing(c, rf, rad + 2.6f * u, 3.2f * u, true) }   // hugs the card, like WinPlay
    }

    /** WinPlay's "Playing" tag: a small dark pill with a green dot, top left of the card */
    private fun drawPlayingBadge(c: Canvas) {
        semi.textSize = 10.5f * u; semi.textAlign = Paint.Align.LEFT
        val tw = semi.measureText("Playing")
        rf.set(7 * u, 7 * u, 7 * u + tw + 25 * u, 27 * u)
        fill.color = 0xE6101218.toInt(); c.drawRoundRect(rf, 10 * u, 10 * u, fill)
        fill.color = 0xFF34C759.toInt(); c.drawCircle(rf.left + 10.5f * u, rf.centerY(), 3.6f * u, fill)
        semi.color = Color.WHITE; c.drawText("Playing", rf.left + 18 * u, rf.centerY() + 3.8f * u, semi)
        fill.color = Color.WHITE
    }

    /** the Trophy Room tile: a trophy, big, with the words under it */
    private fun drawTrophyTile(c: Canvas, w: Float, h: Float, focused: Boolean) {
        rf.set(0f, 0f, w, h)
        fill.shader = LinearGradient(0f, 0f, w, h, 0x667C5CFF, 0x553AB7FF, Shader.TileMode.CLAMP); c.drawRoundRect(rf, 8 * u, 8 * u, fill); fill.shader = null
        val labelH = w * 0.15f
        val box = min(w * 0.62f, h - labelH - w * 0.22f)
        drawTrophy(c, w / 2, (h - labelH) / 2 + w * 0.03f, box, Color.WHITE)
        bold.textSize = (w / 10.5f).coerceAtMost(20 * u); bold.textAlign = Paint.Align.CENTER
        c.drawText("Trophy Room", w / 2, h - w * 0.085f, bold); bold.textAlign = Paint.Align.LEFT
        rf.set(0f, 0f, w, h)
        if (focused) { rf.set(-2.6f * u, -2.6f * u, w + 2.6f * u, h + 2.6f * u); accentRing(c, rf, 10.6f * u, 3.2f * u, true) }
    }
    /** a trophy cup centred on (cx, cy), s tall */
    private fun drawTrophy(c: Canvas, cx: Float, cy: Float, s: Float, col: Int) {
        fill.color = col
        val top = cy - s / 2; val cupW = s * 0.62f; val cupH = s * 0.52f
        path.reset()
        path.moveTo(cx - cupW / 2, top); path.lineTo(cx + cupW / 2, top)
        path.cubicTo(cx + cupW / 2, top + cupH * 0.9f, cx + cupW * 0.2f, top + cupH, cx, top + cupH)
        path.cubicTo(cx - cupW * 0.2f, top + cupH, cx - cupW / 2, top + cupH * 0.9f, cx - cupW / 2, top)
        path.close(); c.drawPath(path, fill)
        stroke.color = col; stroke.strokeWidth = s * 0.07f; stroke.strokeCap = Paint.Cap.ROUND
        rf.set(cx - cupW / 2 - s * 0.16f, top + s * 0.06f, cx - cupW / 2 + s * 0.08f, top + s * 0.34f); c.drawArc(rf, 90f, 180f, false, stroke)
        rf.set(cx + cupW / 2 - s * 0.08f, top + s * 0.06f, cx + cupW / 2 + s * 0.16f, top + s * 0.34f); c.drawArc(rf, 270f, 180f, false, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
        c.drawRect(cx - s * 0.05f, top + cupH - s * 0.02f, cx + s * 0.05f, top + s * 0.8f, fill)
        rf.set(cx - s * 0.22f, top + s * 0.8f, cx + s * 0.22f, top + s * 0.92f); c.drawRoundRect(rf, s * 0.03f, s * 0.03f, fill)
        rf.set(cx - s * 0.3f, top + s * 0.9f, cx + s * 0.3f, top + s); c.drawRoundRect(rf, s * 0.04f, s * 0.04f, fill)
    }

    private fun drawAllTile(c: Canvas, w: Float, h: Float, dim: Float, focused: Boolean) {
        rf.set(0f, 0f, w, h)
        fill.color = 0x40FFFFFF; c.drawRoundRect(rf, 8 * u, 8 * u, fill)
        // a 2x2 grid almost the size of the card, the words underneath with clear space between
        val labelH = w * 0.15f
        val box = min(w * 0.66f, h - labelH - w * 0.20f)
        val s = box * 0.44f; val g = box - 2 * s
        val x0 = (w - box) / 2; val y0 = (h - labelH - box) / 2 + w * 0.02f
        fill.color = Color.WHITE
        for (i in 0..1) for (j in 0..1) { rf.set(x0 + i * (s + g), y0 + j * (s + g), x0 + i * (s + g) + s, y0 + j * (s + g) + s); c.drawRoundRect(rf, s * 0.24f, s * 0.24f, fill) }
        bold.textSize = (w / 10.5f).coerceAtMost(20 * u); bold.textAlign = Paint.Align.CENTER
        c.drawText("All Games", w / 2, h - w * 0.085f, bold); bold.textAlign = Paint.Align.LEFT
        rf.set(0f, 0f, w, h)
        if (dim > 0.01f) { fill.color = Color.argb((dim * 255).toInt(), 0, 0, 0); c.drawRoundRect(rf, 8 * u, 8 * u, fill) }
        if (focused) { rf.set(-2.6f * u, -2.6f * u, w + 2.6f * u, h + 2.6f * u); accentRing(c, rf, 10.6f * u, 3.2f * u, true) }
    }

    private fun pill(c: Canvas, r: RectF, label: String, primary: Boolean, focused: Boolean, badge: String? = null) {
        fill.color = if (primary) Color.WHITE else 0x38FFFFFF
        c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill)
        var cx = r.centerX()
        if (badge != null) {
            // the controller button for this action, inside the button itself
            cx += r.height() * 0.32f
            val bxc = r.left + r.height() / 2 + 1 * u; val byc = r.centerY(); val br = r.height() * 0.34f
            fill.color = if (primary) 0xFF101218.toInt() else Color.WHITE; c.drawCircle(bxc, byc, br, fill)
            bold.textSize = br * 1.15f; bold.textAlign = Paint.Align.CENTER; bold.color = if (primary) Color.WHITE else 0xFF101218.toInt()
            c.drawText(badge, bxc, byc + br * 0.4f, bold); bold.color = Color.WHITE; bold.textAlign = Paint.Align.LEFT
        }
        txt.textSize = if (r.height() < 30 * u) 13 * u else 15 * u; txt.textAlign = Paint.Align.CENTER
        txt.color = if (primary) 0xFF101218.toInt() else Color.WHITE
        c.drawText(label, cx, r.centerY() + txt.textSize * 0.35f, txt)
        txt.color = Color.WHITE; txt.textAlign = Paint.Align.LEFT
        if (focused) outline(c, r, r.height() / 2)
    }

    // --- library -------------------------------------------------
    private val sortRect = RectF(); private val filterRect = RectF()
    private val SORTS = arrayOf("A–Z", "Newest system", "Recent")
    private fun drawLibrary(c: Canvas, alpha: Float) {
        if (alpha <= 0f) return
        val top = contentTop()
        val gy = top + libHeaderH()
        c.save(); c.clipRect(0f, gy, W, contentBottom())
        val cols = libCols(); val cw = libCardW(); val ch = libCardH(); val x0 = libX0()
        for (row in lrows) {
            val ry = gy + 6 * u + row.y - libY
            if (ry > contentBottom() || ry + libRowH() < gy) continue
            if (row.header != null) {
                // console section: name, count and a thin line
                val (nm, n) = row.header.split('\u0000')
                bold.textSize = 17 * u; c.drawText(nm, x0, ry + 24 * u, bold)
                txt.textSize = 13 * u; txt.color = 0x99FFFFFF.toInt(); c.drawText(n, x0 + bold.measureText(nm) + 9 * u, ry + 24 * u, txt); txt.color = Color.WHITE
                fill.color = 0x26FFFFFF; c.drawRect(x0, ry + 31 * u, W - x0, ry + 31 * u + 1.2f * u, fill)
                continue
            }
            for (k in 0 until row.count) {
                val i = row.start + k
                val x = x0 + k * (cw + libGap())
                val focused = i == libSel && zone != 2
                c.save(); c.translate(x, ry)
                drawCard(c, lib[i], cw, ch, 0f, focused)
                semi.textSize = 13.5f * u; semi.textAlign = Paint.Align.LEFT; semi.color = if (focused) Color.WHITE else 0xE0FFFFFF.toInt()
                c.drawText(ellipsize(lib[i].name, semi, cw), 0f, ch + 19 * u, semi)
                semi.color = Color.WHITE
                c.restore()
            }
        }
        c.restore()
        if (lib.isEmpty()) {
            txt.textSize = 16 * u; txt.textAlign = Paint.Align.CENTER
            c.drawText("No games here", W / 2, gy + 80 * u, txt); txt.textAlign = Paint.Align.LEFT
        }
        // floating buttons, bottom right: what's shown (and how many) opens the filter; the sort beside it
        val title = if (filter == null) "All Games" else Systems.byId(filter!!)?.name ?: "Games"
        val fl = "$title \u2022 ${lib.size}"; val sl = "Sort: " + SORTS[Prefs.sort.coerceIn(0, 2)]
        val bh = 32 * u; val right = W - libSide(); val bot = H - 12 * u
        txt.textSize = 13 * u
        val badgeW = if (padMode) 30 * u else 0f
        val fw = txt.measureText(fl) + 30 * u + badgeW; val sw = txt.measureText(sl) + 30 * u + badgeW + (if (padMode) 8 * u else 0f)
        filterRect.set(right - fw, bot - bh, right, bot)
        sortRect.set(filterRect.left - 8 * u - sw, bot - bh, filterRect.left - 8 * u, bot)
        floatPill(c, sortRect, sl, if (padMode) "SEL" else null, zone == 2 && hdrSel == 0 && menus.isEmpty() && picker == null)
        floatPill(c, filterRect, fl, if (padMode) "Y" else null, zone == 2 && hdrSel == 1 && menus.isEmpty() && picker == null)
    }
    /** a dark floating button (reads on any cover behind it), with its controller button inside */
    private fun floatPill(c: Canvas, r: RectF, label: String, badge: String?, focused: Boolean) {
        fill.color = 0xF01C1F27.toInt(); c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill)
        stroke.color = 0x24FFFFFF; stroke.strokeWidth = 1 * u; c.drawRoundRect(r, r.height() / 2, r.height() / 2, stroke)
        var tx = r.left + 15 * u
        if (badge != null) {
            txt.textSize = 10 * u
            val bw = max(r.height() * 0.62f, txt.measureText(badge) + 10 * u)
            rf.set(r.left + 6 * u, r.centerY() - r.height() * 0.31f, r.left + 6 * u + bw, r.centerY() + r.height() * 0.31f)
            fill.color = Color.WHITE; c.drawRoundRect(rf, rf.height() / 2, rf.height() / 2, fill)
            txt.color = 0xFF101218.toInt(); txt.textAlign = Paint.Align.CENTER; c.drawText(badge, rf.centerX(), rf.centerY() + 3.6f * u, txt)
            tx = rf.right + 8 * u
        }
        txt.textSize = 13 * u; txt.color = Color.WHITE; txt.textAlign = Paint.Align.LEFT
        c.drawText(label, tx, r.centerY() + 4.6f * u, txt)
        if (focused) outline(c, r, r.height() / 2)
    }

    // --- setup / empty -------------------------------------------
    private val bigBtn = RectF(); private val bigBtn2 = RectF()
    private var setupSel = 0
    private fun drawSetup(c: Canvas) {
        val cy = H / 2
        bold.textSize = 28 * u; bold.textAlign = Paint.Align.CENTER
        c.drawText("Let ArmPlay find your games", W / 2, cy - 40 * u, bold); bold.textAlign = Paint.Align.LEFT
        txt.textSize = 15 * u; txt.textAlign = Paint.Align.CENTER; txt.color = 0xCCFFFFFF.toInt()
        c.drawText("ArmPlay needs “All files access” to read your ROMs folder. It never changes your files.", W / 2, cy - 10 * u, txt)
        txt.color = Color.WHITE
        txt.textSize = 16 * u
        val w = txt.measureText("Allow access") + 64 * u
        bigBtn.set(W / 2 - w / 2, cy + 18 * u, W / 2 + w / 2, cy + 62 * u)
        pill(c, bigBtn, "Allow access", true, padMode)
        txt.textAlign = Paint.Align.LEFT
    }
    private fun drawEmpty(c: Canvas) {
        val cy = H / 2
        bold.textSize = 26 * u; bold.textAlign = Paint.Align.CENTER
        c.drawText("No games found yet", W / 2, cy - 44 * u, bold); bold.textAlign = Paint.Align.LEFT
        txt.textSize = 14 * u; txt.textAlign = Paint.Align.CENTER; txt.color = 0xCCFFFFFF.toInt()
        c.drawText("Looking in ${Prefs.romDir}  (folders like GameCube, PS1, 3ds…)", W / 2, cy - 14 * u, txt)
        txt.color = Color.WHITE; txt.textSize = 16 * u
        val w1 = txt.measureText("Choose games folder") + 50 * u; val w2 = txt.measureText("Settings") + 50 * u
        val x0 = W / 2 - (w1 + w2 + 14 * u) / 2
        bigBtn.set(x0, cy + 14 * u, x0 + w1, cy + 58 * u); bigBtn2.set(bigBtn.right + 14 * u, bigBtn.top, bigBtn.right + 14 * u + w2, bigBtn.bottom)
        pill(c, bigBtn, "Choose games folder", true, padMode && setupSel == 0 && menus.isEmpty() && zone == 1)
        pill(c, bigBtn2, "Settings", false, padMode && setupSel == 1 && menus.isEmpty() && zone == 1)
        txt.textAlign = Paint.Align.LEFT
    }

    // --- menus ---------------------------------------------------
    private val menuBox = RectF()
    private fun menuRowH() = 48 * u
    private fun drawMenu(c: Canvas) {
        val m = menus.lastOrNull() ?: return
        fill.color = Color.argb((menuA * 170).toInt(), 0, 0, 0); c.drawRect(0f, 0f, W, H, fill)
        val bw = min(W - 40 * u, 470 * u)
        val maxH = H - 36 * u
        val rows = m.items.size
        val bh = min(maxH, 62 * u + rows * menuRowH() + 12 * u)
        val slide = (1f - menuA) * 40 * u
        menuBox.set(W / 2 - bw / 2, H / 2 - bh / 2 + slide, W / 2 + bw / 2, H / 2 + bh / 2 + slide)
        fill.color = 0xF2181B22.toInt(); c.drawRoundRect(menuBox, 22 * u, 22 * u, fill)
        bold.textSize = 20 * u; c.drawText(m.title, menuBox.left + 24 * u, menuBox.top + 38 * u, bold)
        // close X (for touch)
        val xx = menuBox.right - 30 * u; val xy = menuBox.top + 31 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)

        val listTop = menuBox.top + 58 * u; val listBot = menuBox.bottom - 10 * u
        val view = listBot - listTop
        // keep the selected row in view
        val st = m.sel * menuRowH()
        if (m.follow) {
            if (st < m.topTarget) m.topTarget = st
            if (st + menuRowH() > m.topTarget + view) m.topTarget = st + menuRowH() - view
        }
        m.topTarget = m.topTarget.coerceIn(0f, max(0f, rows * menuRowH() - view))
        if (!dragging) { m.top += (m.topTarget - m.top) * 0.35f; if (abs(m.top - m.topTarget) > 0.5f) postInvalidateOnAnimation() else m.top = m.topTarget }

        c.save(); c.clipRect(menuBox.left, listTop, menuBox.right, listBot)
        for (i in 0 until rows) {
            val y = listTop + i * menuRowH() - m.top
            if (y + menuRowH() < listTop || y > listBot) continue
            val it = m.items[i]
            rf.set(menuBox.left + 10 * u, y + 2 * u, menuBox.right - 10 * u, y + menuRowH() - 2 * u)
            if (i == m.sel) {
                fill.color = 0x24FFFFFF; c.drawRoundRect(rf, 12 * u, 12 * u, fill)
                if (padMode) accentRing(c, rf, 12 * u, 2.5f * u, false)
            }
            val enabled = it.pick != null || it.left != null || it.right != null
            txt.textSize = 16 * u; txt.color = if (enabled) Color.WHITE else 0x80FFFFFF.toInt()
            val v = it.value?.invoke()
            val vw = if (v != null) { txt.textSize = 15 * u; txt.measureText(v).coerceAtMost(bw * 0.45f) + (if (it.left != null) 34 * u else 0f) } else 0f
            txt.textSize = 16 * u
            val ly = if (it.sub != null) y + menuRowH() / 2 - 2 * u else y + menuRowH() / 2 + 5.5f * u
            c.drawText(ellipsize(it.label, txt, bw - 60 * u - vw), menuBox.left + 24 * u, ly, txt)
            if (it.sub != null) {
                txt.textSize = 12 * u; txt.color = 0x99FFFFFF.toInt()
                c.drawText(ellipsize(it.sub, txt, bw - 60 * u - vw), menuBox.left + 24 * u, ly + 17 * u, txt)
            }
            if (v != null) {
                txt.textSize = 15 * u; txt.color = 0xCCFFFFFF.toInt(); txt.textAlign = Paint.Align.RIGHT
                val rx = menuBox.right - 26 * u
                if (it.left != null) {
                    // < value > arrows so it's clear left/right (or a tap) changes it
                    chevron(c, rx, y + menuRowH() / 2, false)
                    c.drawText(ellipsize(v, txt, bw * 0.45f), rx - 16 * u, y + menuRowH() / 2 + 5.3f * u, txt)
                    chevron(c, rx - 22 * u - txt.measureText(ellipsize(v, txt, bw * 0.45f)), y + menuRowH() / 2, true)
                } else c.drawText(ellipsize(v, txt, bw * 0.45f), rx, y + menuRowH() / 2 + 5.3f * u, txt)
                txt.textAlign = Paint.Align.LEFT
            }
            txt.color = Color.WHITE
        }
        c.restore()
        // scrollbar for long lists
        if (rows * menuRowH() > view) {
            val frac = view / (rows * menuRowH()); val pos = m.top / (rows * menuRowH())
            fill.color = 0x55FFFFFF
            rf.set(menuBox.right - 6 * u, listTop + pos * view, menuBox.right - 3 * u, listTop + (pos + frac) * view)
            c.drawRoundRect(rf, 2 * u, 2 * u, fill)
        }
    }

    private fun chevron(c: Canvas, x: Float, y: Float, left: Boolean) {
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.2f * u
        val s = 5 * u; val d = if (left) s else -s
        c.drawLine(x - d * 0.5f, y - s, x - d * 1.5f, y, stroke); c.drawLine(x - d * 1.5f, y, x - d * 0.5f, y + s, stroke)
    }

    // --- hints, toast, launch ------------------------------------
    private class Hint(val btn: String, val label: String, val key: Int)
    private val hintRects = ArrayList<Pair<RectF, Int>>()
    private fun drawHints(c: Canvas) {
        hintRects.clear()
        if (tab == 1 && gamePage == null && trophy == null && picker == null && menus.isEmpty() && setPage == null && !setup && !(scanned && all.isEmpty())) return
        val list = ArrayList<Hint>()
        if (gamePage != null && menus.isEmpty() && picker == null) {
            list.add(Hint("A", "Select", KeyEvent.KEYCODE_BUTTON_A)); list.add(Hint("B", "Back", KeyEvent.KEYCODE_BUTTON_B))
        } else if (trophy != null && menus.isEmpty() && picker == null) {
            list.add(Hint("A", "Open", KeyEvent.KEYCODE_BUTTON_A)); list.add(Hint("LB RB", "Rows", 0)); list.add(Hint("B", "Back", KeyEvent.KEYCODE_BUTTON_B))
        } else if (picker != null) {
            list.add(Hint("A", "Use this", KeyEvent.KEYCODE_BUTTON_A)); list.add(Hint("X", "Adjust", KeyEvent.KEYCODE_BUTTON_X)); list.add(Hint("B", "Back", KeyEvent.KEYCODE_BUTTON_B))
        } else if (setup || (scanned && all.isEmpty())) {
            list.add(Hint("A", "Select", KeyEvent.KEYCODE_BUTTON_A))
        } else {
            val onGame = (tab == 0 && homeSel < home.size) || (tab == 1 && lib.isNotEmpty())
            val onHome = tab == 0 && zone == 1          // Home: A and X are printed on the Play / Options buttons
            if (!onHome) list.add(Hint("A", if (zone == 0) "Select" else if (onGame) "Play" else "Open", KeyEvent.KEYCODE_BUTTON_A))
            if (tab == 1 || zone == 0 || homeBtn >= 0) list.add(Hint("B", "Back", KeyEvent.KEYCODE_BUTTON_B))
            if (onGame && zone == 1 && !onHome) list.add(Hint("X", "Options", KeyEvent.KEYCODE_BUTTON_X))
            if (tab == 1) { list.add(Hint("Y", "Filter", KeyEvent.KEYCODE_BUTTON_Y)); list.add(Hint("SEL", "Sort", KeyEvent.KEYCODE_BUTTON_SELECT)) }
            list.add(Hint("LB RB", "Tabs", 0))
            list.add(Hint("☰", "Settings", KeyEvent.KEYCODE_BUTTON_START))
        }
        // compact: small chips, quiet labels
        txt.textSize = 12.5f * u
        var x = W - edge
        val cy = if (tab == 0 && !setup && !(scanned && all.isEmpty())) H - barH / 2 - barLift else H - hintH / 2
        for (h in list.asReversed()) {
            val lw = txt.measureText(h.label)
            txt.textAlign = Paint.Align.RIGHT; txt.color = 0xD9FFFFFF.toInt(); c.drawText(h.label, x, cy + 4.4f * u, txt)
            x -= lw + 6 * u
            txt.textSize = 10.5f * u
            val bw = max(20 * u, txt.measureText(h.btn) + 11 * u)
            rf.set(x - bw, cy - 10 * u, x, cy + 10 * u)
            fill.color = 0xE6FFFFFF.toInt(); c.drawRoundRect(rf, 10 * u, 10 * u, fill)
            txt.color = 0xFF101218.toInt(); txt.textAlign = Paint.Align.CENTER
            c.drawText(h.btn, rf.centerX(), cy + 3.8f * u, txt)
            txt.color = Color.WHITE; txt.textSize = 12.5f * u
            if (h.key != 0) hintRects.add(RectF(rf.left, rf.top, rf.right + lw + 6 * u, rf.bottom) to h.key)
            x = rf.left - 16 * u
        }
        txt.textAlign = Paint.Align.LEFT
    }

    private fun drawToast(c: Canvas, now: Long) {
        val t = toastText ?: return
        if (now > toastUntil) { toastText = null; return }
        txt.textSize = 15 * u
        val s = ellipsize(t, txt, W - 120 * u)
        val w = txt.measureText(s) + 44 * u
        rf.set(W / 2 - w / 2, H - hintH - 66 * u, W / 2 + w / 2, H - hintH - 22 * u)
        fill.color = 0xF0262A33.toInt(); c.drawRoundRect(rf, 22 * u, 22 * u, fill)
        txt.textAlign = Paint.Align.CENTER; c.drawText(s, W / 2, rf.centerY() + 5.3f * u, txt); txt.textAlign = Paint.Align.LEFT
    }

    private fun drawLaunch(c: Canvas) {
        val g = launchGame ?: return
        val a = (launchA * 255).toInt()
        fill.color = Color.BLACK; fill.alpha = a; c.drawRect(0f, 0f, W, H, fill); fill.alpha = 255
        // the game's art, dimmed, exactly like the loading screen that then covers the emulator (no black gap between them)
        val bm = Art.heroCached(g) ?: Art.cover(g)
        if (bm != null) {
            val sc = max(W / bm.width, H / bm.height)
            rf.set((W - bm.width * sc) / 2, (H - bm.height * sc) / 2, (W + bm.width * sc) / 2, (H + bm.height * sc) / 2)
            art.alpha = (110 * launchA).toInt(); c.drawBitmap(bm, null, rf, art); art.alpha = 255
            fill.shader = LinearGradient(0f, H * 0.35f, 0f, H, 0x00000000, 0xF2000000.toInt(), Shader.TileMode.CLAMP)
            fill.alpha = a; c.drawRect(0f, 0f, W, H, fill); fill.shader = null; fill.alpha = 255
        }
        heavy.textSize = 30 * u; heavy.textAlign = Paint.Align.CENTER; heavy.alpha = a
        c.drawText(ellipsize(g.name, heavy, W - 80 * u), W / 2, H / 2, heavy); heavy.alpha = 255; heavy.textAlign = Paint.Align.LEFT
        txt.textSize = 15 * u; txt.textAlign = Paint.Align.CENTER; txt.alpha = (a * 0.75f).toInt()
        c.drawText(if (launchEmu != null) "Starting in $launchEmu…" else "Starting…", W / 2, H / 2 + 30 * u, txt)
        if (g.system == "pc") {   // Moonlight only uses the phone's rumble after a phone button press (with this controller)
            txt.textSize = 14 * u; txt.color = 0xFFC9BEFF.toInt(); txt.alpha = (a * 0.9f).toInt()
            c.drawText("Tap volume once when it starts, for rumble", W / 2, H / 2 + 58 * u, txt); txt.color = Color.WHITE
        }
        bold.alpha = 255; txt.alpha = 255; bold.textAlign = Paint.Align.LEFT; txt.textAlign = Paint.Align.LEFT
    }

    // ------------------------------------------------------------ helpers
    private fun sysName(g: Game) = Systems.byId(g.system)?.name ?: g.system
    /** consoles from newest to oldest (your PC, Steam and Android first; anything unknown at the end) */
    private val SYS_ORDER = listOf("pc", "steam", "android", "switch2", "switch", "ps5", "xsx", "ps4", "xone", "wiiu", "vita", "3ds", "ps3", "x360",
        "wii", "psp", "ds", "xbox", "ps2", "gc", "gba", "dc", "gbc", "n64", "psx", "saturn", "32x", "segacd", "gg", "snes", "gb", "genesis", "md",
        "pce", "sms", "nes", "atari7800", "atari2600")
    private fun sysRank(id: String) = SYS_ORDER.indexOf(id).let { if (it < 0) 999 else it }
    private fun detail(g: Game): String = details.getOrPut(g.id) { detailNow(g) }
    private fun detailNow(g: Game): String {
        val parts = ArrayList<String>()
        parts.add(sysName(g))
        if (g.system != "android") Launch.emulatorFor(context, g)?.let { parts.add(it.name) } ?: parts.add("no emulator installed")
        if (g.minutes > 0) parts.add(playTime(g.minutes))
        if (g.id == Prefs.playing) parts.add("Playing now") else if (g.lastPlayed > 0) parts.add(ago(g.lastPlayed))
        return parts.joinToString(" • ")
    }
    private fun sessionWhen(t: Long): String {
        val d = (System.currentTimeMillis() - t) / 86_400_000L
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(t))
        return when { d < 1 && android.text.format.DateUtils.isToday(t) -> "Today, $time"; d < 2 -> "Yesterday, $time"
            else -> DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(t)) }
    }
    private fun playTime(m: Int) = if (m >= 60) "${m / 60} h ${m % 60} m played" else "$m m played"
    /** "2 days ago", like WinPlay */
    private fun ago(t: Long): String {
        if (t <= 0) return "Never played"
        val m = (System.currentTimeMillis() - t) / 60000
        return when {
            m < 2 -> "Just now"; m < 60 -> "$m minutes ago"; m < 120 -> "1 hour ago"; m < 1440 -> "${m / 60} hours ago"
            m < 2880 -> "Yesterday"; m < 43200 -> "${m / 1440} days ago"; m < 86400 -> "1 month ago"
            m < 525600 -> "${m / 43200} months ago"; else -> "Over a year ago"
        }
    }
    private fun ellipsize(s: String, p: TextPaint, w: Float) = TextUtils.ellipsize(s, p, max(1f, w), TextUtils.TruncateAt.END).toString()
    private val wrapCache = LruCache<String, List<String>>(256)
    private fun wrap(c: Canvas, s: String, w: Float, x: Float, y: Float, p: TextPaint, maxLines: Int) {
        val key = "$s|${w.toInt()}|${p.textSize.toInt()}|$maxLines"
        val shown = wrapCache.get(key) ?: run {
            val lines = ArrayList<String>(); var line = ""
            for (wd in s.split(' ')) {
                val t = if (line.isEmpty()) wd else "$line $wd"
                if (p.measureText(t) > w && line.isNotEmpty()) { lines.add(line); line = wd } else line = t
            }
            if (line.isNotEmpty()) lines.add(line)
            val out = lines.take(maxLines).toMutableList()
            if (lines.size > maxLines) out[maxLines - 1] = lines.drop(maxLines - 1).joinToString(" ")
            out.map { ellipsize(it, p, w) }.also { wrapCache.put(key, it) }
        }
        for ((k, l) in shown.withIndex()) c.drawText(l, x, y + k * p.textSize * 1.2f, p)
    }
    private fun drawStar(c: Canvas, cx: Float, cy: Float, r: Float) {
        path.reset()
        for (i in 0 until 10) {
            val rr = if (i % 2 == 0) r else r * 0.45f
            val a = -PI / 2 + i * PI / 5
            val x = cx + (rr * cos(a)).toFloat(); val y = cy + (rr * sin(a)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close(); c.drawPath(path, fill)
    }
    private fun sysColor(id: String): Int = when (id) {
        "gc" -> 0xFF5B3FA8; "wii", "wiiu" -> 0xFF2E8BC9; "switch" -> 0xFFD8333D; "3ds", "ds" -> 0xFFB8323A
        "gba" -> 0xFF4B3C9E; "gbc", "gb" -> 0xFF6E9A3B; "nes", "snes" -> 0xFF8A8A92; "n64" -> 0xFF2E7D4F
        "psx", "ps2", "ps3" -> 0xFF2D4FA6; "psp", "vita" -> 0xFF2F3E8C; "steam" -> 0xFF1B2838; "android" -> 0xFF2E7D5B
        else -> 0xFF444A55
    }.toInt()
    private fun darken(c: Int, f: Float) = Color.rgb((Color.red(c) * f).toInt(), (Color.green(c) * f).toInt(), (Color.blue(c) * f).toInt())

    private fun icon(pkg: String): AppArt? {
        icons.get(pkg)?.let { return it }
        if (!iconPending.add(pkg)) return null
        iconPool.execute {
            val a = try {
                val d: Drawable = context.packageManager.getApplicationIcon(pkg)
                val s = (72 * u).toInt().coerceIn(64, 288)
                val ic = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888).also { b -> val cv = Canvas(b); d.setBounds(0, 0, s, s); d.draw(cv) }
                // card background: modern icons have a separate background layer, so that layer is stretched to fill the card.
                // Older icons: the icon itself, shrunk to a few pixels and stretched back up, which gives a soft blur of its colours.
                val bw = 120; val bh = 180
                val bg = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                val cv = Canvas(bg); cv.drawColor(0xFF1A1D24.toInt())
                val back = (d as? android.graphics.drawable.AdaptiveIconDrawable)?.background
                if (back != null) { back.setBounds(-(bh - bw) / 2 - bh / 4, -bh / 4, bw + (bh - bw) / 2 + bh / 4, bh + bh / 4); back.draw(cv) }
                else {
                    val t = Bitmap.createScaledBitmap(ic, 4, 6, true)
                    cv.drawBitmap(t, null, Rect(-bw / 3, -bh / 3, bw + bw / 3, bh + bh / 3), Paint(Paint.FILTER_BITMAP_FLAG)); t.recycle()
                }
                // the icon edge to edge, without the phone's round/squircle mask: background layer + artwork, filling a square
                val fs = (120 * u).toInt().coerceIn(128, 480)
                val full = Bitmap.createBitmap(fs, fs, Bitmap.Config.ARGB_8888)
                val fc = Canvas(full)
                val ad = d as? android.graphics.drawable.AdaptiveIconDrawable
                if (ad != null) {
                    val m = (fs * 0.14f).toInt()                        // trim the outer bleed so the art sits like the real icon
                    ad.background?.let { it.setBounds(-m, -m, fs + m, fs + m); it.draw(fc) }
                    ad.foreground?.let { it.setBounds(-m, -m, fs + m, fs + m); it.draw(fc) }
                } else {
                    fc.drawBitmap(bg, null, Rect(0, 0, fs, fs), Paint(Paint.FILTER_BITMAP_FLAG))
                    val p = fs / 8; fc.drawBitmap(ic, null, Rect(p, p, fs - p, fs - p), Paint(Paint.FILTER_BITMAP_FLAG))
                }
                AppArt(ic, bg, full)
            } catch (_: Exception) { null }
            ui.post { iconPending.remove(pkg); if (a != null) { icons.put(pkg, a); kick() } }
        }
        return null
    }

    private fun buzz() = rumble(Fx.TICK)

    // ------------------------------------------------------------ rumble
    // Phone motor by default. "Use controller rumble" sends it to the controller instead, when that controller has motors.
    private enum class Fx { TICK, DETENT, CLICK, HEAVY }
    private val phoneVib: android.os.Vibrator? by lazy {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)?.defaultVibrator
    }
    private fun rumble(fx: Fx) = Rumble.play(context, Rumble.Fx.valueOf(fx.name), lastPadId, padMode)
    fun padHasRumble(): Boolean = try {
        @Suppress("DEPRECATION") InputDevice.getDeviceIds().any { id ->
            val d = InputDevice.getDevice(id)
            d != null && (d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD && d.vibrator.hasVibrator()
        }
    } catch (_: Exception) { false }

    // ------------------------------------------------------------ actions
    private fun current(): Game? = if (tab == 0) home.getOrNull(homeSel) else lib.getOrNull(libSel)

    private fun activate() {
        if (setup) { act.askStorage(); return }
        if (scanned && all.isEmpty()) { if (setupSel == 0) act.pickFolder() else openSettings(); return }
        if (zone == 0) {
            when (topSel) { 0 -> { tab = 0; zone = 1 }; 1 -> { tab = 1; zone = 1 }; 2 -> openSettings() }
            kick(); return
        }
        if (zone == 2) { if (hdrSel == 0) cycleSort() else openFilter(); return }
        if (tab == 0) {
            if (homeSel > home.size) { homeBtn = -1; openTrophy(); return }
            if (homeSel >= home.size) { tab = 1; homeBtn = -1; kick(); return }
            if (homeBtn == 1) { openOptions(home[homeSel]); return }
            if (homeBtn == 2) { act.closeGame(home[homeSel]); homeBtn = -1; return }
            playOrAsk(home[homeSel])
        } else lib.getOrNull(libSel)?.let { playOrAsk(it) }
    }

    private fun focusSig() = "${trophy?.row} ${trophy?.rows?.getOrNull(trophy?.row ?: 0)?.sel} ${story?.i} ${gallery?.i} ${gamePage?.sel} ${achView?.sel} ${setPage?.cat} ${setPage?.col} ${setPage?.sel} $tab $zone $topSel $hdrSel ${picker?.sel} $homeSel $homeBtn $libSel ${menus.size} ${menus.lastOrNull()?.sel} $setupSel"

    private fun move(dx: Int, dy: Int) {
        val before = focusSig()
        moveInner(dx, dy)
        if (focusSig() != before) rumble(Fx.TICK)
    }

    /** right-stick wheel: one step forward/back through whatever list has focus */
    private fun moveAny(d: Int) {
        val before = focusSig()
        cropper?.let { k -> cropZoom(k, if (d > 0) 1.06f else 1f / 1.06f, cropFrame.centerX(), cropFrame.centerY()); kick(); return }
        story?.let { st -> storyStep(st, d); return }
        gallery?.let { gl -> galStep(gl, d); return }
        when {
            achView != null -> { val v = achView!!; v.follow = true; v.sel = (v.sel + d).coerceIn(0, max(0, achCount(v) - 1)) }
            picker != null -> { val p = picker!!; p.sel = (p.sel + d).coerceIn(0, max(0, p.opts.size - 1)) }
            menus.isNotEmpty() -> { val m = menus.last(); m.sel = (m.sel + d).coerceIn(0, m.items.size - 1); m.follow = true }
            gamePage != null -> { val p = gamePage!!; p.follow = true; p.sel = (p.sel + d).coerceIn(0, max(0, p.items.size - 1)) }
            trophy != null -> trMove(trophy!!, d, 0)
            setPage != null -> { val p = setPage!!; if (p.col == 0) spMove(p, 0, d) else { p.follow = true; p.sel = (p.sel + d).coerceIn(0, max(0, p.cats[p.cat].second.size - 1)) } }
            setup || (scanned && all.isEmpty()) -> {}
            zone == 0 -> topSel = (topSel + d).coerceIn(0, 2)
            tab == 0 -> { homeBtn = -1; homeSel = (homeSel + d).coerceIn(0, homeLast()) }
            else -> { libSel = (libSel + d).coerceIn(0, max(0, lib.size - 1)); clampLib() }
        }
        if (focusSig() != before) { rumble(Fx.DETENT); kick() }
    }

    private fun moveInner(dx: Int, dy: Int) {
        cropper?.let { k -> k.ox -= dx * 18 * u; k.oy -= dy * 18 * u; cropClamp(k); kick(); return }
        story?.let { st -> if (dx != 0) storyStep(st, dx); return }
        gallery?.let { gl -> if (dx != 0) galStep(gl, dx); return }
        achView?.let { v -> if (dy != 0) { v.follow = true; v.sel = (v.sel + dy).coerceIn(0, max(0, achCount(v) - 1)) }; kick(); return }
        picker?.let { p -> val cols = pickerCols(p); p.sel = (p.sel + dx + dy * cols).coerceIn(0, max(0, p.opts.size - 1)); kick(); return }
        if (menus.isNotEmpty()) {
            val m = menus.last()
            if (dy != 0) { m.sel = (m.sel + dy).coerceIn(0, m.items.size - 1); m.follow = true }
            else { val it = m.items.getOrNull(m.sel); val f = if (dx < 0) it?.left else it?.right; if (f != null) { f(); rumble(Fx.CLICK) } }
            kick(); return
        }
        gamePage?.let { p -> gpMove(p, dx, dy); kick(); return }
        trophy?.let { t -> trMove(t, dx, dy); kick(); return }
        setPage?.let { p -> spMove(p, dx, dy); kick(); return }
        if (setup) return
        if (scanned && all.isEmpty()) { if (dx != 0) setupSel = if (dx > 0) 1 else 0; kick(); return }
        if (zone == 0) {
            if (dy > 0) zone = 1
            else if (dx != 0) topSel = (topSel + dx).coerceIn(0, 2)
            kick(); return
        }
        if (tab == 0) {
            if (homeBtn >= 0) {
                when {
                    dy < 0 -> homeBtn = -1
                    dx != 0 && homeSel < home.size -> homeBtn = (homeBtn + dx).coerceIn(0, if (home[homeSel].id == Prefs.playing) 2 else 1)
                }
            } else when {
                dy < 0 -> { zone = 0; topSel = 0 }
                dy > 0 -> homeBtn = 0
                dx != 0 -> { val n = (homeSel + dx).coerceIn(0, homeLast()); if (n != homeSel) homeSel = n }
            }
        } else if (zone == 2) {
            // the floating Sort / Filter buttons (bottom right)
            when { dy < 0 -> zone = 1; dx != 0 -> hdrSel = (hdrSel + dx).coerceIn(0, 1) }
        } else {
            val r = rowIndexOf(libSel)
            if (r < 0) { if (dy < 0) { zone = 0; topSel = 1 } else if (dy > 0) { zone = 2; hdrSel = 1 } }
            else if (dx != 0) {
                val row = lrows[r]; libSel = (libSel + dx).coerceIn(row.start, row.start + row.count - 1)   // stay on the row
            } else if (dy != 0) {
                val col = libSel - lrows[r].start
                var j = r + dy
                while (j in lrows.indices && lrows[j].header != null) j += dy
                if (j in lrows.indices) libSel = lrows[j].start + min(col, lrows[j].count - 1)
                else if (dy < 0) { zone = 0; topSel = 1 }
                else { zone = 2; hdrSel = 1 }
            }
            clampLib()
        }
        kick()
    }

    private fun switchTab(d: Int) {
        val n = (tab + d).coerceIn(0, 1)
        if (n != tab) { tab = n; zone = 1; homeBtn = -1; topSel = n; rumble(Fx.CLICK); kick() }
    }

    private fun cycleSort() { Prefs.sort = (Prefs.sort + 1) % 3; rebuild(); libSel = 0; libYTarget = 0f; kick() }

    private fun openFilter() {
        val present = all.map { it.system }.toSet()
        val systems = (Systems.LIST + listOf(Systems.STEAM, Systems.ANDROID)).filter { it.id in present }.sortedBy { sysRank(it.id) }
        val items = ArrayList<Item>()
        items.add(Item("All Games", { if (filter == null) "✓" else null }, pick = { filter = null; rebuild(); libSel = 0; libYTarget = 0f; menus.clear() }))
        for (s in systems) {
            val count = all.count { it.system == s.id && (Prefs.showHidden || !it.hidden) }
            items.add(Item(s.name, { if (filter == s.id) "✓" else "$count" }, pick = { filter = s.id; rebuild(); libSel = 0; libYTarget = 0f; menus.clear() }))
        }
        push(Menu("Show", items))
    }

    private fun push(m: Menu) { menus.add(m); rumble(Fx.CLICK); kick() }

    private fun onOff(b: Boolean) = if (b) "On" else "Off"

    fun openSettings() {
        val items = listOf(
            Item("Games folder", { Prefs.romDir.substringAfterLast("/0/").ifEmpty { Prefs.romDir } }, pick = { act.pickFolder() }),
            Item("Scan for games", pick = { act.rescan(); toast("Scanning…") }),
            Item("Home layout", { if (Prefs.layout == 0) "Carousel" else "Row" },
                left = { Prefs.layout = 1 - Prefs.layout; kick() }, right = { Prefs.layout = 1 - Prefs.layout; kick() }, pick = { Prefs.layout = 1 - Prefs.layout; kick() }),
            Item("Card shape", { if (sq) "Square" else "Tall" }, sub = "Tall box art, or square",
                left = { toggleShape() }, right = { toggleShape() }, pick = { toggleShape() }),
            Item("Library sort", { SORTS[Prefs.sort.coerceIn(0, 2)] },
                left = { Prefs.sort = (Prefs.sort + 2) % 3; rebuild() }, right = { cycleSort() }, pick = { cycleSort() }),
            Item("Home button setup", { if (act.homeButtonOn()) "On" else "Off" },
                sub = "So the controller\u2019s Home button opens ArmPlay from any game", pick = { openHomeSetup() }),
            Item("Back up settings and art", sub = "Saves everything you set up (settings, history, covers) as one file you choose where to keep",
                pick = { act.exportBackup() }),
            Item("Restore from backup", sub = "Brings it all back after reinstalling ArmPlay. ArmPlay restarts when it\u2019s done",
                pick = { act.importBackup() }),
            Item("Support ArmPlay on Ko-fi", sub = "ko-fi.com/holmwy: only opens if you tap it", pick = { act.openKofi() }),
            Item("App update", { Updates.label() }, sub = "Checks GitHub for a newer ArmPlay now and then; a yellow dot shows when there is one",
                pick = { Updates.tap(context) }, dot = { Updates.available() }),
            Item("Wireless debugging helper", { Adb.label() },
                sub = when (Adb.state) {
                    Adb.State.CONNECTED -> "FPS, airplane mode, closing games, and the Home button always working"
                    Adb.State.NO_WIFI -> "Paired. Works on Wi-Fi only, so it\u2019s off on mobile data"
                    else -> if (Adb.paired) "Paired. Turn on Wireless debugging (ArmPlay does it after a restart)" else "Pair once with Wireless debugging (like Shizuku, built in)"
                },
                pick = {
                    if (!Adb.paired) act.setUpHelper()
                    else if (Adb.state == Adb.State.CONNECTED) push(Menu("Wireless debugging helper", listOf(
                        Item("Status", { "Connected" }),
                        Item("Pair again", pick = { menus.clear(); Adb.forget(); act.setUpHelper() }),
                        Item("Forget", sub = "Turns off FPS, airplane mode and the other extras", pick = { Adb.forget(); menus.clear(); kick() }))))
                    else { toast("Connecting\u2026"); Adb.ensure { ok -> toast(if (ok) "Connected" else if (Adb.state == Adb.State.NO_WIFI) "Needs Wi-Fi" else "Turn on Wireless debugging, then try again") } }
                }),
            Item("Where you play", { if (Prefs.wherePlay && Places.allowed(context)) "On" else "Off" },
                sub = "Recaps show where you play: rough area only (about 1 km), kept on your phone",
                left = { act.toggleWherePlay() }, right = { act.toggleWherePlay() }, pick = { act.toggleWherePlay() }),
            Item("Forget my places", sub = "Removes every place from your sessions", pick = { Places.forgetAll(); toast("Places forgotten") }),
            Item("Mini notifications", { if (!act.notesAllowed()) "Allow" else onOff(Prefs.miniNotes) },
                sub = "While you play: notifications as a tiny pill in the corner, not a banner over the game",
                left = { act.toggleMiniNotes() }, right = { act.toggleMiniNotes() }, pick = { act.toggleMiniNotes() }),
            Item("Volume", { "Select + D-pad" }, sub = "Up / down: volume (hold to keep going), left: mute. Like WinPlay"),
            Item("Check FPS", sub = "With a game open behind ArmPlay: shows what the FPS reading finds", pick = { checkFps() }),
            Item("ArmPlay\u2019s memory", { act.memoryMb()?.let { "$it MB" } ?: "\u2014" },
                sub = "What ArmPlay uses right now. While you play it lets go of its pictures", pick = { kick() }),
            Item("Quick menu", { "Hold Home" }, sub = "In a game: brightness, volume, airplane mode, performance display, close game"),
            Item("Performance display", { "Select + Y" }, sub = "FPS (with the helper), temperatures and battery in the corner"),
            Item("Use as Home screen", { if (act.isDefaultHome()) "Yes" else "No" }, pick = { act.openHomeSettings() }),
            Item("My PC (Moonlight)", { Prefs.pcName.ifEmpty { "Set up" } }, sub = "Your PC\u2019s name as Moonlight shows it. Adds a My PC card that opens WinPlay on it",
                pick = { act.askText("Your PC in Moonlight", "PC name, exactly as in Moonlight", Prefs.pcName) { t -> Prefs.pcName = t; act.rescan(); kick() } }),
            Item("App to open on My PC", { Prefs.pcApp.ifEmpty { "App list" } }, sub = "Exactly as named in Sunshine (blank: show the PC\u2019s app list)",
                pick = { act.askText("App to open on your PC", "e.g. WinPlay (blank = app list)", Prefs.pcApp) { t -> Prefs.pcApp = t; kick() } }),
            Item("Add a Steam game", sub = "Opens in GameNative (or DroidDeck)", pick = {
                act.askText("Add a Steam game", "Game name", "") { t -> if (t.isNotBlank()) { toast("Searching Steam…"); act.searchSteam(t.trim()) } }
            }),
            Item("Add an Android app", pick = { act.pickApp() }),
            Item("Auto-find Android games", { onOff(Prefs.autoAndroidGames) },
                left = { Prefs.autoAndroidGames = !Prefs.autoAndroidGames; act.rescan() }, right = { Prefs.autoAndroidGames = !Prefs.autoAndroidGames; act.rescan() },
                pick = { Prefs.autoAndroidGames = !Prefs.autoAndroidGames; act.rescan() }),
            Item("SteamGridDB key", { if (Prefs.sgdbKey.isEmpty()) "Not set" else "Set" },
                sub = "Optional: better covers for everything. Free key at steamgriddb.com", pick = {
                    act.askText("SteamGridDB API key", "Paste your key", Prefs.sgdbKey, password = true) { t -> Prefs.sgdbKey = t; Art.retryMissing(); kick() }
                }),
            Item("DroidDeck games", { if (DroidDeck.connected()) "Connected" else "Connect" },
                sub = "Lets ArmPlay read DroidDeck\u2019s library (it opens on DroidDeck: tap \u201CUse this folder\u201D)",
                pick = { if (Emus.DROIDDECK.installedPackage(context) == null) toast("DroidDeck isn\u2019t installed") else act.connectDroidDeck() }),
            Item("Add a DroidDeck game", sub = "Opens DroidDeck\u2019s own game list: tap a game and it comes into ArmPlay (repeat for each game)",
                pick = { if (Emus.DROIDDECK.installedPackage(context) == null) toast("DroidDeck isn\u2019t installed") else act.pickDroidDeckGame() }),
            Item("Check DroidDeck", sub = "What ArmPlay found in DroidDeck (if games are missing, send a screenshot of this)", pick = {
                push(Menu("DroidDeck", DroidDeck.report.ifEmpty { listOf("Nothing yet: tap Scan for games first") }.map { Item(it) }))
            }),
            Item("Play time from Android", { if (Usage.allowed(context)) "On" else "Allow" },
                sub = "Usage access: Android games\u2019 play time, and exact time in emulators", pick = { act.openUsageAccess() }),
            Item("Achievement pop-ups", { onOff(Prefs.achPopups) }, sub = "A banner over the game when you unlock one (needs the Home button helper on)",
                left = { Prefs.achPopups = !Prefs.achPopups }, right = { Prefs.achPopups = !Prefs.achPopups }, pick = { Prefs.achPopups = !Prefs.achPopups }),
            Item("Second screen", { act.otherScreen()?.let { Screens.name(it) } ?: "None connected" },
                sub = "A TV, monitor, or a handheld\u2019s second screen"),
            Item("Games open on", { if (Prefs.gamesOnOther) "Other screen" else "This screen" }, sub = "When a second screen is connected",
                left = { Prefs.gamesOnOther = !Prefs.gamesOnOther }, right = { Prefs.gamesOnOther = !Prefs.gamesOnOther }, pick = { Prefs.gamesOnOther = !Prefs.gamesOnOther }),
            Item("Show the game on it", { onOff(Prefs.bannerScreen) }, sub = "Its art and name, big, while you browse",
                left = { Prefs.bannerScreen = !Prefs.bannerScreen; act.updateScreens() }, right = { Prefs.bannerScreen = !Prefs.bannerScreen; act.updateScreens() },
                pick = { Prefs.bannerScreen = !Prefs.bannerScreen; act.updateScreens() }),
            Item("Move ArmPlay to the other screen", sub = "Dual-screen handhelds: ArmPlay on the small screen, games on the big one",
                pick = { act.moveToOtherScreen() }),
            Item("Screenshot", { "Select + R1" }, sub = "While playing. Saved to Pictures \u203A ArmPlay \u203A the game\u2019s name"),
            Item("Removed games", { Prefs.removed().size.takeIf { it > 0 }?.toString() }, sub = "Put back anything you removed", pick = { openRemoved() }),
            Item("RetroAchievements username", { Prefs.raUser.ifEmpty { "Not set" } }, sub = "Your name on retroachievements.org", pick = {
                act.askText("RetroAchievements", "Username", Prefs.raUser) { t -> if (t.trim() != Prefs.raUser) { Prefs.raUser = t; Retro.forget() }; if (Retro.ready()) checkRetro(); kick() }
            }),
            Item("RetroAchievements key", { if (Prefs.raKey.isEmpty()) "Not set" else "Set" }, sub = "Web API key: retroachievements.org \u2192 Settings \u2192 Keys", pick = {
                act.askText("RetroAchievements Web API key", "Paste your Web API key", Prefs.raKey, password = true) { t -> if (t.trim() != Prefs.raKey) { Prefs.raKey = t; Retro.forget() }; if (Retro.ready()) checkRetro(); kick() }
            }),
            Item("Check sign-in", sub = "Achievements unlock in the emulators: sign in to RetroAchievements in each of them too", pick = {
                if (Retro.ready()) checkRetro() else toast("Add your RetroAchievements username and Web API key first")
            }),
            Item("Get all box art again", sub = "Downloads every cover fresh (your own picks stay)", pick = { Art.redoAll(); toast("Getting all box art again\u2026"); kick() }),
            Item("Cover style", { if (Prefs.boxCovers) "Game boxes" else "Artwork" }, sub = "Artwork: plain cover art. Game boxes: the real box, uncropped",
                left = { toggleCovers() }, right = { toggleCovers() }, pick = { toggleCovers() }),
            Item("Retry missing box art", pick = { Art.retryMissing(); toast("Looking again…"); kick() }),
            Item("Emulators", sub = "Which app opens each console", pick = { openEmulators() }),
            Item("Game handoff", { if (Prefs.handoff == 0) "ArmPlay" else "Folder access" },
                sub = if (Prefs.handoff == 0) "ArmPlay passes the file itself (no setup needed)" else "Emulators need your ROMs folder added inside them",
                left = { Prefs.handoff = 1 - Prefs.handoff; kick() }, right = { Prefs.handoff = 1 - Prefs.handoff; kick() }, pick = { Prefs.handoff = 1 - Prefs.handoff; kick() }),
            Item("Rumble", { onOff(Prefs.vibration) },
                left = { Prefs.vibration = !Prefs.vibration }, right = { Prefs.vibration = !Prefs.vibration }, pick = { Prefs.vibration = !Prefs.vibration }),
            Item("Rumble strength", { Rumble.LEVELS[Prefs.rumbleLevel.coerceIn(0, 3)] },
                left = { Prefs.rumbleLevel = (Prefs.rumbleLevel + 3) % 4; rumble(Fx.HEAVY) }, right = { Prefs.rumbleLevel = (Prefs.rumbleLevel + 1) % 4; rumble(Fx.HEAVY) },
                pick = { Prefs.rumbleLevel = (Prefs.rumbleLevel + 1) % 4; rumble(Fx.HEAVY) }),
            Item("Mouse mode", { if (act.homeButtonOn()) "Hold Select + Start" else "Set up" },
                sub = "Turns the controller into a mouse anywhere. Needs the ArmPlay Home button switched on in Accessibility",
                pick = { if (act.homeButtonOn()) openMouseHelp() else act.openAccessibility() }),
            Item("Pointer speed", { arrayOf("Slow", "Normal", "Fast")[Prefs.pointerSpeed.coerceIn(0, 2)] },
                left = { Prefs.pointerSpeed = (Prefs.pointerSpeed + 2) % 3 }, right = { Prefs.pointerSpeed = (Prefs.pointerSpeed + 1) % 3 }, pick = { Prefs.pointerSpeed = (Prefs.pointerSpeed + 1) % 3 }),
            Item("Use controller rumble", { if (Prefs.padRumble) "Controller" else "Phone" },
                sub = if (padHasRumble()) "Your controller has rumble motors" else "No controller with rumble connected, so the phone vibrates",
                left = { Prefs.padRumble = !Prefs.padRumble }, right = { Prefs.padRumble = !Prefs.padRumble }, pick = { Prefs.padRumble = !Prefs.padRumble }),
            Item("Open games without asking", sub = "Opens ArmPlay\u2019s permissions: allow it to open other apps", pick = { act.openAppPermissions() }),
            Item("Show hidden games", { onOff(Prefs.showHidden) },
                left = { Prefs.showHidden = !Prefs.showHidden; rebuild() }, right = { Prefs.showHidden = !Prefs.showHidden; rebuild() },
                pick = { Prefs.showHidden = !Prefs.showHidden; rebuild() }),
            Item("ArmPlay " + (try { context.packageManager.getPackageInfo(context.packageName, 0).versionName } catch (_: Exception) { "" }), sub = "${all.size} games • ${Prefs.romDir}"),
        )
        val by = items.associateBy { it.label }
        fun pick(vararg names: String) = names.mapNotNull { n -> by[n] ?: items.firstOrNull { it.label.startsWith(n) } }
        val keep = setPage?.let { it.cat } ?: 0
        setPage = SetPage(listOf(
            "Library" to pick("My PC (Moonlight)", "App to open on My PC", "Games folder", "Scan for games", "Home layout", "Card shape", "Library sort", "Add a Steam game",
                "Add an Android app", "Auto-find Android games", "DroidDeck games", "Check DroidDeck", "Play time from Android", "Show hidden games", "Removed games"),
            "Box art" to pick("Cover style", "SteamGridDB key", "Get all box art again", "Retry missing box art"),
            "Emulators" to pick("Emulators", "Game handoff", "Open games without asking"),
            "Achievements" to pick("RetroAchievements username", "RetroAchievements key", "Check sign-in", "Achievement pop-ups", "Where you play", "Forget my places"),
            "Controller" to pick("Rumble", "Rumble strength", "Use controller rumble", "Mouse mode", "Pointer speed", "Screenshot", "Home button setup"),
            "Screens" to pick("Second screen", "Games open on", "Show the game on it", "Move ArmPlay to the other screen"),
            "Phone" to pick("Back up settings and art", "Restore from backup", "App update", "Support ArmPlay on Ko-fi", "Wireless debugging helper", "Quick menu", "Performance display", "Volume", "Mini notifications", "Check FPS", "ArmPlay\u2019s memory", "Use as Home screen", "Home button setup", "ArmPlay "),
        )).also { it.cat = keep }
        rumble(Fx.CLICK); kick()
    }

    private fun toggleCovers() { Prefs.boxCovers = !Prefs.boxCovers; Art.shapeChanged(); kick() }

    private fun toggleShape() {
        Prefs.cardShape = 1 - Prefs.cardShape
        Art.shapeChanged(); Art.targetH = (cardH() * 1.05f).toInt().coerceAtLeast(200)
        layoutLib(); clampLib(); libY = libYTarget; kick()
    }

    private fun closeSettings() { setPage = null; kick() }

    // ---------- settings page geometry ----------
    private fun spTop() = 66 * u
    private fun spSideW() = 150 * u
    private fun spX0() = edge + spSideW() + 18 * u
    private fun spCols() = max(1, ((W - edge - spX0() + 10 * u) / (185 * u + 10 * u)).toInt())
    private fun spTileW() = (W - edge - spX0() - (spCols() - 1) * 10 * u) / spCols()
    private fun spTileH() = 54 * u
    private fun spMaxTop(p: SetPage): Float {
        val rows = (p.cats[p.cat].second.size + spCols() - 1) / spCols()
        return max(0f, rows * (spTileH() + 10 * u) - (H - spTop() - 14 * u))
    }

    private fun drawSettings(c: Canvas, p: SetPage) {
        fill.color = 0xF70B0D12.toInt(); c.drawRect(0f, 0f, W, H, fill)
        bold.textSize = 22 * u; bold.textAlign = Paint.Align.LEFT
        c.drawText("Settings", edge, 42 * u, bold)
        val xx = W - edge - 14 * u; val xy = 34 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        // categories
        for ((i, cat) in p.cats.withIndex()) {
            val y = spTop() + i * 40 * u          // 7 categories fit a phone held sideways
            rf.set(edge - 8 * u, y, edge + spSideW(), y + 36 * u)
            if (i == p.cat) { fill.color = 0x2EFFFFFF; c.drawRoundRect(rf, 18 * u, 18 * u, fill) }
            if (i == p.cat && p.col == 0 && padMode && menus.isEmpty()) accentRing(c, rf, 18 * u, 2.5f * u, false)
            txt.textSize = 15 * u; txt.color = if (i == p.cat) Color.WHITE else 0xA6FFFFFF.toInt()
            c.drawText(cat.first, edge + 8 * u, y + 23.5f * u, txt)
            if (cat.second.any { it.dot?.invoke() == true }) dot(c, edge + 8 * u + txt.measureText(cat.first) + 10 * u, y + 13 * u, 4 * u)
        }
        txt.color = Color.WHITE
        // tiles
        val items = p.cats[p.cat].second
        val cols = spCols(); val tw = spTileW(); val th = spTileH()
        val view = H - spTop() - 14 * u
        if (p.col == 1 && p.follow) {
            val sy = (p.sel / cols) * (th + 10 * u)
            if (sy < p.topTarget) p.topTarget = sy
            if (sy + th > p.topTarget + view) p.topTarget = sy + th - view
        }
        p.topTarget = p.topTarget.coerceIn(0f, spMaxTop(p))
        if (!dragging) { p.top += (p.topTarget - p.top) * 0.35f; if (abs(p.top - p.topTarget) > 0.5f) postInvalidateOnAnimation() else p.top = p.topTarget }
        c.save(); c.clipRect(spX0() - 6 * u, spTop() - 6 * u, W, H)
        for ((i, it) in items.withIndex()) {
            val x = spX0() + (i % cols) * (tw + 10 * u); val y = spTop() + (i / cols) * (th + 10 * u) - p.top
            if (y > H || y + th < 0) continue
            rf.set(x, y, x + tw, y + th)
            val on = p.col == 1 && i == p.sel
            fill.color = if (on) 0x2EFFFFFF else 0x17FFFFFF; c.drawRoundRect(rf, 14 * u, 14 * u, fill)
            if (on && padMode && menus.isEmpty()) { rf.set(x - 2.5f * u, y - 2.5f * u, x + tw + 2.5f * u, y + th + 2.5f * u); accentRing(c, rf, 16.5f * u, 2.6f * u, false) }
            val v = it.value?.invoke()
            val active = it.pick != null || it.right != null
            if (it.dot?.invoke() == true) dot(c, x + tw - 14 * u, y + 14 * u, 5 * u)
            txt.textSize = 14 * u; txt.color = if (active) Color.WHITE else 0xB3FFFFFF.toInt()
            c.drawText(ellipsize(it.label, txt, tw - (if (it.left != null) 44 else 26) * u), x + 13 * u, y + 23 * u, txt)
            val line2 = v ?: it.sub
            if (line2 != null) {
                txt.textSize = 12.5f * u
                txt.color = if (v != null) 0xFFC9BEFF.toInt() else 0x8CFFFFFF.toInt()       // values in a soft accent, notes in grey
                c.drawText(ellipsize(line2, txt, tw - 26 * u), x + 13 * u, y + 41 * u, txt)
            }
            if (it.left != null) {   // a setting you can change: small arrows hint that A (or a tap) cycles it
                txt.textSize = 13 * u; txt.color = 0x8CFFFFFF.toInt(); txt.textAlign = Paint.Align.RIGHT
                c.drawText("\u2039 \u203A", x + tw - 12 * u, y + 24 * u, txt); txt.textAlign = Paint.Align.LEFT
            }
            txt.color = Color.WHITE
        }
        c.restore()
    }

    private fun spTileAt(p: SetPage, x: Float, y: Float): Int? {
        if (x < spX0() || y < spTop()) return null
        val cols = spCols(); val tw = spTileW(); val th = spTileH()
        val col = ((x - spX0()) / (tw + 10 * u)).toInt(); if (col !in 0 until cols || x - spX0() - col * (tw + 10 * u) > tw) return null
        val row = ((y - spTop() + p.top) / (th + 10 * u)).toInt()
        val i = row * cols + col
        return if (i in p.cats[p.cat].second.indices) i else null
    }

    private fun spMove(p: SetPage, dx: Int, dy: Int) {
        val n = p.cats[p.cat].second.size; val cols = spCols()
        if (p.col == 0) {
            if (dy != 0) { p.cat = (p.cat + dy).coerceIn(0, p.cats.size - 1); p.sel = 0; p.top = 0f; p.topTarget = 0f }
            else if (dx > 0 && n > 0) { p.col = 1; p.sel = 0 }
        } else {
            p.follow = true
            if (dx < 0 && p.sel % cols == 0) p.col = 0
            else if (dx != 0) p.sel = (p.sel + dx).coerceIn(0, n - 1)
            else if (dy != 0) { val t = p.sel + dy * cols; if (t in 0 until n) p.sel = t else if (dy > 0 && p.sel / cols < (n - 1) / cols) p.sel = n - 1 }
        }
    }
    private fun spActivate(p: SetPage) {
        if (p.col == 0) { if (p.cats[p.cat].second.isNotEmpty()) { p.col = 1; p.sel = 0 }; kick(); return }
        val it = p.cats[p.cat].second.getOrNull(p.sel) ?: return
        val f = it.pick ?: it.right ?: return
        rumble(Fx.CLICK); f(); kick()
    }

    /** Settings > Emulators: which app each console opens in. Left/right (or tap) switches when you have more than one. */
    /** the steps the phone needs before the Home button can bring ArmPlay up over a game */
    private fun openHomeSetup() {
        push(Menu("Home button setup", listOf(
            Item("1. Accessibility: ArmPlay Home button", { if (act.homeButtonOn()) "On \u2713" else "Turn on" },
                sub = "Leave its \u201Cshortcut\u201D switch OFF (that\u2019s the floating button you don\u2019t want)", pick = { act.openAccessibility() }),
            Item("2. Allow opening from the background", { "Open" },
                sub = "Xiaomi: \u201COpen new windows while running in the background\u201D \u2192 Always allow", pick = { act.openAppPermissions() }),
            Item("3. Autostart", { "Open" }, sub = "Xiaomi: turn Autostart ON for ArmPlay, so the phone doesn\u2019t switch the helper off", pick = { act.openAutostart() }),
            Item("4. Battery: no restrictions", { "Open" }, sub = "ArmPlay \u2192 No restrictions / Don\u2019t optimize", pick = { act.openBattery() }),
        )))
    }

    private fun openMouseHelp() {
        push(Menu("Mouse mode", listOf(
            Item("Hold Select + Start", { "On / off" }),
            Item("Left stick", { "Move the pointer" }),
            Item("Right stick", { "Scroll" }),
            Item("A", { "Tap  (hold and move to drag)" }),
            Item("X", { "Long-press" }),
            Item("B", { "Back" }),
            Item("Y", { "Notifications" }),
            Item("Start / Select", { "Home screen / Recent apps" }),
            Item("LT (hold)", { "Slow, precise pointer" }),
            Item("D-pad", { "Nudge the pointer" }),
            Item("External display", { "Push past the edge" }, sub = "Or click a stick to jump between the phone and the external display"),
            Item("Home button", { "ArmPlay" }),
        )))
    }

    // ---------- art picker ----------
    fun showPicker(g: Game, kind: Int, opts: List<Art.Opt>) {
        menus.clear()
        val p = Picker(g, kind, opts); picker = p
        val th = (pickerCellH(p) * 1.1f).toInt()
        opts.forEachIndexed { i, o ->
            thumbPool.execute {
                if (picker !== p) return@execute
                val bm = try { Art.thumb(o.thumb, th) } catch (_: Exception) { null }
                ui.post { if (picker === p && bm != null) { p.thumbs[i] = bm; kick() } }
            }
        }
        rumble(Fx.CLICK); kick()
    }
    private fun closePicker() { picker = null; kick() }
    private fun pickerChoose() {
        val p = picker ?: return
        val o = p.opts.getOrNull(p.sel) ?: return
        closePicker(); toast(if (p.kind == 0) "Changing cover\u2026" else "Changing background\u2026")
        thumbPool.execute {
            val ok = try { Art.setMine(p.g, p.kind, o.full) } catch (_: Exception) { false }
            ui.post { toast(if (ok) (if (p.kind == 0) "Cover changed" else "Background changed") else "Couldn\u2019t download that one") }
        }
    }
    /** picker: open the highlighted picture in the move / zoom editor instead of using it as is */
    private fun pickerAdjust() {
        val p = picker ?: return
        val o = p.opts.getOrNull(p.sel) ?: return
        closePicker(); act.adjustUrl(p.g, p.kind, o.full)
    }
    private fun pickerCellH(p: Picker) = if (p.kind == 0) (if (sq) 120 * u else 150 * u) else 70 * u
    private fun pickerCellW(p: Picker) = if (p.kind == 0) (if (sq) 120 * u else 100 * u) else 216 * u
    private fun pickerCols(p: Picker) = max(1, ((W - 2 * edge + 12 * u) / (pickerCellW(p) + 12 * u)).toInt())
    private fun pickerTop() = 62 * u
    private fun pickerMaxTop(p: Picker): Float {
        val rows = (p.opts.size + pickerCols(p) - 1) / pickerCols(p)
        return max(0f, rows * (pickerCellH(p) + 12 * u) - (H - hintH - pickerTop() - 10 * u))
    }
    private fun pickerIndexAt(p: Picker, x: Float, y: Float): Int? {
        val cols = pickerCols(p); val cw = pickerCellW(p); val ch = pickerCellH(p)
        val gx = (W - (cols * cw + (cols - 1) * 12 * u)) / 2
        val col = ((x - gx) / (cw + 12 * u)).toInt(); if (col !in 0 until cols || x < gx) return null
        val row = ((y - pickerTop() + p.top) / (ch + 12 * u)).toInt(); if (y < pickerTop()) return null
        val i = row * cols + col
        return if (i in p.opts.indices) i else null
    }
    private fun drawPicker(c: Canvas, p: Picker) {
        fill.color = 0xF00B0D12.toInt(); c.drawRect(0f, 0f, W, H, fill)
        bold.textSize = 20 * u; bold.textAlign = Paint.Align.LEFT
        c.drawText(ellipsize((if (p.kind == 0) "Choose cover \u2022 " else "Choose background \u2022 ") + p.g.name, bold, W - 2 * edge - 60 * u), edge, 40 * u, bold)
        val xx = W - edge - 14 * u; val xy = 32 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        val cols = pickerCols(p); val cw = pickerCellW(p); val ch = pickerCellH(p)
        val gx = (W - (cols * cw + (cols - 1) * 12 * u)) / 2
        // keep the selection in view (controller); a finger scroll just moves the list
        val view = H - hintH - pickerTop() - 10 * u
        val sr = p.sel / cols; val sy = sr * (ch + 12 * u)
        if (!dragging) {
            if (padMode) { if (sy < p.topTarget) p.topTarget = sy; if (sy + ch > p.topTarget + view) p.topTarget = sy + ch - view }
            p.topTarget = p.topTarget.coerceIn(0f, pickerMaxTop(p))
            p.top += (p.topTarget - p.top) * 0.3f; if (abs(p.top - p.topTarget) > 0.5f) postInvalidateOnAnimation() else p.top = p.topTarget
        }
        c.save(); c.clipRect(0f, pickerTop() - 8 * u, W, H - hintH)
        for (i in p.opts.indices) {
            val x = gx + (i % cols) * (cw + 12 * u); val y = pickerTop() + (i / cols) * (ch + 12 * u) - p.top
            if (y > H || y + ch < 0) continue
            rf.set(x, y, x + cw, y + ch)
            val bm = p.thumbs[i]
            if (bm != null) {
                val s = max(cw / bm.width, ch / bm.height)
                crop.setScale(s, s); crop.postTranslate(x + (cw - bm.width * s) / 2, y + (ch - bm.height * s) / 2)
                val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
                art.shader = sh; c.drawRoundRect(rf, 10 * u, 10 * u, art); art.shader = null
            } else { fill.color = 0x22FFFFFF; c.drawRoundRect(rf, 10 * u, 10 * u, fill) }
            if (p.opts[i].label != "SteamGridDB") {   // say where the special ones come from
                txt.textSize = 10 * u; val lw = min(txt.measureText(p.opts[i].label) + 10 * u, cw - 8 * u)
                fill.color = 0xB0000000.toInt(); rf.set(x + 4 * u, y + ch - 20 * u, x + 4 * u + lw, y + ch - 4 * u); c.drawRoundRect(rf, 6 * u, 6 * u, fill)
                c.drawText(ellipsize(p.opts[i].label, txt, lw - 10 * u), x + 9 * u, y + ch - 8.5f * u, txt)
            }
            if (i == p.sel && padMode) { rf.set(x - 2.5f * u, y - 2.5f * u, x + cw + 2.5f * u, y + ch + 2.5f * u); accentRing(c, rf, 12.5f * u, 3 * u, false) }
        }
        c.restore()
    }

    private fun checkRetro() { toast("Checking RetroAchievements\u2026"); Retro.check { _, msg -> toast(msg) } }

    // ---------- your own picture: move / zoom it into the frame (the card's or background's exact shape) ----------
    private val cropFrame = RectF(); private val cropBtns = arrayOf(RectF(), RectF(), RectF())
    fun showCrop(g: Game, kind: Int, bm: Bitmap, restore: FloatArray? = null, fromOrig: Boolean = false) {
        menus.clear(); picker = null; achView = null; cropper = Crop(g, kind, bm, restore, fromOrig); rumble(Fx.CLICK); kick()
    }
    private fun cropAspect(k: Crop) = if (k.kind == 0) (if (sq) 1f else 2f / 3f) else W / (H * HERO_H)
    private fun layoutCropFrame(k: Crop) {
        val top = 60 * u; val bot = H - 64 * u; val l = edge; val r = W - edge
        val a = cropAspect(k); var fh = bot - top; var fw = fh * a
        if (fw > r - l) { fw = r - l; fh = fw / a }
        cropFrame.set(W / 2 - fw / 2, top + (bot - top - fh) / 2, W / 2 + fw / 2, top + (bot - top + fh) / 2)
    }
    // zoom goes all the way out to the whole picture (the empty part is a soft blur of it) and far in
    private fun cropFitScale(k: Crop) = min(cropFrame.width() / k.bm.width, cropFrame.height() / k.bm.height)
    private fun cropFillScale(k: Crop) = max(cropFrame.width() / k.bm.width, cropFrame.height() / k.bm.height)
    private fun cropMinScale(k: Crop) = cropFitScale(k)
    private fun cropMaxScale(k: Crop) = cropFillScale(k) * 6f
    private fun cropClamp(k: Crop) {
        val fw = cropFrame.width(); val fh = cropFrame.height()
        k.s = k.s.coerceIn(cropMinScale(k), cropMaxScale(k))
        val iw = k.bm.width * k.s; val ih = k.bm.height * k.s
        k.ox = if (iw >= fw) k.ox.coerceIn(fw - iw, 0f) else k.ox.coerceIn(0f, fw - iw)
        k.oy = if (ih >= fh) k.oy.coerceIn(fh - ih, 0f) else k.oy.coerceIn(0f, fh - ih)
    }
    private fun cropReset(k: Crop) {
        layoutCropFrame(k)
        val r = if (!k.ready) k.restore else null
        if (r != null) {     // "Adjust" again: the frame where you left it on the whole picture
            k.s = r[0] * cropFrame.width(); k.ox = r[1] * cropFrame.width(); k.oy = r[2] * cropFrame.height(); k.fit = r[3] > 0.5f
            k.ready = true; cropClamp(k); return
        }
        k.s = if (k.fit) cropFitScale(k) else cropFillScale(k)
        k.ox = (cropFrame.width() - k.bm.width * k.s) / 2; k.oy = (cropFrame.height() - k.bm.height * k.s) / 2
        k.ready = true
    }
    /** zoom by f around a point on the screen */
    private fun cropZoom(k: Crop, f: Float, px: Float, py: Float) {
        val fx = px - cropFrame.left; val fy = py - cropFrame.top
        val ns = (k.s * f).coerceIn(cropMinScale(k), cropMaxScale(k)); val r = ns / k.s
        k.ox = fx - (fx - k.ox) * r; k.oy = fy - (fy - k.oy) * r; k.s = ns
        cropClamp(k)
    }
    private fun drawCrop(c: Canvas, k: Crop, dt: Float): Boolean {
        layoutCropFrame(k)
        if (!k.ready) cropReset(k)
        var moving = false
        if (k.vx != 0f || k.vy != 0f) { k.ox -= k.vx * 420 * u * dt; k.oy -= k.vy * 420 * u * dt; cropClamp(k); moving = true }   // push right: look further right
        fill.color = 0xF5080A0E.toInt(); c.drawRect(0f, 0f, W, H, fill)
        val f = cropFrame
        mtx.setScale(k.s, k.s); mtx.postTranslate(f.left + k.ox, f.top + k.oy)
        art.alpha = 60; c.drawBitmap(k.bm, mtx, art); art.alpha = 255          // what's outside the frame, faint
        c.save(); c.clipRect(f)
        blur.alpha = 255; rf.set(f); c.drawBitmap(k.tiny, null, rf, blur); fill.color = 0x40000000; c.drawRect(f, fill)   // shows only where the picture doesn't reach
        c.drawBitmap(k.bm, mtx, art)
        c.restore()
        rf.set(f.left - 2.5f * u, f.top - 2.5f * u, f.right + 2.5f * u, f.bottom + 2.5f * u); accentRing(c, rf, 4 * u, 2.5f * u, false)
        bold.textSize = 19 * u; bold.textAlign = Paint.Align.LEFT
        c.drawText(ellipsize((if (k.kind == 0) "Cover \u2022 " else "Background \u2022 ") + k.g.name, bold, W - 2 * edge), edge, 36 * u, bold)
        txt.textSize = 13 * u; txt.color = 0xB3FFFFFF.toInt(); txt.textAlign = Paint.Align.LEFT
        c.drawText(if (padMode) "Left stick: look around  \u2022  LB / RB or right stick: zoom in and out" else "Drag to move  \u2022  Pinch to zoom in and out", edge, 54 * u, txt)
        txt.color = Color.WHITE
        // Cancel  |  Fit whole picture / Fill the frame  |  Save
        txt.textSize = 13 * u
        val labels = arrayOf("Cancel", if (k.fit) "Fill the frame" else "Whole picture", "Save")
        val badges = arrayOf("B", "Y", "A")
        val bh = 30 * u; val gap = 10 * u
        val ws = labels.map { txt.measureText(it) + 50 * u }
        var bx = W / 2 - (ws.sum() + gap * 2) / 2; val by = H - 46 * u
        for (i in 0..2) {
            cropBtns[i].set(bx, by, bx + ws[i], by + bh); bx += ws[i] + gap
            pill(c, cropBtns[i], labels[i], i == 2, false, badge = if (padMode) badges[i] else null)
        }
        return moving
    }
    private fun cropSave(k: Crop) {
        val a = cropAspect(k)
        val ow: Int; val oh: Int
        if (k.kind == 0) { if (sq) { ow = 800; oh = 800 } else { ow = 600; oh = 900 } } else { ow = 1600; oh = (1600 / a).roundToInt() }
        val sc = ow / cropFrame.width()
        val s = k.s; val ox = k.ox; val oy = k.oy; val fit = k.fit
        val params = floatArrayOf(s / cropFrame.width(), ox / cropFrame.width(), oy / cropFrame.height(), if (fit) 1f else 0f)
        cropper = null; toast(if (k.kind == 0) "Saving cover\u2026" else "Saving background\u2026"); kick()
        thumbPool.execute {
            val ok = try {
                val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
                val cv = Canvas(out); val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
                cv.drawBitmap(k.tiny, null, Rect(0, 0, ow, oh), p); cv.drawColor(0x40000000)      // behind any part the picture doesn't reach
                val m = Matrix(); m.setScale(s * sc, s * sc); m.postTranslate(ox * sc, oy * sc)
                cv.drawBitmap(k.bm, m, p)
                Art.setMineBitmap(k.g, k.kind, out).also { out.recycle() }
                    .also { saved -> if (saved) Art.saveOrig(k.g, k.kind, if (k.fromOrig) null else k.bm, params) }   // keep the whole picture for next time
            } catch (_: Throwable) { false }
            ui.post { toast(if (ok) (if (k.kind == 0) "Cover changed" else "Background changed") else "Couldn\u2019t save that picture") }
        }
    }
    private var pinchD = 0f; private var pinchX = 0f; private var pinchY = 0f; private var cropTap = false
    private fun spread(e: MotionEvent) = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    private fun cropTouch(k: Crop, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { padMode = false; downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; cropTap = true; pinchD = 0f }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount >= 2) {
                pinchD = spread(e).coerceAtLeast(1f); pinchX = (e.getX(0) + e.getX(1)) / 2; pinchY = (e.getY(0) + e.getY(1)) / 2; cropTap = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2 && pinchD > 0f) {
                    val d = spread(e).coerceAtLeast(1f); val mx = (e.getX(0) + e.getX(1)) / 2; val my = (e.getY(0) + e.getY(1)) / 2
                    k.ox += mx - pinchX; k.oy += my - pinchY
                    cropZoom(k, d / pinchD, mx, my)
                    pinchD = d; pinchX = mx; pinchY = my
                } else if (e.pointerCount == 1) {
                    if (abs(e.x - downX) > 10 * u || abs(e.y - downY) > 10 * u) cropTap = false
                    if (!cropTap) { k.ox += e.x - lastX; k.oy += e.y - lastY; cropClamp(k) }
                    lastX = e.x; lastY = e.y
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                pinchD = 0f
                val keep = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(keep); lastY = e.getY(keep)
            }
            MotionEvent.ACTION_UP -> {
                if (cropTap) when {
                    cropBtns[0].contains(e.x, e.y) -> { cropper = null; rumble(Fx.TICK) }
                    cropBtns[1].contains(e.x, e.y) -> { k.fit = !k.fit; cropReset(k); rumble(Fx.CLICK) }
                    cropBtns[2].contains(e.x, e.y) -> { rumble(Fx.CLICK); cropSave(k) }
                }
                pinchD = 0f; kick()
            }
            MotionEvent.ACTION_CANCEL -> { pinchD = 0f; kick() }
        }
        return true
    }


    // ---------- Trophy Room: your stats, most played, recently beaten, recent achievements, and recaps ----------
    private class TRow(val title: String, val n: Int, val w: Float, val h: Float,
                       val draw: (Canvas, Int, Float, Float, Boolean) -> Unit, val act: (Int) -> Unit) { var sel = 0; var sx = 0f; var sxT = 0f }
    private class Trophy { var rows: List<TRow> = emptyList(); var row = 0; var top = 0f; var topT = 0f; var follow = true; var key = ""
                           var stats: List<Pair<String, String>> = emptyList() }
    private var trophy: Trophy? = null

    // a recap, told like a story (Spotify Wrapped style): one big fact per screen
    private class Slide(val c1: Int, val c2: Int, val kicker: String, val big: String, val sub: String, val game: Game? = null, val list: List<String> = emptyList(),
                        val places: List<Place> = emptyList())
    private class Story(val slides: List<Slide>) { var i = 0; var t0 = SystemClock.uptimeMillis() }
    private var story: Story? = null
    private class Recap(val label: String, val minutes: Int, val sessions: Int, val days: Int, val games: Int, val top: List<Pair<Game, Int>>,
                        val topSys: Pair<String, Int>?, val longest: Pair<Game, Int>?, val ach: Int, val allTime: Boolean,
                        val places: List<Place> = emptyList())
    /** an area you played in: its name, roughly where it is, and how long you played there */
    private class Place(val name: String, val lat: Double, val lon: Double, val minutes: Int)

    private fun openTrophy() { menus.clear(); trophy = Trophy(); Retro.summary(); rumble(Fx.CLICK); kick() }

    private fun hours(m: Int) = if (m >= 600) "${m / 60} hours" else if (m >= 60) "%.1f hours".format(m / 60f) else "$m minutes"

    private fun topSys(per: Map<Game, Int>): Pair<String, Int>? =
        per.entries.groupBy { sysName(it.key) }.mapValues { e -> e.value.sumOf { it.value } }.maxByOrNull { it.value }?.let { it.key to it.value }

    /** this quarter, last quarter, this year, last year (from your sessions), and all time (from every game's play time) */
    private fun recaps(): List<Recap> {
        val now = java.util.Calendar.getInstance()
        val y = now.get(java.util.Calendar.YEAR); val q = now.get(java.util.Calendar.MONTH) / 3
        fun start(year: Int, month: Int): Long { val c = java.util.Calendar.getInstance(); c.clear(); c.set(year, month, 1); return c.timeInMillis }
        val periods = listOf(
            Triple("Q${q + 1} $y", start(y, q * 3), Long.MAX_VALUE),
            if (q == 0) Triple("Q4 ${y - 1}", start(y - 1, 9), start(y, 0)) else Triple("Q$q $y", start(y, (q - 1) * 3), start(y, q * 3)),
            Triple("$y", start(y, 0), Long.MAX_VALUE),
            Triple("${y - 1}", start(y - 1, 0), start(y, 0)))
        val sess = all.map { g -> g to Sessions.list(g) }
        val out = ArrayList<Recap>()
        for ((label, from, to) in periods) {
            val per = HashMap<Game, Int>(); var n = 0; val days = HashSet<Long>(); var longG: Game? = null; var longM = 0; var ach = 0
            val where = HashMap<String, Place>()
            for ((g, list) in sess) for (ss in list) if (ss.start >= from && ss.start < to) {
                if (ss.place.isNotEmpty()) { val o = where[ss.place]; where[ss.place] = Place(ss.place, ss.lat, ss.lon, (o?.minutes ?: 0) + ss.minutes) }
                per[g] = (per[g] ?: 0) + ss.minutes; n++; days.add(ss.start / 86_400_000L)
                if (ss.minutes > longM) { longM = ss.minutes; longG = g }
                if (ss.ach > 0) ach += ss.ach
            }
            val mins = per.values.sum(); if (mins <= 0) continue
            val lg = longG
            out.add(Recap(label, mins, n, days.size, per.size, per.entries.sortedByDescending { it.value }.map { it.key to it.value }.take(5),
                topSys(per), if (lg != null) lg to longM else null, ach, false, where.values.sortedByDescending { it.minutes }))
        }
        val played = all.filter { it.minutes > 0 }
        if (played.isNotEmpty()) {
            val per = played.associateWith { it.minutes }
            val where = HashMap<String, Place>()
            for ((_, list) in sess) for (ss in list) if (ss.place.isNotEmpty()) {
                val o = where[ss.place]; where[ss.place] = Place(ss.place, ss.lat, ss.lon, (o?.minutes ?: 0) + ss.minutes)
            }
            out.add(Recap("All time", per.values.sum(), -1, -1, played.size, played.sortedByDescending { it.minutes }.take(5).map { it to it.minutes },
                topSys(per), null, -1, true, where.values.sortedByDescending { it.minutes }))
        }
        return out
    }

    private fun recapStory(r: Recap): Story {
        fun c(v: Long) = v.toInt()
        val sl = ArrayList<Slide>()
        sl.add(Slide(c(0xFF2A1466), c(0xFF7C5CFF), if (r.allTime) "ALL TIME" else "YOUR RECAP", r.label, "Your games, in numbers"))
        sl.add(Slide(c(0xFF0B3A5E), c(0xFF3AB7FF), "YOU PLAYED", hours(r.minutes),
            if (r.sessions >= 0) "across ${r.sessions} sessions on ${r.days} days" else "across ${r.games} games"))
        r.top.firstOrNull()?.let { (g, m) -> sl.add(Slide(c(0xFF5A1238), c(0xFFE0457B), "YOUR TOP GAME", g.name, "${hours(m)} played", game = g)) }
        if (r.top.size > 1) sl.add(Slide(c(0xFF114A2E), c(0xFF34C759), "YOUR TOP ${r.top.size}", "Most played", "",
            list = r.top.mapIndexed { i, (g, m) -> "${i + 1}.  ${g.name}  •  ${hours(m)}" }))
        r.topSys?.let { sl.add(Slide(c(0xFF6A3208), c(0xFFFF9F0A), "FAVOURITE CONSOLE", it.first, "${hours(it.second)} played")) }
        r.longest?.let { (g, m) -> sl.add(Slide(c(0xFF22267A), c(0xFF5E5CE6), "LONGEST SESSION", hours(m), "in ${g.name}", game = g)) }
        if (r.places.isNotEmpty()) {
            val top = r.places.first(); val total = r.places.sumOf { it.minutes }.coerceAtLeast(1)
            sl.add(Slide(c(0xFF0E4A4A), c(0xFF30C3B5), "WHERE YOU PLAY", top.name,
                if (r.places.size == 1) "Every session, right here" else "${top.minutes * 100 / total}% of your time \u2022 ${r.places.size} places",
                list = r.places.take(4).map { "${it.name}  \u2022  ${hours(it.minutes)}" }, places = r.places.take(12)))
        }
        if (r.ach > 0) sl.add(Slide(c(0xFF4D3D00), c(0xFFFFC93C), "ACHIEVEMENTS UNLOCKED", "${r.ach}", if (r.ach == 1) "achievement" else "achievements"))
        sl.add(Slide(c(0xFF2A1466), c(0xFF3AB7FF), "THAT'S A WRAP", if (r.allTime) "Keep playing" else "See you next time", "ArmPlay"))
        return Story(sl)
    }
    private fun storyStep(st: Story, d: Int) {
        val n = st.i + d
        if (n >= st.slides.size) { story = null; rumble(Fx.CLICK) }
        else if (n >= 0) { st.i = n; st.t0 = SystemClock.uptimeMillis(); rumble(Fx.TICK) }
        kick()
    }

    private fun trophyRows(t: Trophy) {
        val sm = Retro.summary()
        val key = "${sm?.at} ${all.size} $W $sq"
        if (key == t.key) return
        t.key = key
        val gw = if (sq) 96 * u else 84 * u; val gh = if (sq) 96 * u else 126 * u
        val rows = ArrayList<TRow>()
        val recs = recaps()
        rows.add(TRow("Recaps", max(1, recs.size), 236 * u, 118 * u, { c, i, x, y, on -> drawRecapCard(c, recs.getOrNull(i), x, y, 236 * u, 118 * u, on) },
            { i -> recs.getOrNull(i)?.let { story = recapStory(it); rumble(Fx.CLICK) } ?: toast("Your first recap appears once you’ve played a little") }))
        fun gameRow(title: String, list: List<Game>, line: (Game) -> String) {
            if (list.isEmpty()) return
            rows.add(TRow(title, list.size, gw, gh + 36 * u, { c, i, x, y, on ->
                val g = list[i]
                c.save(); c.translate(x, y); drawCard(c, g, gw, gh, 0f, on); c.restore()
                semi.textSize = 12.5f * u; semi.color = Color.WHITE; c.drawText(ellipsize(g.name, semi, gw), x, y + gh + 17 * u, semi)
                txt.textSize = 11.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText(ellipsize(line(g), txt, gw), x, y + gh + 32 * u, txt); txt.color = Color.WHITE
            }, { i -> openOptions(list[i]) }))
        }
        val most = all.filter { it.minutes > 0 }.sortedByDescending { it.minutes }.take(15)
        gameRow("Most played", most) { playTime(it.minutes).removeSuffix(" played") }
        gameRow("Recently played", all.filter { it.lastPlayed > 0 }.sortedByDescending { it.lastPlayed }.take(15)) { ago(it.lastPlayed) }
        // every screenshot ArmPlay took (games and apps), newest first
        val shots = Shots.listAll().take(40)
        if (shots.isNotEmpty()) rows.add(TRow("Screenshots", shots.size, 160 * u, 90 * u + 22 * u, { c, i, x, y, on ->
            val f = shots[i]; rf.set(x, y, x + 160 * u, y + 90 * u)
            val bm = shotThumb(f, (160 * u).toInt())
            if (bm != null) {
                val sc = max(160 * u / bm.width, 90 * u / bm.height)
                crop.setScale(sc, sc); crop.postTranslate(x + (160 * u - bm.width * sc) / 2, y + (90 * u - bm.height * sc) / 2)
                val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
                art.shader = sh; c.drawRoundRect(rf, 10 * u, 10 * u, art); art.shader = null
            } else { fill.color = 0x22FFFFFF; c.drawRoundRect(rf, 10 * u, 10 * u, fill) }
            if (on) { rf.set(x - 2.6f * u, y - 2.6f * u, x + 162.6f * u, y + 92.6f * u); accentRing(c, rf, 12.6f * u, 3 * u, false) }
            txt.textSize = 11.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText(ellipsize(f.parentFile?.name ?: "", txt, 160 * u), x, y + 90 * u + 16 * u, txt); txt.color = Color.WHITE
        }, { i -> openAllShots(i) }))
        if (sm != null) {
            val beaten = sm.games.filter { it.award.isNotEmpty() }.sortedByDescending { it.awardAt }.take(20)
            if (beaten.isNotEmpty()) rows.add(TRow("Recently beaten", beaten.size, 96 * u, 96 * u + 36 * u, { c, i, x, y, on ->
                val a = beaten[i]
                rf.set(x, y, x + 96 * u, y + 96 * u)
                val bm = Retro.image(a.icon, (96 * u).toInt())
                if (bm != null) { val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); crop.setScale(96 * u / bm.width, 96 * u / bm.height); crop.postTranslate(x, y); sh.setLocalMatrix(crop); art.shader = sh; c.drawRoundRect(rf, 10 * u, 10 * u, art); art.shader = null }
                else { fill.color = 0x22FFFFFF; c.drawRoundRect(rf, 10 * u, 10 * u, fill) }
                if (on) { rf.set(x - 2.6f * u, y - 2.6f * u, x + 98.6f * u, y + 98.6f * u); accentRing(c, rf, 12.6f * u, 3 * u, false) }
                semi.textSize = 12.5f * u; semi.color = Color.WHITE; c.drawText(ellipsize(a.title, semi, 96 * u), x, y + 96 * u + 17 * u, semi)
                val label = when { a.award.startsWith("mastered") -> "Mastered"; a.award.startsWith("completed") -> "Completed"; else -> "Beaten" }
                txt.textSize = 11.5f * u; txt.color = 0xFFFFC93C.toInt(); c.drawText(label, x, y + 96 * u + 32 * u, txt); txt.color = Color.WHITE
            }, { i -> val a = beaten[i]; toast("${a.title} • ${a.got} of ${a.total} achievements") }))
            val rec = sm.recent.take(30)
            if (rec.isNotEmpty()) rows.add(TRow("Recent achievements", rec.size, 236 * u, 64 * u, { c, i, x, y, on ->
                val a = rec[i]
                rf.set(x, y, x + 236 * u, y + 64 * u); fill.color = if (on) 0x2EFFFFFF else 0x17FFFFFF; c.drawRoundRect(rf, 12 * u, 12 * u, fill)
                if (on) accentRing(c, rf, 12 * u, 2.5f * u, false)
                val isz = 46 * u; val bm = Retro.image(a.badgePath, isz.toInt())
                rf.set(x + 9 * u, y + 9 * u, x + 9 * u + isz, y + 9 * u + isz)
                if (bm != null) c.drawBitmap(bm, null, rf, art) else { fill.color = 0x22FFFFFF; c.drawRoundRect(rf, 6 * u, 6 * u, fill) }
                val tx = x + 9 * u + isz + 10 * u; val tw = x + 236 * u - tx - 8 * u
                semi.textSize = 13 * u; semi.color = Color.WHITE; c.drawText(ellipsize(a.title, semi, tw), tx, y + 26 * u, semi)
                txt.textSize = 11.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText(ellipsize(a.game + " • " + ago(a.at).lowercase(), txt, tw), tx, y + 44 * u, txt); txt.color = Color.WHITE
            }, { i -> val a = rec[i]; toast("${a.title}: ${a.desc}") }))
        }
        t.rows = rows; t.row = t.row.coerceIn(0, max(0, rows.size - 1))
        // the numbers at the top
        val totalMin = all.sumOf { it.minutes }
        val played = all.count { it.minutes > 0 || it.lastPlayed > 0 }
        val sessions = all.sumOf { Sessions.list(it).size }
        val st = ArrayList<Pair<String, String>>()
        st.add("Played" to (if (totalMin >= 60) "${totalMin / 60} h" else "$totalMin m"))
        st.add("Games played" to "$played")
        st.add("Sessions" to "$sessions")
        if (sm != null) { st.add("Beaten" to "${sm.games.count { it.award.isNotEmpty() }}"); st.add("Points" to "${sm.points}") }
        t.stats = st
    }

    private fun drawRecapCard(c: Canvas, r: Recap?, x: Float, y: Float, w: Float, h: Float, on: Boolean) {
        rf.set(x, y, x + w, y + h)
        fill.shader = LinearGradient(x, y, x + w, y + h, if (r?.allTime == true) 0xFF5A1238.toInt() else 0xFF2A1466.toInt(),
            if (r?.allTime == true) 0xFFE0457B.toInt() else 0xFF3AB7FF.toInt(), Shader.TileMode.CLAMP)
        c.drawRoundRect(rf, 16 * u, 16 * u, fill); fill.shader = null
        if (on) { rf.set(x - 2.6f * u, y - 2.6f * u, x + w + 2.6f * u, y + h + 2.6f * u); accentRing(c, rf, 18.6f * u, 3 * u, false) }
        if (r == null) {
            semi.textSize = 15 * u; semi.color = Color.WHITE; c.drawText("Recaps", x + 16 * u, y + 32 * u, semi)
            txt.textSize = 12 * u; txt.color = 0xCCFFFFFF.toInt()
            c.drawText("Appear once you’ve played a little:", x + 16 * u, y + 56 * u, txt)
            c.drawText("every quarter and every year", x + 16 * u, y + 73 * u, txt); txt.color = Color.WHITE
            return
        }
        txt.textSize = 11.5f * u; txt.color = 0xCCFFFFFF.toInt(); txt.letterSpacing = 0.1f
        c.drawText(if (r.allTime) "ALL TIME" else "RECAP", x + 16 * u, y + 24 * u, txt); txt.letterSpacing = 0f
        heavy.textSize = 26 * u; heavy.textAlign = Paint.Align.LEFT; c.drawText(r.label, x + 16 * u, y + 54 * u, heavy)
        txt.textSize = 13 * u; txt.color = Color.WHITE
        c.drawText(ellipsize(hours(r.minutes) + " • " + (if (r.games == 1) "1 game" else "${r.games} games"), txt, w - 32 * u), x + 16 * u, y + 78 * u, txt)
        txt.textSize = 11.5f * u; txt.color = 0xB3FFFFFF.toInt()
        c.drawText(if (padMode) "A to watch" else "Tap to watch", x + 16 * u, y + h - 14 * u, txt); txt.color = Color.WHITE
    }

    // page geometry: header, the numbers, then the rows
    private fun trTop() = 128 * u
    private fun trRowY(t: Trophy, r: Int): Float { var y = 0f; for (k in 0 until r) y += 30 * u + t.rows[k].h + 16 * u; return y }
    private fun trMaxTop(t: Trophy) = max(0f, trRowY(t, t.rows.size) - (H - trTop() - hintH - 6 * u))

    private fun drawTrophyRoom(c: Canvas, t: Trophy) {
        trophyRows(t)
        c.drawColor(0xFF0B0D12.toInt())
        fill.shader = LinearGradient(0f, 0f, W, H, 0x407C5CFF, 0x103AB7FF, Shader.TileMode.CLAMP); c.drawRect(0f, 0f, W, H, fill); fill.shader = null
        drawTrophy(c, edge + 13 * u, 34 * u, 26 * u, 0xFFFFC93C.toInt())
        heavy.textSize = 22 * u; heavy.textAlign = Paint.Align.LEFT; c.drawText("Trophy Room", edge + 34 * u, 42 * u, heavy)
        if (Retro.ready() && Retro.summary() == null) { txt.textSize = 12.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText("Loading RetroAchievements…", edge + 34 * u + heavy.measureText("Trophy Room") + 14 * u, 41 * u, txt); txt.color = Color.WHITE }
        val xx = W - edge - 14 * u; val xy = 34 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        // the numbers
        val n = t.stats.size; val gap = 10 * u
        val sw = if (n > 0) (W - 2 * edge - gap * (n - 1)) / n else 0f
        for ((i, p) in t.stats.withIndex()) {
            val x = edge + i * (sw + gap); rf.set(x, 60 * u, x + sw, 116 * u)
            fill.color = 0x17FFFFFF; c.drawRoundRect(rf, 14 * u, 14 * u, fill)
            heavy.textSize = 22 * u; c.drawText(ellipsize(p.second, heavy, sw - 24 * u), x + 14 * u, 88 * u, heavy)
            txt.textSize = 12 * u; txt.color = 0x99FFFFFF.toInt(); c.drawText(ellipsize(p.first, txt, sw - 24 * u), x + 14 * u, 106 * u, txt); txt.color = Color.WHITE
        }
        // rows
        val view = H - trTop() - hintH - 6 * u
        if (t.follow && t.rows.isNotEmpty()) {
            val ry = trRowY(t, t.row); val rh = 30 * u + t.rows[t.row].h
            if (ry < t.topT) t.topT = ry
            if (ry + rh > t.topT + view) t.topT = ry + rh - view
        }
        t.topT = t.topT.coerceIn(0f, trMaxTop(t))
        if (!dragging) { t.top += (t.topT - t.top) * 0.3f; if (abs(t.top - t.topT) > 0.5f) postInvalidateOnAnimation() else t.top = t.topT }
        c.save(); c.clipRect(0f, trTop() - 4 * u, W, H - hintH)
        for ((r, row) in t.rows.withIndex()) {
            val y0 = trTop() + trRowY(t, r) - t.top
            if (y0 > H || y0 + 30 * u + row.h < trTop() - 4 * u) continue
            semi.textSize = 15 * u; semi.color = Color.WHITE; c.drawText(row.title, edge, y0 + 18 * u, semi)
            // keep the chosen one in view across
            val step = row.w + 12 * u; val viewW = W - 2 * edge
            if (r == t.row) { val sx = row.sel * step; if (sx < row.sxT) row.sxT = sx; if (sx + row.w > row.sxT + viewW) row.sxT = sx + row.w - viewW }
            row.sxT = row.sxT.coerceIn(0f, max(0f, row.n * step - 12 * u - viewW))
            if (!dragging) { row.sx += (row.sxT - row.sx) * 0.3f; if (abs(row.sx - row.sxT) > 0.5f) postInvalidateOnAnimation() else row.sx = row.sxT }
            for (i in 0 until row.n) {
                val x = edge + i * step - row.sx
                if (x > W || x + row.w < 0) continue
                row.draw(c, i, x, y0 + 30 * u, r == t.row && i == row.sel && (padMode || false))
            }
        }
        c.restore()
        if (padMode && gamePage == null && menus.isEmpty() && story == null) drawHints(c)
    }
    private fun trMove(t: Trophy, dx: Int, dy: Int) {
        if (t.rows.isEmpty()) return
        t.follow = true
        if (dy != 0) {
            val n = (t.row + dy).coerceIn(0, t.rows.size - 1)
            if (n != t.row) { val col = t.rows[t.row].sel; t.row = n; t.rows[n].sel = min(col, t.rows[n].n - 1) }
        } else if (dx != 0) { val row = t.rows[t.row]; row.sel = (row.sel + dx).coerceIn(0, row.n - 1) }
    }
    private fun trAt(t: Trophy, x: Float, y: Float): Pair<Int, Int>? {
        for ((r, row) in t.rows.withIndex()) {
            val y0 = trTop() + trRowY(t, r) - t.top + 30 * u
            if (y < y0 || y > y0 + row.h) continue
            val i = ((x - edge + row.sx) / (row.w + 12 * u)).toInt()
            if (i in 0 until row.n && x - edge + row.sx - i * (row.w + 12 * u) <= row.w) return r to i
        }
        return null
    }
    private fun trTap(t: Trophy, x: Float, y: Float) {
        if (x > W - edge - 44 * u && y < 60 * u) { trophy = null; buzz(); kick(); return }
        val (r, i) = trAt(t, x, y) ?: return
        t.row = r; t.rows[r].sel = i; t.follow = false; buzz(); t.rows[r].act(i); kick()
    }

    private fun drawStory(c: Canvas, st: Story) {
        val sl = st.slides[st.i]
        val k = ((SystemClock.uptimeMillis() - st.t0) / 380f).coerceIn(0f, 1f); if (k < 1f) postInvalidateOnAnimation()
        val e = 1f - (1f - k) * (1f - k)
        fill.shader = LinearGradient(0f, 0f, W, H, sl.c1, sl.c2, Shader.TileMode.CLAMP); c.drawRect(0f, 0f, W, H, fill); fill.shader = null
        // progress, like a story
        val n = st.slides.size; val gap = 5 * u; val segW = (W - 2 * edge - gap * (n - 1)) / n
        for (i in 0 until n) { rf.set(edge + i * (segW + gap), 14 * u, edge + i * (segW + gap) + segW, 17.5f * u); fill.color = if (i <= st.i) 0xE6FFFFFF.toInt() else 0x40FFFFFF; c.drawRoundRect(rf, 2 * u, 2 * u, fill) }
        val dy = (1f - e) * 26 * u; val a = (e * 255).toInt()
        val g = sl.game
        val tx = edge + 24 * u; val tw = (if (g != null || sl.places.size > 1) W * 0.56f else W - edge) - tx - 20 * u
        var y = H * 0.30f + dy
        txt.textSize = 14 * u; txt.color = Color.WHITE; txt.alpha = (a * 0.8f).toInt(); txt.letterSpacing = 0.14f
        c.drawText(sl.kicker, tx, y, txt); txt.letterSpacing = 0f; txt.alpha = 255
        heavy.textSize = if (heavy.apply { textSize = 56 * u }.measureText(sl.big) > tw * 1.9f) 38 * u else 56 * u
        heavy.textAlign = Paint.Align.LEFT; heavy.alpha = a
        y += heavy.textSize * 1.05f
        wrap(c, sl.big, tw, tx, y, heavy, 2)
        y += if (heavy.measureText(sl.big) > tw) heavy.textSize * 1.2f else 0f
        heavy.alpha = 255
        if (sl.sub.isNotEmpty()) { semi.textSize = 18 * u; semi.color = Color.WHITE; semi.alpha = (a * 0.85f).toInt(); c.drawText(ellipsize(sl.sub, semi, tw), tx, y + 34 * u, semi); semi.alpha = 255 }
        if (sl.list.isNotEmpty()) {
            semi.textSize = 17 * u; semi.color = Color.WHITE
            for ((i, l) in sl.list.withIndex()) {
                semi.alpha = ((a * (1f - i * 0.1f)).toInt()).coerceIn(0, 255)
                c.drawText(ellipsize(l, semi, W - tx - edge - 20 * u), tx, y + 40 * u + i * 27 * u, semi)
            }
            semi.alpha = 255
        }
        if (sl.places.size > 1) drawPlaceMap(c, sl.places, W * 0.60f, H * 0.18f, W - edge - 10 * u, H * 0.86f, e)
        if (g != null) {   // the game's cover, tilted a little
            val ch = H * 0.56f; val cw = if (sq) ch else ch * 2f / 3f
            c.save(); c.translate(W * 0.70f - cw / 2 + (1f - e) * 30 * u, H * 0.52f - ch / 2); c.rotate(-5f, cw / 2, ch / 2)
            drawCard(c, g, cw, ch, 0f, false); c.restore()
        }
        txt.textSize = 12 * u; txt.color = 0xB3FFFFFF.toInt(); txt.textAlign = Paint.Align.RIGHT
        c.drawText(if (padMode) "A next  •  LB back  •  B close" else "Tap to continue", W - edge, H - 16 * u, txt)
        txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
    }

    /** your places as glowing dots where they are relative to each other (bigger = more time), the top one named */
    private fun drawPlaceMap(c: Canvas, ps: List<Place>, l: Float, t: Float, r: Float, b: Float, e: Float) {
        val lat0 = ps.minOf { it.lat }; val lat1 = ps.maxOf { it.lat }; val lon0 = ps.minOf { it.lon }; val lon1 = ps.maxOf { it.lon }
        val span = max(max(lat1 - lat0, (lon1 - lon0) * 0.75), 0.02)          // keep the map's shape; at least ~2 km across
        val cx = (l + r) / 2; val cy = (t + b) / 2; val half = min(r - l, b - t) / 2 * 0.82f
        fill.color = 0x1AFFFFFF; c.drawCircle(cx, cy, half * 1.12f, fill)
        stroke.color = 0x26FFFFFF; stroke.strokeWidth = 1.2f * u
        c.drawCircle(cx, cy, half * 0.56f, stroke); c.drawCircle(cx, cy, half * 1.12f, stroke)
        val mx = ps.maxOf { it.minutes }.coerceAtLeast(1)
        val mLat = (lat0 + lat1) / 2; val mLon = (lon0 + lon1) / 2
        for ((i, p) in ps.withIndex().reversed()) {
            val x = cx + ((p.lon - mLon) * 0.75 / span * 2 * half).toFloat()
            val y = cy - ((p.lat - mLat) / span * 2 * half).toFloat()
            val rad = (5 + 13 * sqrt(p.minutes.toFloat() / mx)) * u * e
            fill.color = 0x40FFFFFF; c.drawCircle(x, y, rad * 1.8f, fill)
            fill.color = if (i == 0) Color.WHITE else 0xCCFFFFFF.toInt(); c.drawCircle(x, y, rad, fill)
            if (i == 0) { semi.textSize = 13 * u; semi.color = Color.WHITE; c.drawText(ellipsize(p.name, semi, 140 * u), x + rad + 8 * u, y + 4.5f * u, semi) }
        }
    }

    // ---------- screenshots of a game (Select + R1 while playing) ----------
    private class Gallery(val title: String, val files: List<java.io.File>, val all: Boolean = false) { var i = 0; var bm: Bitmap? = null; var shown = -1; var loading = -1 }
    /** every screenshot ArmPlay took, in one place (Trophy Room > Screenshots) */
    private fun openAllShots(at: Int) {
        val f = Shots.listAll(); if (f.isEmpty()) { toast("No screenshots yet. While playing, hold Select and press R1"); return }
        gallery = Gallery("Screenshots", f, all = true).also { it.i = at.coerceIn(0, f.size - 1) }; rumble(Fx.CLICK); kick()
    }
    private val shotThumbs = LruCache<String, Bitmap>(30); private val shotPending = HashSet<String>()
    private fun shotThumb(f: java.io.File, w: Int): Bitmap? {
        shotThumbs.get(f.path)?.let { return it }
        if (!shotPending.add(f.path)) return null
        thumbPool.execute {
            val bm = try {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
                var smp = 1; while (o.outWidth / (smp * 2) >= w) smp *= 2
                BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = smp })
            } catch (_: Throwable) { null }
            ui.post { shotPending.remove(f.path); if (bm != null) { shotThumbs.put(f.path, bm); kick() } }
        }
        return null
    }
    private var gallery: Gallery? = null
    private fun openGallery(g: Game) {
        val f = Shots.list(g.name)
        if (f.isEmpty()) { toast("No screenshots yet. While playing, hold Select and press R1"); return }
        gallery = Gallery(g.name, f); rumble(Fx.CLICK); kick()
    }
    private fun galStep(gl: Gallery, d: Int) { val n = (gl.i + d).coerceIn(0, gl.files.size - 1); if (n != gl.i) { gl.i = n; rumble(Fx.TICK) }; kick() }
    private fun drawGallery(c: Canvas, gl: Gallery) {
        c.drawColor(Color.BLACK)
        if (gl.shown != gl.i && gl.loading != gl.i) {
            val want = gl.i; gl.loading = want; val f = gl.files[want]; val maxS = max(W, H).toInt()
            thumbPool.execute {
                val bm = try {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o)
                    var smp = 1; while (max(o.outWidth, o.outHeight) / (smp * 2) >= maxS) smp *= 2
                    BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = smp })
                } catch (_: Throwable) { null }
                ui.post { if (gallery === gl) { gl.bm = bm; gl.shown = want; gl.loading = -1; kick() } }
            }
        }
        val bm = gl.bm
        if (bm != null) {
            val s = min(W / bm.width, H / bm.height)
            rf.set((W - bm.width * s) / 2, (H - bm.height * s) / 2, (W + bm.width * s) / 2, (H + bm.height * s) / 2)
            c.drawBitmap(bm, null, rf, art)
        }
        fill.shader = LinearGradient(0f, 0f, 0f, 70 * u, 0xB3000000.toInt(), 0x00000000, Shader.TileMode.CLAMP); c.drawRect(0f, 0f, W, 70 * u, fill); fill.shader = null
        val f = gl.files[gl.i]
        semi.textSize = 16 * u; semi.color = Color.WHITE
        c.drawText(ellipsize(if (gl.all) (f.parentFile?.name ?: gl.title) else gl.title, semi, W / 2), edge, 34 * u, semi)
        txt.textSize = 12.5f * u; txt.color = 0xB3FFFFFF.toInt()
        c.drawText("${gl.i + 1} of ${gl.files.size}  •  " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(f.lastModified())), edge, 52 * u, txt)
        txt.color = Color.WHITE
        val xx = W - edge - 14 * u; val xy = 34 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        if (gl.i > 0) chevron(c, edge + 14 * u, H / 2, true)
        if (gl.i < gl.files.size - 1) chevron(c, W - edge - 4 * u, H / 2, false)
    }

    // ---------- RetroAchievements list ----------
    private fun openAch(g: Game) { menus.clear(); achView = AchView(g); Retro.progress(g, 30_000); rumble(Fx.CLICK); kick() }
    private fun achCount(v: AchView) = Retro.progress(v.g)?.list?.size ?: 0
    private fun achRowH() = 60 * u
    private fun achTop() = 84 * u
    private fun achMaxTop(v: AchView) = max(0f, achCount(v) * achRowH() - (H - achTop() - 12 * u))
    private fun drawAch(c: Canvas, v: AchView) {
        fill.color = 0xF70B0D12.toInt(); c.drawRect(0f, 0f, W, H, fill)
        val p = Retro.progress(v.g)
        heavy.textSize = 22 * u; heavy.textAlign = Paint.Align.LEFT
        c.drawText(ellipsize(p?.title ?: v.g.name, heavy, W - 2 * edge - 260 * u), edge, 40 * u, heavy)
        val xx = W - edge - 14 * u; val xy = 34 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        if (p == null) {
            txt.textSize = 15 * u; txt.textAlign = Paint.Align.CENTER; txt.color = 0xB3FFFFFF.toInt()
            c.drawText(if (Retro.noMatch(v.g)) "RetroAchievements doesn\u2019t have this game (or this version of it)" else "Loading achievements\u2026", W / 2, H / 2, txt)
            txt.color = Color.WHITE; txt.textAlign = Paint.Align.LEFT
            return
        }
        txt.textSize = 13.5f * u; txt.color = 0xB3FFFFFF.toInt()
        c.drawText("${p.got} of ${p.total} unlocked  \u2022  ${p.gotPoints} of ${p.points} points", edge, 62 * u, txt)
        txt.color = Color.WHITE
        // progress bar, top right
        val bw = 200 * u; val bx = W - edge - 40 * u - bw; val byy = 52 * u
        fill.color = 0x26FFFFFF; rf.set(bx, byy, bx + bw, byy + 6 * u); c.drawRoundRect(rf, 3 * u, 3 * u, fill)
        if (p.total > 0 && p.got > 0) {
            rf.set(bx, byy, bx + max(6 * u, bw * p.got / p.total), byy + 6 * u)
            fill.shader = LinearGradient(bx, 0f, bx + bw, 0f, ACC1, ACC2, Shader.TileMode.CLAMP); c.drawRoundRect(rf, 3 * u, 3 * u, fill); fill.shader = null
        }
        // the list
        val top = achTop(); val view = H - top - 12 * u; val rh = achRowH()
        if (v.follow) { val sy = v.sel * rh; if (sy < v.topTarget) v.topTarget = sy; if (sy + rh > v.topTarget + view) v.topTarget = sy + rh - view }
        v.topTarget = v.topTarget.coerceIn(0f, achMaxTop(v))
        if (!dragging) { v.top += (v.topTarget - v.top) * 0.35f; if (abs(v.top - v.topTarget) > 0.5f) postInvalidateOnAnimation() else v.top = v.topTarget }
        c.save(); c.clipRect(0f, top - 4 * u, W, H)
        val isz = (42 * u).toInt()
        for ((i, a) in p.list.withIndex()) {
            val y = top + i * rh - v.top
            if (y > H || y + rh < top - 4 * u) continue
            val on = i == v.sel && padMode
            rf.set(edge, y + 3 * u, W - edge, y + rh - 3 * u)
            fill.color = if (on) 0x2EFFFFFF else 0x14FFFFFF; c.drawRoundRect(rf, 12 * u, 12 * u, fill)
            if (on) accentRing(c, rf, 12 * u, 2.5f * u, false)
            val ix = edge + 9 * u; val iy = y + (rh - isz) / 2
            val bm = Retro.badge(a, isz)
            if (bm != null) { art.alpha = if (a.unlocked) 255 else 200; rf.set(ix, iy, ix + isz, iy + isz); c.drawBitmap(bm, null, rf, art); art.alpha = 255 }
            else { fill.color = 0x22FFFFFF; rf.set(ix, iy, ix + isz, iy + isz); c.drawRoundRect(rf, 6 * u, 6 * u, fill) }
            val tx = ix + isz + 12 * u; val right = W - edge - 12 * u; val tw = right - tx - 120 * u
            semi.textSize = 15 * u; semi.color = if (a.unlocked) Color.WHITE else 0xB3FFFFFF.toInt()
            c.drawText(ellipsize(a.title, semi, tw), tx, y + rh / 2 - 3 * u, semi); semi.color = Color.WHITE
            txt.textSize = 12.5f * u; txt.color = if (a.unlocked) 0xB3FFFFFF.toInt() else 0x80FFFFFF.toInt()
            c.drawText(ellipsize(a.desc, txt, tw), tx, y + rh / 2 + 14 * u, txt)
            txt.textAlign = Paint.Align.RIGHT
            txt.textSize = 13 * u; txt.color = if (a.unlocked) 0xFFC9BEFF.toInt() else 0x80FFFFFF.toInt()
            c.drawText("${a.points} pts", right, y + rh / 2 - 3 * u, txt)
            txt.textSize = 12 * u; txt.color = if (a.unlocked) 0xB3FFFFFF.toInt() else 0x66FFFFFF
            c.drawText(if (a.unlocked) (Retro.shownDate(a).ifEmpty { "Unlocked" } + if (a.hardcore) " \u2022 Hardcore" else "") else "Locked", right, y + rh / 2 + 14 * u, txt)
            txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
        }
        c.restore()
    }

    private fun openEmulators() {
        val present = all.map { it.system }.toSet()
        val items = (Systems.LIST + Systems.STEAM).sortedByDescending { it.id in present }.map { s ->
            val installed = s.emulators.filter { it.installedPackage(context) != null }
            fun current(): Emu? = Prefs.p.getString("sysEmu:${s.id}", null)?.let { id -> installed.firstOrNull { it.id == id } } ?: installed.firstOrNull()
            fun cycle(d: Int) {
                if (installed.size < 2) return
                val i = installed.indexOf(current()).coerceAtLeast(0)
                val n = installed[(i + d + installed.size) % installed.size]
                Prefs.p.edit().putString("sysEmu:${s.id}", n.id).apply(); kick()
            }
            val note = when {
                installed.isEmpty() -> "Not installed: get ${s.emulators.firstOrNull()?.name ?: "an emulator"}"
                installed.size > 1 -> "You have ${installed.joinToString(", ") { it.name }}: change it here"
                !installed[0].perGame -> "${installed[0].name} opens to its own list (can\u2019t pick a game)"
                else -> "Opens each game in ${installed[0].name}"
            }
            if (installed.size > 1) Item(s.name, { current()?.name }, sub = note, left = { cycle(-1) }, right = { cycle(1) }, pick = { cycle(1) })
            else Item(s.name, { current()?.name ?: "\u2014" }, sub = note)
        }
        push(Menu("Emulators", items))
    }

    private fun openOptions(g: Game) {
        val play = ArrayList<Item>()
        val playingNow = g.id == Prefs.playing
        play.add(Item(if (playingNow) "Resume" else "Play", sub = detail(g), pick = { gamePage = null; playOrAsk(g) }))
        if (playingNow) play.add(Item("Close game", sub = "It\u2019s open behind ArmPlay", pick = { gamePage = null; act.closeGame(g) }))
        if (Retro.supports(g)) {
            if (Retro.ready()) play.add(Item("Achievements", {
                    val pr = Retro.progress(g)
                    when { pr != null -> "${pr.got} of ${pr.total} unlocked"; Retro.noMatch(g) -> "Not on RetroAchievements"; else -> "Loading\u2026" }
                }, pick = {
                    if (Retro.noMatch(g)) toast("RetroAchievements doesn\u2019t have this game (or this version of it)") else openAch(g)
                }))
            else play.add(Item("Achievements", { "Set up" }, sub = "Sign in to RetroAchievements", pick = {
                gamePage = null; menus.clear(); openSettings(); setPage?.let { sp -> sp.cat = sp.cats.indexOfFirst { it.first == "Achievements" }.coerceAtLeast(0); sp.col = 1; sp.sel = 0 }
            }))
        }
        val sys = Systems.byId(g.system)
        if (sys != null && sys.emulators.isNotEmpty()) {
            val choices = sys.emulators.filter { it.installedPackage(context) != null }
            if (choices.size > 1) {
                fun cycle(d: Int) {
                    val cur = Launch.emulatorFor(context, g); val i = choices.indexOf(cur).coerceAtLeast(0)
                    val n = choices[(i + d + choices.size) % choices.size]
                    Prefs.setEmuOverride(g.id, n.id); kick()
                }
                play.add(Item("Open with", { Launch.emulatorFor(context, g)?.name }, left = { cycle(-1) }, right = { cycle(1) }, pick = { cycle(1) }))
            } else play.add(Item("Opens with", { choices.firstOrNull()?.name ?: "Not installed" }))
        }
        play.add(Item("Favorite", { if (g.favorite) "Yes" else "No" }, left = { fav(g) }, right = { fav(g) }, pick = { fav(g) }))
        val shots = Shots.list(g.name).size
        play.add(Item("Screenshots", { if (shots == 0) "None yet" else "$shots" }, sub = if (shots == 0) "Select + R1 while playing" else null, pick = { openGallery(g) }))

        val pics = ArrayList<Item>()
        pics.add(Item("Choose cover", sub = "Every picture found for it", pick = { act.openPicker(g, 0) }))
        pics.add(Item("Choose background", sub = "The wide picture behind it", pick = { act.openPicker(g, 1) }))
        pics.add(Item("Adjust cover", sub = "Move and zoom it", pick = { act.adjustArt(g, 0) }))
        pics.add(Item("Adjust background", sub = "Move and zoom it", pick = { act.adjustArt(g, 1) }))
        pics.add(Item("Cover from your photos", sub = "Any picture, then fit it", pick = { act.pickImage(g, 0) }))
        pics.add(Item("Background from photos", sub = "Any picture, then fit it", pick = { act.pickImage(g, 1) }))
        pics.add(Item("Wrong picture?", sub = "Find the right game by name", pick = {
            act.askText("Find the right game", "Game name", g.name) { t -> if (t.isNotBlank()) { toast("Searching\u2026"); act.findArt(g, t.trim()) } }
        }))
        pics.add(Item("Get box art again", sub = "Downloads it fresh", pick = { Art.refetch(g); toast("Getting box art\u2026"); kick() }))

        val manage = ArrayList<Item>()
        manage.add(Item("Rename", { g.name }, pick = {
            act.askText("Rename", "Name", g.name) { t ->
                val n = t.trim(); if (n.isEmpty()) return@askText
                g.name = n; Prefs.p.edit().putString("name:${g.id}", n).apply()
                rebuild(); kick()
            }
        }))
        manage.add(Item("Hide from ArmPlay", { if (g.hidden) "Hidden" else "Shown" }, left = { hide(g) }, right = { hide(g) }, pick = { hide(g) }))
        if (g.minutes > 0 || g.lastPlayed > 0) manage.add(Item("Reset play time", sub = "Play time and last played", pick = { g.minutes = 0; g.lastPlayed = 0; Prefs.saveStats(g); rebuild(); kick() }))
        manage.add(Item("Remove from ArmPlay", sub = "Your files and apps aren\u2019t touched", pick = { removeGame(g) }))

        val info = ArrayList<Item>()
        g.path?.let { p -> info.add(Item("File", sub = p.substringAfterLast('/'))) }
        g.titleId?.let { info.add(Item("Title ID", { it })) }
        if (g.pkg != null) info.add(Item("App info", sub = g.pkg, pick = {
            try { act.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${g.pkg}"))) } catch (_: Exception) {}
        }))

        // the last sessions: how long, peak temperature, battery used, achievements, and on which device
        val sess = Sessions.list(g).take(10).map { ss ->
            val bits = ArrayList<String>()
            if (ss.fps > 0) bits.add("Avg %.1f FPS".format(ss.fps))
            if (ss.peakTemp > 0) bits.add("Peak %.0f\u00B0C".format(ss.peakTemp))
            if (ss.battery >= 0) bits.add("${ss.battery}% battery used")
            if (ss.ach >= 0) bits.add(if (ss.ach == 1) "1 achievement" else "${ss.ach} achievements")
            if (ss.device.isNotEmpty()) bits.add(ss.device)
            Item(sessionWhen(ss.start) + " \u2022 " + playTime(ss.minutes).removeSuffix(" played"), sub = bits.joinToString(" \u2022 ").ifEmpty { null })
        }
        val secs = ArrayList<GPSec>()
        secs.add(GPSec("Play", play)); secs.add(GPSec("Pictures", pics)); secs.add(GPSec("Manage", manage))
        if (sess.isNotEmpty()) secs.add(GPSec("Recent sessions", sess, wide = true))
        if (info.isNotEmpty()) secs.add(GPSec("Info", info))
        menus.clear(); gamePage = GamePage(g, secs); rumble(Fx.CLICK); kick()
    }

    // ---------- game page geometry ----------
    private fun gpLeftW() = 196 * u
    private fun gpX0() = edge + gpLeftW() + 24 * u
    private fun gpCols() = max(1, ((W - edge - gpX0() + 10 * u) / (160 * u + 10 * u)).toInt())
    private fun gpTileW() = (W - edge - gpX0() - (gpCols() - 1) * 10 * u) / gpCols()
    private fun gpTileH() = 54 * u
    private fun gpTop() = 58 * u
    private fun gpView() = H - gpTop() - 10 * u - hintH
    private fun gpHeadH() = 28 * u
    private fun gpLayout(p: GamePage) {
        val key = "$W $H $padMode"
        if (key == p.layoutKey) return
        p.layoutKey = key
        val n = p.items.size; val cols = gpCols(); val tw = gpTileW(); val th = gpTileH()
        p.xs = FloatArray(n); p.ys = FloatArray(n); p.ws = FloatArray(n); p.rowOf = IntArray(n); p.colOf = IntArray(n); p.heads.clear()
        var y = 0f; var row = 0; var i = 0
        val fullW = W - edge - gpX0()
        for (sec in p.secs) {
            p.heads.add(sec.title to y); y += gpHeadH()
            val sc = if (sec.wide) 1 else cols
            for (k in sec.items.indices) {
                val col = k % sc
                if (k > 0 && col == 0) { y += th + 10 * u; row++ }
                p.xs[i] = gpX0() + col * (tw + 10 * u); p.ys[i] = y; p.ws[i] = if (sec.wide) fullW else tw
                p.rowOf[i] = row; p.colOf[i] = col; i++
            }
            y += th + 18 * u; row++
        }
        p.totalH = y
    }
    private fun gpMaxTop(p: GamePage) = max(0f, p.totalH - gpView())

    private fun drawGamePage(c: Canvas, p: GamePage) {
        val g = p.g
        gpLayout(p)
        // the game's own colours, darkened
        c.drawColor(0xFF0B0D12.toInt()); drawBlur(c, g, 1f)
        fill.color = 0xE00B0D12.toInt(); c.drawRect(0f, 0f, W, H, fill)
        // left: cover, name, stats
        val lx = edge; val ly = 24 * u
        val ch = if (sq) min(140 * u, gpLeftW() * 0.72f) else 150 * u; val cw = if (sq) ch else ch * 2f / 3f
        c.save(); c.translate(lx, ly); drawCard(c, g, cw, ch, 0f, false); c.restore()
        heavy.textSize = 19 * u; heavy.textAlign = Paint.Align.LEFT
        var ty = ly + ch + 27 * u
        wrap(c, g.name, gpLeftW(), lx, ty, heavy, 2)
        ty += if (heavy.measureText(g.name) > gpLeftW()) heavy.textSize * 1.2f * 2 else heavy.textSize * 1.2f
        val lines = ArrayList<String>()
        lines.add(sysName(g) + (if (g.system != "android") Launch.emulatorFor(context, g)?.let { " \u2022 ${it.name}" } ?: "" else ""))
        lines.add(if (g.minutes > 0) playTime(g.minutes) else "Not played yet")
        if (g.lastPlayed > 0) lines.add("Last played " + ago(g.lastPlayed).replaceFirstChar { it.lowercase() })
        if (Retro.supports(g) && Retro.ready()) Retro.progress(g)?.let { pr -> lines.add("${pr.got} of ${pr.total} achievements") }
        txt.textSize = 13 * u
        for ((k, l) in lines.withIndex()) {
            txt.color = if (k == 0) 0xFFC9BEFF.toInt() else 0xB3FFFFFF.toInt()
            c.drawText(ellipsize(l, txt, gpLeftW()), lx, ty + 2 * u + k * 19 * u, txt)
        }
        txt.color = Color.WHITE
        // close X
        val xx = W - edge - 14 * u; val xy = 34 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        bold.textSize = 20 * u; bold.textAlign = Paint.Align.LEFT
        c.drawText("Options", gpX0(), 40 * u, bold)
        // right: sections of tiles
        val th = gpTileH(); val view = gpView()
        if (p.follow && p.items.isNotEmpty()) {
            val sy = p.ys[p.sel]
            val head = if (p.colOf[p.sel] == 0 && p.heads.any { abs(it.second + gpHeadH() - sy) < 1f }) gpHeadH() else 0f   // show the section's name with its first row
            if (sy - head < p.topTarget) p.topTarget = sy - head
            if (sy + th > p.topTarget + view) p.topTarget = sy + th - view
        }
        p.topTarget = p.topTarget.coerceIn(0f, gpMaxTop(p))
        if (!dragging) { p.top += (p.topTarget - p.top) * 0.35f; if (abs(p.top - p.topTarget) > 0.5f) postInvalidateOnAnimation() else p.top = p.topTarget }
        val top = gpTop()
        c.save(); c.clipRect(gpX0() - 6 * u, top - 4 * u, W, H - hintH)
        semi.textSize = 12.5f * u; semi.color = 0x99FFFFFF.toInt(); semi.textAlign = Paint.Align.LEFT
        for ((t, hy) in p.heads) c.drawText(t.uppercase(), gpX0() + 2 * u, top + hy - p.top + 18 * u, semi)
        semi.color = Color.WHITE
        for ((i, it) in p.items.withIndex()) {
            val x = p.xs[i]; val y = top + p.ys[i] - p.top; val tw = p.ws[i]
            if (y > H || y + th < top - 4 * u) continue
            val on = i == p.sel
            val primary = i == 0
            rf.set(x, y, x + tw, y + th)
            fill.color = if (primary) Color.WHITE else if (on) 0x2EFFFFFF else 0x17FFFFFF; c.drawRoundRect(rf, 14 * u, 14 * u, fill)
            if (on && padMode && menus.isEmpty() && picker == null) { rf.set(x - 2.5f * u, y - 2.5f * u, x + tw + 2.5f * u, y + th + 2.5f * u); accentRing(c, rf, 16.5f * u, 2.6f * u, false) }
            val v = it.value?.invoke()
            val active = it.pick != null || it.right != null
            var lx2 = x + 13 * u
            if (primary) {   // a play triangle on the Play tile
                fill.color = 0xFF101218.toInt(); path.reset()
                path.moveTo(x + 14 * u, y + th / 2 - 8 * u); path.lineTo(x + 14 * u, y + th / 2 + 8 * u); path.lineTo(x + 27 * u, y + th / 2); path.close(); c.drawPath(path, fill)
                lx2 = x + 36 * u
            }
            txt.textSize = 14 * u; txt.color = if (primary) 0xFF101218.toInt() else if (active) Color.WHITE else 0xB3FFFFFF.toInt()
            c.drawText(ellipsize(it.label, txt, x + tw - lx2 - (if (it.left != null) 34 else 12) * u), lx2, y + 23 * u, txt)
            val line2 = v ?: it.sub
            if (line2 != null) {
                txt.textSize = 12.5f * u
                txt.color = if (primary) 0xB3101218.toInt() else if (v != null) 0xFFC9BEFF.toInt() else 0x8CFFFFFF.toInt()
                c.drawText(ellipsize(line2, txt, x + tw - lx2 - 12 * u), lx2, y + 41 * u, txt)
            }
            if (it.left != null) {
                txt.textSize = 13 * u; txt.color = 0x8CFFFFFF.toInt(); txt.textAlign = Paint.Align.RIGHT
                c.drawText("\u2039 \u203A", x + tw - 12 * u, y + 24 * u, txt); txt.textAlign = Paint.Align.LEFT
            }
            txt.color = Color.WHITE
        }
        c.restore()
        if (padMode && menus.isEmpty() && picker == null && achView == null && cropper == null) drawHints(c)
    }

    private fun gpMove(p: GamePage, dx: Int, dy: Int) {
        if (p.items.isEmpty()) return
        gpLayout(p); p.follow = true
        val i = p.sel
        if (dx != 0) {
            val j = i + dx
            if (j in p.items.indices && p.rowOf[j] == p.rowOf[i]) p.sel = j
        } else if (dy != 0) {
            val want = p.rowOf[i] + dy
            val inRow = p.items.indices.filter { p.rowOf[it] == want }
            if (inRow.isNotEmpty()) p.sel = inRow.firstOrNull { p.colOf[it] == p.colOf[i] } ?: inRow.last()
        }
    }
    private fun gpActivate(p: GamePage) {
        val it = p.items.getOrNull(p.sel) ?: return
        val f = it.pick ?: it.right ?: return
        rumble(Fx.CLICK); f(); kick()
    }
    private fun gpTap(p: GamePage, x: Float, y: Float) {
        if (x > W - edge - 44 * u && y < 60 * u) { gamePage = null; buzz(); kick(); return }
        if (x < gpX0() - 6 * u) {   // the cover: play
            if (y < 24 * u + 160 * u) { gamePage = null; buzz(); playOrAsk(p.g) }
            return
        }
        gpLayout(p)
        val cy = y - gpTop() + p.top
        val th = gpTileH()
        val i = p.items.indices.firstOrNull { x >= p.xs[it] && x <= p.xs[it] + p.ws[it] && cy >= p.ys[it] && cy <= p.ys[it] + th } ?: return
        p.sel = i; p.follow = false; gpActivate(p)
    }

    /** like a Switch: one game at a time. Starting another while one is open asks first, then closes the open one */
    private fun playOrAsk(g: Game) {
        val cur = Prefs.playing
        val open = if (cur.isNotEmpty() && cur != g.id) all.firstOrNull { it.id == cur } else null
        if (open == null) { act.play(g); return }
        push(Menu("Close ${open.name}?", listOf(
            Item("Close it and play ${g.name}", sub = if (Adb.ready()) "Only one game runs at a time, so it doesn\u2019t use memory in the background"
                else "Without the wireless-debugging helper ArmPlay can\u2019t close it for you: it opens its App info (Force stop)",
                pick = { menus.clear(); act.switchTo(open, g) }),
            Item("Go back to ${open.name}", pick = { menus.clear(); act.play(open) }),
            Item("Cancel", pick = { menus.removeAt(menus.size - 1); kick() }),
        )))
    }

    private fun checkFps() {
        val pkg = Prefs.p.getString("playingPkg", "") ?: ""
        if (!Adb.ready()) { toast("Needs the wireless-debugging helper connected"); return }
        if (pkg.isEmpty()) { toast("Start a game, come back with the Home button, then check"); return }
        toast("Checking\u2026")
        thumbPool.execute {
            val lines = try { Perf.diagnose(pkg) } catch (e: Exception) { listOf("Error: $e") }
            ui.post { push(Menu("Check FPS", lines.map { Item(it) })) }
        }
    }

    private fun removeGame(g: Game) {
        menus.clear(); gamePage = null
        if (g.id.startsWith("steam:")) Prefs.removeEntry(g.id)          // added by hand: just forget it
        else { Prefs.removeEntry(g.id); Prefs.setRemoved(g.id, g.name) } // found by the scan: remember not to show it
        all = all.filter { it.id != g.id }; rebuild(); rumble(Fx.CLICK)
        toast("Removed ${g.name} \u2022 undo in Settings > Removed games")
    }

    private fun openRemoved() {
        val r = Prefs.removed().entries.sortedBy { it.value.lowercase() }
        if (r.isEmpty()) { toast("Nothing removed"); return }
        push(Menu("Removed games", r.map { e ->
            Item(e.value, { "Put back" }, pick = { Prefs.setRemoved(e.key, null); menus.removeAt(menus.size - 1); act.rescan(); toast("${e.value} is back") })
        }))
    }

    private fun fav(g: Game) { g.favorite = !g.favorite; Prefs.saveStats(g); rebuild(); kick() }
    private fun hide(g: Game) { g.hidden = !g.hidden; Prefs.saveStats(g); rebuild(); kick() }

    /** big list picker (Steam search results, apps) */
    fun showList(title: String, rows: List<Pair<String, String>>, picked: (Int) -> Unit) {
        push(Menu(title, rows.mapIndexed { k, r -> Item(r.first, sub = r.second, pick = { menus.removeAt(menus.size - 1); picked(k) }) }))
    }

    // ------------------------------------------------------------ controller input
    private fun isPad(e: InputEvent): Boolean {
        val s = e.source
        return (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                (s and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
    }

    private var lastPadId = -1

    fun onPadKey(e: KeyEvent): Boolean {
        val k = e.keyCode
        val handled = k in intArrayOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_MODE)
        if (!handled) return false
        if (e.action != KeyEvent.ACTION_DOWN) return true
        if (launchOn) return true
        if (isPad(e)) { lastPadId = e.deviceId; if (!padMode) { padMode = true; onSizeChangedLite() } }
        when (k) {
            KeyEvent.KEYCODE_DPAD_UP -> move(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> move(0, 1)
            KeyEvent.KEYCODE_DPAD_LEFT -> move(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> move(1, 0)
            else -> if (e.repeatCount == 0) button(k)
        }
        return true
    }

    private fun button(k: Int) {
        cropper?.let { cr ->
            when (k) {
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> { rumble(Fx.CLICK); cropSave(cr) }
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> { cropper = null; rumble(Fx.TICK) }
                KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_X -> { cr.fit = !cr.fit; cropReset(cr); rumble(Fx.CLICK) }
                KeyEvent.KEYCODE_BUTTON_L1 -> { cropZoom(cr, 1f / 1.12f, cropFrame.centerX(), cropFrame.centerY()); rumble(Fx.TICK) }
                KeyEvent.KEYCODE_BUTTON_R1 -> { cropZoom(cr, 1.12f, cropFrame.centerX(), cropFrame.centerY()); rumble(Fx.TICK) }
                KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
            }
            kick(); return
        }
        story?.let { st ->
            when (k) {
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_R1 -> storyStep(st, 1)
                KeyEvent.KEYCODE_BUTTON_L1 -> storyStep(st, -1)
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> { story = null; rumble(Fx.TICK) }
                KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
            }
            kick(); return
        }
        gallery?.let { gl ->
            when (k) {
                KeyEvent.KEYCODE_BUTTON_L1 -> galStep(gl, -1)
                KeyEvent.KEYCODE_BUTTON_R1 -> galStep(gl, 1)
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> { gallery = null; rumble(Fx.TICK) }
                KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
            }
            kick(); return
        }
        if (achView != null) {
            when (k) {
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> if (back()) rumble(Fx.TICK)
                KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
            }
            kick(); return
        }
        if (gamePage != null && menus.isEmpty() && picker == null) {
            when (k) {
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> gpActivate(gamePage!!)
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> if (back()) rumble(Fx.TICK)
                KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> { gamePage = null; kick() }
                KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
            }
            kick(); return
        }
        if (trophy != null && menus.isEmpty() && picker == null) {
            val t = trophy!!
            when (k) {
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> t.rows.getOrNull(t.row)?.let { r -> rumble(Fx.CLICK); r.act(r.sel) }
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> if (back()) rumble(Fx.TICK)
                KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> trophy = null
                KeyEvent.KEYCODE_BUTTON_L1 -> trMove(t, 0, -1)
                KeyEvent.KEYCODE_BUTTON_R1 -> trMove(t, 0, 1)
                KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
            }
            kick(); return
        }
        if (setPage != null && menus.isEmpty() && picker == null) {
            when (k) {
                KeyEvent.KEYCODE_BUTTON_L1 -> { val p = setPage!!; spMove(p.apply { col = 0 }, 0, -1); rumble(Fx.TICK); kick(); return }
                KeyEvent.KEYCODE_BUTTON_R1 -> { val p = setPage!!; spMove(p.apply { col = 0 }, 0, 1); rumble(Fx.TICK); kick(); return }
                KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> { closeSettings(); return }
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_SELECT -> return
            }
        }
        if (picker != null && k == KeyEvent.KEYCODE_BUTTON_X) { rumble(Fx.CLICK); pickerAdjust(); return }   // X: move / zoom it first
        if (picker != null && k != KeyEvent.KEYCODE_BUTTON_A && k != KeyEvent.KEYCODE_BUTTON_B && k != KeyEvent.KEYCODE_ENTER &&
            k != KeyEvent.KEYCODE_DPAD_CENTER && k != KeyEvent.KEYCODE_ESCAPE && k != KeyEvent.KEYCODE_BUTTON_MODE) return
        when (k) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (picker != null) { rumble(Fx.CLICK); pickerChoose() }
                else if (menus.isNotEmpty()) { val m = menus.last(); m.items.getOrNull(m.sel)?.let { val f = it.pick ?: it.right; if (f != null) { rumble(Fx.CLICK); f() } }; kick() }
                else if (setPage != null) spActivate(setPage!!)
                else { if (zone == 0 || (tab == 0 && (homeSel >= home.size || homeBtn == 1)) || setup || (scanned && all.isEmpty())) rumble(Fx.CLICK); activate() }
            }
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> if (back()) rumble(Fx.TICK)
            KeyEvent.KEYCODE_BUTTON_X -> if (menus.isEmpty() && zone == 1) current()?.let { openOptions(it) }
            KeyEvent.KEYCODE_BUTTON_Y -> if (menus.isEmpty() && tab == 1) openFilter()
                else if (menus.isEmpty() && tab == 0 && zone == 1) home.getOrNull(homeSel)?.let { if (it.id == Prefs.playing) { rumble(Fx.CLICK); act.closeGame(it) } }
            KeyEvent.KEYCODE_BUTTON_SELECT -> if (menus.isEmpty() && tab == 1) cycleSort()
            KeyEvent.KEYCODE_BUTTON_L1 -> if (menus.isEmpty()) switchTab(-1)
            KeyEvent.KEYCODE_BUTTON_R1 -> if (menus.isEmpty()) switchTab(1)
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> if (menus.isEmpty()) openSettings() else { menus.clear(); kick() }
            KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
        }
    }

    // left stick + hat: move once, then repeat while held
    private var stickX = 0; private var stickY = 0
    private val stickRepeat = object : Runnable {
        override fun run() { if (stickX != 0 || stickY != 0) { move(stickX, stickY); ui.postDelayed(this, 120) } }
    }

    fun onPadMotion(e: MotionEvent): Boolean {
        if ((e.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK || e.action != MotionEvent.ACTION_MOVE) return false
        lastPadId = e.deviceId
        if (!padMode) { padMode = true; onSizeChangedLite() }
        wheel(e)
        val x = e.getAxisValue(MotionEvent.AXIS_X); val y = e.getAxisValue(MotionEvent.AXIS_Y)
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X); val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
        cropper?.let { k ->
            fun dz(v: Float) = if (abs(v) < 0.18f) 0f else v
            k.vx = if (abs(hx) > 0.5f) sign(hx) * 0.6f else dz(x); k.vy = if (abs(hy) > 0.5f) sign(hy) * 0.6f else dz(y)
            stickX = 0; stickY = 0; ui.removeCallbacks(stickRepeat); kick(); return true
        }
        fun dir(v: Float, on: Float) = if (v > on) 1 else if (v < -on) -1 else 0
        var nx = dir(hx, 0.5f); var ny = dir(hy, 0.5f)
        if (nx == 0 && ny == 0) {
            // stick: a bit of hysteresis so it doesn't flicker at the edge
            val on = 0.55f; val off = 0.35f
            nx = if (stickX != 0 && abs(x) > off && sign(x).toInt() == stickX) stickX else dir(x, on)
            ny = if (stickY != 0 && abs(y) > off && sign(y).toInt() == stickY) stickY else dir(y, on)
            if (nx != 0 && ny != 0) { if (abs(x) > abs(y)) ny = 0 else nx = 0 }
        }
        if (nx != stickX || ny != stickY) {
            stickX = nx; stickY = ny
            ui.removeCallbacks(stickRepeat)
            if (nx != 0 || ny != 0) { if (!launchOn) move(nx, ny); ui.postDelayed(stickRepeat, 380) }
        }
        return true
    }

    // right stick "click wheel" (same as WinPlay): each slice of a circle moves one game with a rumble tick.
    // Clockwise = forward. Spin faster and each slice gets smaller, so a fast twirl flies through.
    private var wheelAng = 0f; private var wheelAcc = 0f; private var wheelOn = false; private var wheelT = 0L
    private fun wheel(e: MotionEvent) {
        val dev = e.device
        // most pads put the right stick on Z/RZ; some use RX/RY (and then Z/RZ are the triggers)
        val zr = dev?.getMotionRange(MotionEvent.AXIS_RZ, e.source)
        val useZ = zr != null && zr.min < -0.5f
        val rx = e.getAxisValue(if (useZ) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX)
        val ry = e.getAxisValue(if (useZ) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY)
        if (!useZ && dev?.getMotionRange(MotionEvent.AXIS_RX, e.source) == null) return
        val mag = sqrt(rx * rx + ry * ry)
        if (mag > 0.55f && !launchOn) {
            val ang = atan2(ry, rx); val now = e.eventTime
            if (wheelOn) {
                var d = ang - wheelAng
                while (d > PI.toFloat()) d -= 2 * PI.toFloat()
                while (d < -PI.toFloat()) d += 2 * PI.toFloat()
                wheelAcc += d                                   // screen y points down, so clockwise is +
                val dt = ((now - wheelT) / 1000f).coerceAtLeast(0.004f)
                val speed = abs(d) / dt
                val slice = if (speed > 12f) 0.26f else if (speed > 5f) 0.45f else 0.70f
                while (wheelAcc >= slice) { wheelAcc -= slice; moveAny(1) }
                while (wheelAcc <= -slice) { wheelAcc += slice; moveAny(-1) }
            }
            wheelAng = ang; wheelT = now; wheelOn = true
        } else { wheelOn = false; wheelAcc = 0f }
    }

    private fun onSizeChangedLite() { clampLib(); kick() }

    // ------------------------------------------------------------ touch
    private var dragging = false; private var flinging = false
    private var downX = 0f; private var downY = 0f; private var lastX = 0f; private var lastY = 0f
    private var dragAxis = 0      // 0 none yet, 1 horizontal, 2 vertical
    private var vel: VelocityTracker? = null
    private var flingV = 0f
    private var longPressed = false
    private val longPress = Runnable { longPressed = true; onLongPress(downX, downY) }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (launchOn) return true
        cropper?.let { return cropTouch(it, e) }
        val slop = 10 * u
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (padMode) { padMode = false; onSizeChangedLite() }
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; dragAxis = 0; longPressed = false
                flinging = false; dragging = false
                vel?.recycle(); vel = VelocityTracker.obtain(); vel?.addMovement(e)
                ui.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                vel?.addMovement(e)
                if (dragAxis == 0 && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) {
                    ui.removeCallbacks(longPress)
                    // Home on its own only scrolls sideways: any drag moves the games (a slightly slanted swipe used to do nothing)
                    val homeOnly = tab == 0 && !setup && menus.isEmpty() && setPage == null && gamePage == null && trophy == null &&
                        picker == null && achView == null && story == null && gallery == null
                    dragAxis = if (homeOnly || abs(e.x - downX) > abs(e.y - downY)) 1 else 2
                    dragging = true
                }
                if (dragging && !longPressed) drag(e.x - lastX, e.y - lastY)
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP -> {
                ui.removeCallbacks(longPress)
                vel?.addMovement(e); vel?.computeCurrentVelocity(1000)
                val vx = vel?.xVelocity ?: 0f; val vy = vel?.yVelocity ?: 0f
                vel?.recycle(); vel = null
                if (longPressed) { dragging = false; return true }
                if (dragging) { dragging = false; release(vx, vy); homeDragging = false } else tap(e.x, e.y)
                kick()
            }
            MotionEvent.ACTION_CANCEL -> { ui.removeCallbacks(longPress); dragging = false; homeDragging = false; vel?.recycle(); vel = null; kick() }
        }
        return true
    }

    private fun drag(dx: Float, dy: Float) {
        if (achView != null) {
            if (dragAxis == 2) { val v = achView!!; v.follow = false; v.top -= dy; v.topTarget = v.top }
        } else if (picker != null) {
            if (dragAxis == 2) { val p = picker!!; p.top = (p.top - dy).coerceAtLeast(-40 * u); p.topTarget = p.top }
        } else if (menus.isEmpty() && gamePage != null) {
            if (dragAxis == 2) { val p = gamePage!!; p.follow = false; p.top -= dy; p.topTarget = p.top }
        } else if (story != null || gallery != null) {
        } else if (menus.isEmpty() && trophy != null) {
            val t = trophy!!
            if (dragAxis == 2) { t.follow = false; t.top -= dy; t.topT = t.top }
            else trAt(t, downX, downY)?.let { (r, _) -> val row = t.rows[r]; row.sx -= dx; row.sxT = row.sx }
        } else if (menus.isEmpty() && setPage != null) {
            if (dragAxis == 2) { val p = setPage!!; p.follow = false; p.top -= dy; p.topTarget = p.top }
        } else if (menus.isNotEmpty()) {
            if (dragAxis == 2) { val m = menus.last(); m.follow = false; m.top -= dy; m.topTarget = m.top }
        } else if (tab == 0 && dragAxis == 1 && !setup) {
            val sp = if (Prefs.layout == 0) cardW() * 1.06f else cardW() * 0.92f
            if (!homeDragging) { homeDragging = true; dragFrom = homeSel; tickAt = scroll.roundToInt(); flinging = false }
            scroll = (scroll - dx / sp).coerceIn(-0.4f, homeLast() + 0.4f)
            tickHome()
        } else if (tab == 1 && dragAxis == 2) {
            libY -= dy; libYTarget = libY
        }
        invalidate()
    }

    private fun release(vx: Float, vy: Float) {
        achView?.let { v -> v.topTarget = (v.top - vy * 0.3f).coerceIn(0f, achMaxTop(v)); return }
        picker?.let { p -> p.topTarget = (p.top - vy * 0.3f).coerceIn(0f, pickerMaxTop(p)); return }
        if (menus.isEmpty()) gamePage?.let { p -> p.topTarget = (p.top - vy * 0.3f).coerceIn(0f, gpMaxTop(p)); return }
        if (story != null || gallery != null) return
        if (menus.isEmpty()) trophy?.let { t ->
            if (dragAxis == 2) t.topT = (t.top - vy * 0.3f).coerceIn(0f, trMaxTop(t))
            else trAt(t, downX, downY)?.let { (r, _) -> val row = t.rows[r]; row.sxT = row.sx - vx * 0.3f }
            return
        }
        if (menus.isEmpty()) setPage?.let { p -> p.topTarget = (p.top - vy * 0.3f).coerceIn(0f, spMaxTop(p)); return }
        if (menus.isNotEmpty()) {
            val m = menus.last()
            val view = menuBox.height() - 68 * u
            m.topTarget = (m.top - vy * 0.3f).coerceIn(0f, max(0f, m.items.size * menuRowH() - view))   // a flick keeps it gliding
            return
        }
        if (tab == 0) {
            val sp = if (Prefs.layout == 0) cardW() * 1.06f else cardW() * 0.92f
            // Touch: work out where the flick will come to rest, pick that game, and glide there, slowing down so it stops
            // exactly on it (no running past and springing back). Even a short drag moves at least one game.
            val v = -vx / sp                     // cards per second
            var target = (scroll + v / 3.0f).roundToInt()          // a flick carries a little further
            if (target == dragFrom && abs(scroll - dragFrom) > 0.12f) target = dragFrom + sign(scroll - dragFrom).toInt()
            target = target.coerceIn(0, homeLast())
            glideTo(target, v)
        } else {
            flingV = -vy; flinging = abs(flingV) > 300
            if (!flinging) { libYTarget = libY; clampLibScroll() }
        }
    }

    /** decelerate a fling; returns true while still moving */
    private fun stepFling(dt: Float): Boolean {
        if (tab == 0) {
            // an ease-out curve that starts at the finger's speed and settles softly onto the chosen game
            glideT += dt
            val k = (glideT / glideDur).coerceIn(0f, 1f); val inv = 1f - k
            scroll = glideFrom + glideDist * (1f - inv * inv * inv)
            tickHome()
            if (k >= 1f) { scroll = glideTarget.toFloat(); homeSel = glideTarget; flingV = 0f; flinging = false; return false }
        } else {
            libY += flingV * dt; flingV *= exp(-dt * 3.2f); libYTarget = libY
            val max = maxLibY()
            if (libY < 0 || libY > max) flingV *= 0.4f
            if (abs(flingV) < 60) { flinging = false; clampLibScroll() }
        }
        return true
    }

    private var homeDragging = false
    private var glideFrom = 0f; private var glideDist = 0f; private var glideT = 0f; private var glideDur = 0f
    private var glideTarget = 0; private var dragFrom = 0; private var tickAt = -1
    /** glide to card `target`, starting at speed v (cards/s) if it's heading that way; else a gentle ease */
    private fun glideTo(target: Int, v: Float) {
        homeBtn = -1; glideTarget = target        // the selection follows the cards as they pass (like the right stick), landing on target
        glideFrom = scroll; glideDist = target - scroll; glideT = 0f
        val d = abs(glideDist)
        // how long: matched to the finger's speed (an ease-out starts at 3 x distance / time), never rushed or dragged out
        glideDur = if (d < 0.002f) 0f else if (sign(v) == sign(glideDist) && abs(v) > 0.1f) (3f * d / abs(v)).coerceIn(0.4f, 1.6f) else 0.45f
        flingV = if (glideDur > 0f) sign(glideDist) else 0f
        flinging = glideDur > 0f
        if (!flinging) { scroll = target.toFloat(); homeSel = target }
        kick()
    }
    /** touch scrolling: a tick for every game passed, and the one under the middle becomes the selected one as you go */
    private fun tickHome() {
        val n = scroll.roundToInt().coerceIn(0, homeLast())
        if (n != tickAt) { if (tickAt >= 0) rumble(Fx.DETENT); tickAt = n }
        if ((dragging || flinging) && n != homeSel) { homeSel = n; homeBtn = -1 }
    }
    private fun snapHome() {
        val n = scroll.roundToInt().coerceIn(0, homeLast())
        if (n != homeSel) { homeSel = n; homeBtn = -1; buzz() }
    }

    private fun maxLibY(): Float = max(0f, libTotalH - (contentBottom() - contentTop() - libHeaderH()) + 52 * u)   // room to scroll the last row above the floating buttons
    private fun clampLibScroll() {
        libYTarget = libYTarget.coerceIn(0f, maxLibY())
        // keep the selection on screen so the controller picks up where your finger left off
        val view = contentBottom() - contentTop() - libHeaderH()
        val r = rowIndexOf(libSel); if (r < 0) return
        val row = lrows[r]
        if (row.y >= libYTarget && row.y + libRowH() <= libYTarget + view) return
        val vis = lrows.filter { it.header == null && it.y >= libYTarget - 1 && it.y + libRowH() <= libYTarget + view + 1 }
        val to = (if (row.y < libYTarget) vis.firstOrNull() else vis.lastOrNull()) ?: return
        libSel = to.start + min(libSel - row.start, to.count - 1)
    }

    private fun tap(x: Float, y: Float) {
        achView?.let { if (x > W - edge - 44 * u && y < 60 * u) { achView = null; kick() }; return }
        picker?.let { p ->
            if (x > W - 70 * u && y < 60 * u) { closePicker(); kick(); return }
            val i = pickerIndexAt(p, x, y) ?: return
            p.sel = i; rumble(Fx.CLICK); pickerChoose(); return
        }
        story?.let { st -> if (x > W - edge - 44 * u && y < 50 * u) { story = null; kick() } else storyStep(st, if (x < W * 0.3f) -1 else 1); return }
        gallery?.let { gl ->
            if (x > W - edge - 44 * u && y < 60 * u) { gallery = null; kick() }
            else if (x < W * 0.3f) galStep(gl, -1) else if (x > W * 0.7f) galStep(gl, 1)
            return
        }
        // a game's page (when no list is open on top of it)
        if (menus.isEmpty()) gamePage?.let { p -> gpTap(p, x, y); return }
        if (menus.isEmpty()) trophy?.let { t -> trTap(t, x, y); return }
        // settings page (when no submenu is on top of it)
        if (menus.isEmpty()) setPage?.let { p ->
            if (x > W - edge - 44 * u && y < 60 * u) { closeSettings(); return }
            if (x < spX0() - 6 * u) {
                val i = ((y - spTop()) / (40 * u)).toInt()
                if (y >= spTop() && i in p.cats.indices) { p.cat = i; p.col = 0; p.sel = 0; p.top = 0f; p.topTarget = 0f; rumble(Fx.TICK); kick() }
                return
            }
            val i = spTileAt(p, x, y) ?: return
            p.col = 1; p.sel = i; p.follow = false; spActivate(p); return
        }
        // menu open: tap a row, or tap outside / the X to close
        if (menus.isNotEmpty()) {
            val m = menus.last()
            if (!menuBox.contains(x, y) || (x > menuBox.right - 56 * u && y < menuBox.top + 56 * u)) { menus.removeAt(menus.size - 1); kick(); return }
            val i = ((y - (menuBox.top + 58 * u) + m.top) / menuRowH()).toInt()
            if (y < menuBox.top + 58 * u || i !in m.items.indices) return
            m.sel = i
            val it = m.items[i]
            (it.pick ?: it.right)?.invoke()
            buzz(); kick(); return
        }
        if (padMode) return
        // hint bar buttons
        for ((r, k) in hintRects) if (r.contains(x, y)) { button(k); return }
        // top bar
        if (y < topH) {
            when {
                tabRects[0].contains(x, y) -> { tab = 0; zone = 1 }
                tabRects[1].contains(x, y) -> { tab = 1; zone = 1 }
                tabRects[2].contains(x, y) || x > W - 60 * u -> openSettings()
            }
            homeBtn = -1; buzz(); kick(); return
        }
        if (setup) { if (bigBtn.contains(x, y)) act.askStorage(); return }
        if (scanned && all.isEmpty()) { if (bigBtn.contains(x, y)) act.pickFolder() else if (bigBtn2.contains(x, y)) openSettings(); return }
        zone = 1
        if (tab == 0) {
            if (homeBtnRects[0].contains(x, y)) { homeBtn = -1; buzz(); if (homeSel > home.size) openTrophy() else if (homeSel >= home.size) { tab = 1; kick() } else playOrAsk(home[homeSel]); return }
            if (homeBtnRects[1].contains(x, y)) { homeBtn = -1; buzz(); home.getOrNull(homeSel)?.let { openOptions(it) }; return }
            if (homeBtnRects[2].contains(x, y)) { homeBtn = -1; buzz(); home.getOrNull(homeSel)?.let { act.closeGame(it) }; return }
            val hit = cardAt(x, y) ?: return
            homeBtn = -1
            if (hit == homeSel) { buzz(); activate() } else { homeSel = hit; buzz(); kick() }
        } else {
            if (sortRect.contains(x, y)) { cycleSort(); buzz(); return }
            if (filterRect.contains(x, y)) { openFilter(); buzz(); return }
            val i = libIndexAt(x, y) ?: return
            if (i == libSel) { buzz(); playOrAsk(lib[i]) } else { libSel = i; buzz(); kick() }
        }
    }

    private fun onLongPress(x: Float, y: Float) {
        picker?.let { p -> pickerIndexAt(p, x, y)?.let { i -> p.sel = i; rumble(Fx.CLICK); pickerAdjust() }; return }   // long-press a picture: adjust it
        if (menus.isNotEmpty() || setup || y < topH || achView != null || setPage != null || gamePage != null || trophy != null || story != null || gallery != null) return
        val g = if (tab == 0) cardAt(x, y)?.let { home.getOrNull(it)?.also { _ -> homeSel = it } }
                else libIndexAt(x, y)?.let { libSel = it; lib[it] }
        if (g != null) { rumble(Fx.CLICK); openOptions(g) }
    }

    private fun cardAt(x: Float, y: Float): Int? {
        // nearest card in front wins (the selected one is drawn on top)
        return homeCardRects.entries.filter { it.value.contains(x, y) }.minByOrNull { abs(it.key - scroll) }?.key
    }

    private fun libIndexAt(x: Float, y: Float): Int? {
        val gy = contentTop() + libHeaderH()
        if (y < gy || y > contentBottom()) return null
        val cols = libCols(); val cw = libCardW(); val gap = libGap(); val x0 = libX0()
        if (x < x0) return null
        val col = ((x - x0) / (cw + gap)).toInt()
        if (col !in 0 until cols || x - x0 - col * (cw + gap) > cw) return null
        val cy = y - gy - 6 * u + libY
        val row = lrows.firstOrNull { it.header == null && cy >= it.y && cy < it.y + libRowH() } ?: return null
        return if (col < row.count) row.start + col else null
    }
}
