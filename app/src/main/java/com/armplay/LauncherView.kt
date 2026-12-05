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
    private class LRow(val y: Float, val header: String?, val start: Int, val count: Int, val h: Float = 0f)
    private fun rh(r: LRow) = if (r.h > 0f) r.h else libRowH()
    private var lrows: List<LRow> = emptyList()
    private var libTotalH = 0f
    private fun libHdrRowH() = 38 * u
    /** the sort in use: the case library keeps its own (default Newest system); the grid has its own */
    private fun curSort(): Int = (if (Prefs.libShelf) Prefs.shelfSort else Prefs.sort).coerceIn(0, 2)
    private fun setSort(v: Int) { if (Prefs.libShelf) Prefs.shelfSort = v else Prefs.sort = v }
    /** the case library, sorted any way but by console: every game in one long line */
    private fun combined() = Prefs.libShelf && curSort() != 1
    private fun layoutLib() {
        if (Prefs.libShelf && Prefs.libSpines) { layoutSpines(); return }
        val cols = libCols(); val out = ArrayList<LRow>(); var y = 0f
        var i = 0
        val sections = curSort() == 1 && filter == null
        while (i < lib.size) {
            var end = lib.size
            if (sections) {
                val sys = shelfSys(lib[i]); end = i
                while (end < lib.size && shelfSys(lib[end]) == sys) end++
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
    private var libFree = false          // the grid was scrolled by finger: the selection stays where it was (it doesn't jump to whatever passes), and nothing scrolls back to it until you use the controller
    private var libStr = 0f; private var libStrV = 0f          // the grid scrolled past an end: how far (and how fast) it's gone past; a spring brings it back, like Settings
    private var tabX = 0f                            // 0..1 pill slide between tabs
    private var bgFade = 1f
    private var bgPrev: Game? = null; private var bgCur: Game? = null
    private var launchA = 0f; private var launchGame: Game? = null; private var launchEmu: String? = null; private var launchOn = false
    private var lastFrame = 0L

    // menus (settings, game options, pickers) are a stack of simple lists
    private class Item(val label: String, val value: (() -> String?)? = null, val sub: String? = null,
                       val left: (() -> Unit)? = null, val right: (() -> Unit)? = null, val pick: (() -> Unit)? = null,
                       val dot: (() -> Boolean)? = null)   // dot: a yellow dot on the tile (something new)
    /** a vertical list's scroll (top = how far down it is), with the same glide and soft bounce as Settings (see scDrag / scStep) */
    private open class ScrollState { var top = 0f; var topTarget = 0f; var sVel = 0f; var sSprV = 0f; var sAt = 0L }
    private class Menu(val title: String, val items: List<Item>) : ScrollState() { var sel = 0; var follow = true }  // follow: keep the selected row in view (controller); off while you scroll with a finger
    private val menus = ArrayList<Menu>()
    private var menuA = 0f

    // the Settings page: categories down the left, settings as tiles in columns on the right (fits a wide, short screen)
    private class SetPage(val cats: List<Pair<String, List<Item>>>, val title: String = "Settings", val icons: Boolean = false) { var vel = 0f; var velAt = 0L; var str = 0f; var strV = 0f; var cat = 0; var col = 0; var sel = 0; var top = 0f; var topTarget = 0f; var follow = true }
    private var setPage: SetPage? = null

    // art picker (Options > Choose cover / Choose background), like WinPlay
    private class Picker(val g: Game, val kind: Int, val opts: MutableList<Art.Opt>) : ScrollState() {
        var sel = 0; val thumbs = HashMap<Art.Opt, Bitmap>(); val rank = HashMap<Art.Opt, Int>()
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
    private class GamePage(val g: Game, val secs: List<GPSec>, val title: String = "Options", val race: Boolean = false, val stats: List<String>? = null, val races: List<Races.Entry>? = null, val statObj: org.json.JSONObject? = null) : ScrollState() {
        val graphs get() = races != null || statObj != null          // (the race board or the Stats page: graphs above the tiles)
        var gc = 0          // the race board's graph: which course (L1 / R1, or tap the graph)
        val items = secs.flatMap { it.items }
        var sel = 0; var follow = true
        var xs = FloatArray(0); var ys = FloatArray(0); var ws = FloatArray(0); var rowOf = IntArray(0); var colOf = IntArray(0)
        val heads = ArrayList<Pair<String, Float>>(); var totalH = 0f; var layoutKey = ""
    }
    private var gamePage: GamePage? = null

    // RetroAchievements: the game's list (Options > Achievements)
    private class AchView(val g: Game) : ScrollState() { var sel = 0; var follow = true }
    private var achView: AchView? = null
    /** PalPass World Library: every title the people you passed play, as small cards with art */
    private class WorldView(val items: List<Game>, val who: List<List<String>>, val have: Set<String>) : ScrollState() { var sel = 0; var follow = true }
    private var worldView: WorldView? = null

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
    // the battery follows the charger at once (plug in: green; unplug: white) instead of waiting for the half-minute refresh
    private var batRx: android.content.BroadcastReceiver? = null
    private fun batteryNow(i: android.content.Intent?) {
        val st = StatusIcons.Status(); st.battery = battery; st.charging = charging
        StatusIcons.fromBroadcast(i, st)
        if (st.battery != battery || st.charging != charging) { battery = st.battery; charging = st.charging; invalidate() }
    }
    private fun statusStart() {
        statusStop()
        try {
            val rx = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: android.content.Intent) { batteryNow(i) } }
            batteryNow(context.registerReceiver(rx, StatusIcons.BATTERY_ACTIONS)); batRx = rx
        } catch (_: Exception) {}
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
        try { batRx?.let { context.unregisterReceiver(it) } } catch (_: Exception) {}
        batRx = null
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
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); ui.removeCallbacks(tick); ui.removeCallbacks(stickRepeat); statusStop(); if (tiltOn) tiltListen(false) }
    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        ui.removeCallbacks(tick); if (v == VISIBLE) ui.post(tick)
        if (v == VISIBLE) { if (isAttachedToWindow && netCb == null) statusStart() } else statusStop()   // nothing listening while a game runs
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        W = w.toFloat(); H = h.toFloat()
        u = min(H / 360f, W / 640f)           // never less than 640 units wide: a squarer screen (a folding phone) shrinks the whole layout instead of blowing it up
        shade = LinearGradient(0f, 0f, 0f, H, intArrayOf(0x55000000, 0x22000000, 0xEE000000.toInt()), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
        Art.targetH = (cardH() * 1.05f).toInt().coerceAtLeast(200)
        layoutLib(); clampLib(); libY = libYTarget
    }

    private fun readStatus() {
        clock = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        charging = bm?.isCharging ?: false
        batteryNow(context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)))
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
        if (Party.onChange == null) Party.onChange = { ui.post { partyChanged() } }
        if (Challenges.onChange == null) Challenges.onChange = { ui.post { kick() } }
        if (visiting == null && Prefs.p.contains("visitRestore")) endVisit()          // ArmPlay was closed while visiting someone's shelf: put my own view back
        val keepHome = home.getOrNull(homeSel)?.id
        val keepLib = lib.getOrNull(libSel)?.id
        all = list; scanned = true
        rebuild()
        Art.launchBox(context, list)          // LaunchBox's spines and fronts: indexed in the background (Wi-Fi only, at most monthly)
        homeSel = home.indexOfFirst { it.id == keepHome }.takeIf { it >= 0 } ?: 0.coerceAtMost(home.size - 1).coerceAtLeast(0)
        libSel = lib.indexOfFirst { it.id == keepLib }.takeIf { it >= 0 } ?: 0
        if (keepHome == null) scroll = homeSel.toFloat()
        setup = false
        kick()
    }

    private fun homeLast() = home.size + 1               // the last tile on Home: All Games (home.size), then the Trophy Room
    private fun visible() = all.filter { Prefs.showHidden || !it.hidden }
    fun gameById(id: String): Game? = all.firstOrNull { it.id == id }

    // ---- the phone as a remote (a second screen runs ArmPlay; RemoteActivity on the phone asks this screen to do things) ----
    fun remoteGames(): List<Game> = visible().sortedBy { it.name.lowercase() }
    fun remoteHome() { homePressed() }
    fun remoteLibrary() { homePressed(); tab = 1; topSel = 1; zone = 1; kick() }
    fun remoteSettings() { homePressed(); openSettings() }
    fun remoteSelect(g: Game) {
        homePressed()
        if (filter != null) { filter = null; rebuild() }
        tab = 1; topSel = 1; zone = 1
        val i = lib.indexOfFirst { it.id == g.id }
        if (i >= 0) { libSel = i; clampLib(); libY = libYTarget }
        kick()
    }
    fun remotePlay(g: Game) { remoteSelect(g); playOrAsk(g) }
    fun remoteOptions(g: Game) { remoteSelect(g); openOptions(g) }
    /** play state changed (a game started or closed): order Home again */
    fun refresh() { rebuild(); kick() }

    private fun rebuild() {
        val v = visible()
        if (Prefs.libShelf) Art.prefetchBacks(v)          // the shelf's 3D view: every case's back ready before you turn it round
        Art.prefetchArt(v)          // every cover and spine fetched ahead, so the library doesn't load in as you scroll
        val pinned = v.filter { it.lastPlayed > 0 || it.favorite }
            .sortedWith(compareByDescending<Game> { it.lastPlayed }.thenByDescending { it.favorite }.thenBy { it.name.lowercase() })
        val rest = v.filter { it.lastPlayed == 0L && !it.favorite }.sortedBy { it.name.lowercase() }
        // the game that's playing first (far left), then by when you last played (My PC is ordered like any game)
        val playing = Prefs.playing
        val now = v.filter { it.id == playing }
        // Home's order changes as you play (the game you just played moves to the far left): the cursor stays on the same game, not
        // the same place, so coming back from a game puts you right on it. The game you started last wins over the one the cursor was on
        val keepId = followId ?: home.getOrNull(homeSel)?.id
        home = (now + (pinned + rest).filter { it.id != playing }).take(40)
        if (keepId != null) home.indexOfFirst { it.id == keepId }.takeIf { it >= 0 }?.let { homeSel = it }
        if (followId != null && Prefs.playing != followId) followId = null          // (it's been closed: from now on the cursor is yours again)
        val f = (if (visiting != null) visitGames else v).filter { filter == null || (if (filter == NIGHT) nightGame(it) else shelfSys(it) == filter) }          // (visiting: their shelf instead of mine)
        lib = when (curSort()) {
            1 -> f.sortedWith(compareBy<Game> { sysRank(shelfSys(it)) }.thenBy { Systems.byId(shelfSys(it))?.name ?: shelfSys(it) }.thenBy { it.name.lowercase() })          // (by the shelf it's on: My PC sorts in among the Android games)
            2 -> f.sortedWith(compareByDescending<Game> { it.lastPlayed }.thenBy { it.name.lowercase() })
            else -> f.sortedBy { it.name.lowercase() }
        }
        homeSel = homeSel.coerceIn(0, homeLast())          // home.size = the "All games" tile, then the Trophy Room
        libSel = libSel.coerceIn(0, max(0, lib.size - 1))
        layoutLib()
        if (libFree) libYTarget = libYTarget.coerceIn(0f, maxLibY()) else clampLib()
    }

    fun showSetup() { setup = true; kick() }
    fun kick() { details.clear(); lastFrame = 0; postInvalidateOnAnimation() }
    private val details = HashMap<String, String>()     // "GameCube • Dolphin • 3 h played", worked out once, not every frame
    /** a game is starting / ArmPlay went to the background: let go of every picture it can load again later */
    fun releaseCaches() {
        icons.evictAll(); shotThumbs.evictAll(); wrapCache.evictAll(); details.clear()
        gallery = null; picker?.thumbs?.clear(); trophy = null; story = null; worldView = null
    }

    fun toast(s: String) { toastText = s; toastUntil = SystemClock.uptimeMillis() + 3800; kick(); ui.postDelayed({ kick() }, 3900) }

    private var followId: String? = null          // the game started last: Home's cursor goes with it as Home reorders
    fun launching(g: Game, emu: String?) { followId = g.id; rumble(Fx.HEAVY); launchGame = g; launchEmu = emu; launchOn = true; kick() }
    fun launchingDone() { launchOn = false; launchA = 0f; kick() }

    fun homePressed() {
        guide = null
        menus.clear(); menuA = 0f; setPage = null; picker = null; cropper = null; achView = null; gamePage = null; trophy = null; story = null; gallery = null; worldView = null
        tab = 0; zone = 1; homeBtn = -1
        if (home.isNotEmpty()) homeSel = 0
        kick()
    }

    // ---------- visiting someone's shelf (PalPass): their cases, view only ----------
    @Volatile private var visitGen = 0
    private var visiting: PalPass.Pal? = null; private var visitGames: List<Game> = emptyList()
    private fun startVisit(e: PalPass.Pal) {
        val l = PalPass.shelfOf(e.id); if (l.isNullOrEmpty()) { toast("${e.name}\u2019s shelf hasn\u2019t come through yet"); return }
        val ed = Prefs.p.edit()
        if (!Prefs.p.contains("visitRestore")) ed.putString("visitRestore", "${if (Prefs.libShelf) 1 else 0},${if (Prefs.libSpines) 1 else 0},${filter ?: ""}")
        visitGames = l.map { sg ->
            val id = "world:${sg.system}:${PalPass.norm(sg.name)}"
            if (sg.artName.isNotEmpty() && !Prefs.p.contains("artName:$id")) ed.putString("artName:$id", sg.artName)          // the art they picked for it
            if (sg.caseColor != -1 && !Prefs.p.contains("caseColor:$id")) ed.putInt("caseColor:$id", sg.caseColor)
            if (sg.trim != -1) ed.putBoolean("spineTrim:$id", sg.trim == 1)
            if (sg.sgdbId > 0) ed.putInt("sgdbId:$id", sg.sgdbId)
            if (sg.lrName.isNotEmpty()) ed.putString("lrName:$id", sg.lrName)
            Game(id, sg.name, sg.system, titleId = sg.tdb.ifEmpty { null }?.let { "tdb:$it" }).also { it.minutes = sg.minutes; it.lastPlayed = sg.lastDay * 86_400_000L; it.favorite = sg.fav }
        }
        ed.apply()
        // their cover and spine picks: fetched from the same places they got them (or their own pictures' small copies), one at a time in the background
        val picks = l.zip(visitGames).filter { (sg, _) -> sg.cover.isNotEmpty() || sg.spine.isNotEmpty() || sg.coverImg != null || sg.spineImg != null }
        val gen = ++visitGen
        if (picks.isNotEmpty()) Thread { for ((sg, g) in picks) { if (visitGen != gen) break; Art.applyShared(g, sg.cover, sg.spine, sg.coverImg, sg.spineImg) }; ui.post { kick() } }.start()
        visiting = e; filter = null; menus.clear(); spineOpen = null; spinePlayAt = 0L
        Prefs.libShelf = true; Prefs.libSpines = true
        tab = 1; topSel = 1; zone = 1; rebuild(); libSel = 0; libYTarget = 0f; rumble(Fx.CLICK); kick()
    }
    private fun endVisit() {
        val r = (Prefs.p.getString("visitRestore", null) ?: "").split(',')
        if (r.size >= 3) { Prefs.libShelf = r[0] == "1"; Prefs.libSpines = r[1] == "1"; filter = r[2].ifEmpty { null } }
        Prefs.p.edit().remove("visitRestore").apply()
        visitGen++; visiting = null; visitGames = emptyList(); spineOpen = null; spinePlayAt = 0L; freeView = false; openTarget = 0f
        rebuild(); libSel = 0; libYTarget = 0f; kick()
    }
    private fun viewOnly(): Boolean { val v = visiting ?: return false; toast("View only: this is ${v.name}\u2019s shelf"); return true }
    private fun drawVisitBar(c: Canvas) {
        val v = visiting ?: return
        val lbl = "${PalPass.ICONS[v.icon]}  ${v.name}\u2019s shelf  \u00B7  view only  \u00B7  ${visitGames.size} games"
        txt.textSize = 13 * u; txt.textAlign = Paint.Align.LEFT
        val bw = txt.measureText(lbl) + 30 * u; val lw = txt.measureText("Leave") + 30 * u + (if (padMode) 32 * u else 0f); val bh = 30 * u
        val x = W / 2 - (bw + 10 * u + lw) / 2; val y = 14 * u
        rf.set(x, y, x + bw, y + bh); fill.color = 0xF01C1F27.toInt(); c.drawRoundRect(rf, bh / 2, bh / 2, fill)
        txt.color = Color.WHITE; c.drawText(lbl, x + 15 * u, y + bh / 2 + 4.5f * u, txt)
        leaveRect.set(x + bw + 10 * u, y, x + bw + 10 * u + lw, y + bh); floatBtn(c, leaveRect, "B", "Leave", 255)
        txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
    }
    private val leaveRect = RectF()

    /** B / back: close a menu, leave the top bar, or go from Library back to Home */
    fun back(): Boolean {
        if (guide != null) { guide = null; kick(); return true }
        when {
            spineOn && menus.isEmpty() && picker == null && freeView -> { freeView = false; kick() }
            spineOn && menus.isEmpty() && picker == null && openTarget > 0f -> { openTarget = 0f; kick() }
            spineOn && menus.isEmpty() && picker == null -> { if (spinePlayAt == 0L) closeSpine() }
            visiting != null && spineOpen == null && menus.isEmpty() && picker == null && cropper == null -> { endVisit(); rumble(Fx.CLICK) }
            cropper != null -> cropper = null
            story != null -> story = null
            gallery != null -> gallery = null
            worldView != null && menus.isEmpty() -> worldView = null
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
    private fun cardH() = min(215 * u, min((H - barH - contentTop()) * 0.64f, H - barH - 8 * u - contentTop() - 84 * u)) * (if (Prefs.cardShape == 1) 0.84f else 1f)   // square cards a bit smaller: more background shows
    private val sq get() = Prefs.cardShape == 1           // square cards instead of tall ones
    private fun cardW() = cardH() * (if (sq) 1f else 2f / 3f)
    private fun libCols() = 5                        // five games across
    private fun libCardW() = (W - 2 * libSide() - (libCols() - 1) * libGap()) / libCols()   // sized so five fit inside the safe sides
    private fun libCardH() = if (sq) libCardW() else libCardW() * 1.5f
    private fun libGap() = 22 * u                   // the same space between games across as from one row to the next
    private fun libSide() = max(edge, 26 * u)       // at least this much at the sides (clear of the camera)
    private fun libX0() = (W - (libCols() * libCardW() + (libCols() - 1) * libGap())) / 2   // the grid is centred
    private fun libRowH() = libCardH() + libGap() + 24 * u          // room under each title, so the next row\u2019s highlight never covers it
    private fun libHeaderH() = 4 * u

    private fun clampLib() {
        if (H == 0f) return
        libFree = false
        if (Prefs.libShelf && Prefs.libSpines) { if (libSel in spineXs.indices) libYTarget = (spineXs[libSel] + spineWs[libSel] / 2 - W / 2).coerceIn(0f, maxLibY()); return }
        val view = contentBottom() - contentTop() - libHeaderH()
        val r = rowIndexOf(libSel)
        if (r >= 0) {
            val row = lrows[r]
            val rowTop = if (r > 0 && lrows[r - 1].header != null) lrows[r - 1].y else row.y   // show the console's name with its first row
            val rowBot = row.y + rh(row)
            if (rowTop < libYTarget) libYTarget = rowTop
            if (rowBot > libYTarget + view) libYTarget = rowBot - view
        }
        libYTarget = libYTarget.coerceIn(0f, maxLibY())
    }

    // ------------------------------------------------------------ drawing
    // opening ArmPlay: nothing is shown until the first screen is really there (your games found, and the covers of the first ones on Home
    // loaded), at most a second and a half, then it fades in. Before, Home showed "0 games", then blank cards, then the covers popping in
    private val bootAt = SystemClock.uptimeMillis(); private var shownAt = 0L
    private fun bootReady(): Boolean {
        if (shownAt > 0L) return true
        val t = SystemClock.uptimeMillis() - bootAt
        val firstOnes = home.take(7).filter { it.system != "android" && it.system != "pc" }
        firstOnes.forEach { Art.cover(it) }
        val ok = setup || t > 1800 || (t > 820 && scanned && firstOnes.all { Art.coverKnown(it) })          // (the logo's animation plays through: about 0.8 s)
        if (ok) { shownAt = SystemClock.uptimeMillis(); ui.post { act.bootDone() } }
        return ok
    }

    override fun dispatchDraw(c: Canvas) {
        super.dispatchDraw(c)
        if (snapping) return
    }
    override fun onDraw(c: Canvas) {
        if (!bootReady()) { c.drawColor(Color.BLACK); postInvalidateOnAnimation(); return }          // (the start-up screen is on top: MainActivity.showBoot)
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
        if (!dragging && (libStr != 0f || libStrV != 0f)) {          // the overshoot springs back: the same soft, critically damped spring as Settings
            val k = 170f; val d = 2f * sqrt(k)
            var left = dt; while (left > 0f) { val h = min(left, 0.008f); libStrV += (-k * libStr - d * libStrV) * h; libStr += libStrV * h; left -= h }
            if (abs(libStr) < 0.5f && abs(libStrV) < 20f) { libStr = 0f; libStrV = 0f } else moving = true
        }
        tabX = ease(tabX, tab.toFloat(), 18f)
        if (libSel != shelfFor) { shelfFor = libSel; shelfLift = 0f }
        shelfLift = ease(shelfLift, if (zone == 2) 0f else 1f, 12f)          // eases down when you move up to Sort / Filter, and rises again when you come back to the games
        if (pullG != null) moving = true
        if (spineOpen != null && (spinePlayAt != 0L || spineCloseAt != 0L || SystemClock.uptimeMillis() - spineAt < 1300)) moving = true
        menuA = ease(menuA, if (menus.isEmpty()) 0f else 1f, 20f)
        launchA = ease(launchA, if (launchOn) 1f else 0f, 16f)
        if (flinging) moving = stepFling(dt) || moving

        // background: the selected game's colours, stretched from a 4x6 grid into a soft blur
        val homeBg = tab == 0 || (Prefs.libShelf && tabX < 0.999f)          // (switching to or from the shelf: Home's background stays as it is until the shelf has covered it)
        val sel = if (homeBg) home.getOrNull(homeSel) else lib.getOrNull(libSel)
        if (sel !== bgCur) { bgPrev = bgCur; bgCur = sel; bgFade = 0f }
        // the other screen (TV / second screen) shows the game you're on
        Screens.showTab(tab)
        if (sel != null) Screens.set(sel, sel.name, detail(sel))
        else if (tab == 0 && homeSel > home.size) Screens.set(null, "Trophy Room", "Your stats, achievements and recaps")
        else Screens.set(null, "All Games", "${visible().size} games in your library")
        bgFade = ease(bgFade, 1f, 6f)
        if (tiltOn && !(freeView && spineOn)) tiltListen(false)          // the 3D view closed (whichever way): stop reading the gyro
        c.drawColor(0xFF0B0D12.toInt())
        drawBlur(c, bgPrev, 1f)
        drawBlur(c, bgCur, bgFade)
        if (!setup && (homeBg || (tab == 1 && !Prefs.libShelf))) {
            // Home (row and carousel), like WinPlay: almost black underneath (just a hint of the game's colours), the game's
            // wide art across the top fading into it, and the bottom black where the names and games sit.
            // The Library has the same background (no blur), a little softer so the covers stay the focus.
            val k = if (homeBg) 1f else 0.8f
            fill.color = 0xE0000000.toInt(); c.drawRect(0f, 0f, W, H, fill)
            drawHero(c, bgPrev, 1f - bgFade, main = false, k = k); drawHero(c, bgCur, bgFade, k = k)
            // the one you're on is showing: get the games around it ready, so the next step is instant
            if (bgFade > 0.98f) {
                val cur = bgCur
                if (cur != null && Art.hero(cur, heroW(), heroH()) != null) {
                    val list = if (homeBg) home else lib; val at = if (homeBg) homeSel else libSel
                    for (d in intArrayOf(1, -1, 2, -2)) { val n = list.getOrNull(at + d); if (n != null) Art.hero(n, heroW(), heroH(), prefetch = true) }
                }
            }
            if (homeBg) drawFade(c, Prefs.layout == 0)        // WinPlay's black fade: names always sit on dark
        }
        fill.shader = shade; c.drawRect(0f, 0f, W, H, fill); fill.shader = null

        if (setup) drawSetup(c)
        else if (scanned && all.isEmpty()) drawEmpty(c)
        else {
            // the shelf's back wall comes and goes over the whole switch (Home's picture fades into it, and back), so the middle of the
            // switch, when neither page is showing yet, is a blend of the two backgrounds rather than a flash of Home's blurred art
            if (Prefs.libShelf && tabX > 0.001f && tabX < 0.999f) { drawHome(c, 1f); drawLibrary(c, tabX) }          // (the shelf: Home stays whole underneath while the shelf fades in over it, and the other way)
            else if (tab == 0 || tabX < 0.5f) drawHome(c, 1f - tabX * 2f) else drawLibrary(c, tabX * 2f - 1f)
        }

        drawTopBar(c)
        if (padMode && cropper == null && achView == null && trophy == null && story == null && gallery == null && worldView == null) drawHints(c)
        if (!snapping) setPage?.let { drawSettings(c, it) }
        guide?.let { drawGuide(c, it) }
        trophy?.let { drawTrophyRoom(c, it) }
        gamePage?.let { drawGamePage(c, it) }
        worldView?.let { drawWorld(c, it) }
        if (menuA > 0.01f) drawMenu(c)
        picker?.let { drawPicker(c, it) }
        achView?.let { drawAch(c, it) }
        gallery?.let { drawGallery(c, it) }
        cropper?.let { if (drawCrop(c, it, dt)) moving = true }
        story?.let { drawStory(c, it) }
        party?.let { if (drawParty(c, it, dt)) moving = true }
        drawToast(c, now)
        if (launchA > 0.01f) drawLaunch(c)

        if (moving) postInvalidateOnAnimation() else lastFrame = 0
    }

    private val HERO_H = 0.86f      // the wide art's height (share of the screen): down to about the middle of the games
    // the wide art across the top. On a squarer screen (a Fold opened up) filling 86% of the height meant cutting a narrow slice out of
    // the middle of a wide picture and blowing it up, so it looked blurred: now it's never taller than a 2.1 : 1 band (the dark fade
    // below takes the rest), and it's kept sharper (up to 1600 pixels across rather than 60% of the screen)
    private fun heroAreaH() = min(H * HERO_H, W / 2.1f)
    private fun heroScale() = min(1f, max(0.6f, 1600f / W))
    private fun heroW() = (W * heroScale()).toInt(); private fun heroH() = (heroAreaH() * heroScale()).toInt()
    private fun drawHero(c: Canvas, g: Game?, a: Float, main: Boolean = true, k: Float = 1f) {
        if (g == null || a <= 0.01f) return
        // stored at 60% size and stretched: plenty sharp for a background, and a third of the memory
        val bm = Art.hero(g, heroW(), heroH(), prefetch = !main) ?: return   // the one fading out never jumps the queue
        art.alpha = (a * 235 * k).toInt()
        // the art keeps its own shape (cropped to fit, never stretched), whatever screen it was first loaded for
        cover(bm, W, heroAreaH()); c.drawBitmap(bm, heroSrc, rf, art)
        art.alpha = 255
    }

    private val heroSrc = Rect()
    /** rf = the destination (0,0,w,h); heroSrc = the part of the bitmap that fills it without stretching (top kept, sides trimmed) */
    private fun cover(bm: Bitmap, w: Float, h: Float) {
        rf.set(0f, 0f, w, h)
        val bw = bm.width; val bh = bm.height
        val want = w / h; val have = bw.toFloat() / bh
        if (have > want) { val nw = (bh * want).toInt(); heroSrc.set(0, 0, nw.coerceAtMost(bw), bh) }      // too wide: trim the right (the left edge is the faded one)
        else { val nh = (bw / want).toInt(); heroSrc.set(0, 0, bw, nh.coerceAtMost(bh)) }        // too tall: trim the bottom (covered by the dark fade)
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
        // an outlined gear (a ring of teeth with a round hole), to match the thin outline icons beside it
        stroke.color = Color.WHITE; stroke.strokeWidth = 1.7f * u; val oj = stroke.strokeJoin; stroke.strokeJoin = Paint.Join.ROUND
        c.save(); c.translate(cx, cy); val k = 1f - 0.85f * u / r; c.scale(k, k); c.drawPath(gearPath, stroke); c.restore()
        stroke.strokeJoin = oj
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
        // (friends nearby are shown in Settings > PalPass for now, not here)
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

    private fun drawCard(c: Canvas, g: Game, w: Float, h: Float, dim: Float, focused: Boolean, tall: Boolean = false) {
        val rad = 8 * u          // gentle rounding: enough to soften, not enough to clip the art
        rf.set(0f, 0f, w, h)
        val bm = if (tall) Art.tall(g) else Art.cover(g)
        if (bm != null) {
            val ratio = (bm.width.toFloat() / bm.height) / (w / h)
            // artwork fills the card; a real game box is never cropped (shown whole unless it's almost exactly the card's shape)
            val fillRange = if (tall || (Prefs.boxCovers && Art.isBoxScan(g))) 0.94f..1.06f else 0.8f..1.25f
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
            val pcIcon = g.system == "pc" && Prefs.pcComputer
            val aa = if (pcIcon) null else g.pkg?.let { icon(it) }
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
                fill.color = if (pcIcon) 0xFF1B2F4E.toInt() else darken(sysColor(g.system), 0.55f); c.drawRoundRect(rf, rad, rad, fill)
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
            } else if (pcIcon) {
                drawComputer(c, bw / 2, bh * 0.12f, min(bw * 0.56f, bh * 0.42f))
                ty = bh * 0.12f + min(bw * 0.56f, bh * 0.42f) * 1.02f + 17 * u; lines = if (bh < 130 * u) 2 else 3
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

    /** a small desktop computer (screen, neck, foot), top centre at (cx, top), `s` wide */
    private fun drawComputer(c: Canvas, cx: Float, top: Float, s: Float) {
        val sh = s * 0.64f
        fill.color = 0x40000000; rf.set(cx - s / 2 + 2 * u, top + 3 * u, cx + s / 2 + 2 * u, top + sh + 3 * u); c.drawRoundRect(rf, s * 0.07f, s * 0.07f, fill)
        fill.color = 0xFFE9EDF4.toInt(); rf.set(cx - s / 2, top, cx + s / 2, top + sh); c.drawRoundRect(rf, s * 0.07f, s * 0.07f, fill)
        val b = s * 0.05f
        fill.color = 0xFF0E1726.toInt(); rf.set(cx - s / 2 + b, top + b, cx + s / 2 - b, top + sh - b * 1.6f); c.drawRoundRect(rf, s * 0.04f, s * 0.04f, fill)
        fill.color = 0xFF3D7BFF.toInt(); rf.set(cx - s / 2 + b * 2.2f, top + b * 2.2f, cx + s * 0.05f, top + sh * 0.5f); c.drawRoundRect(rf, s * 0.02f, s * 0.02f, fill)   // a window on the screen
        fill.color = 0xFFC9D1DE.toInt(); rf.set(cx - s * 0.06f, top + sh, cx + s * 0.06f, top + sh + s * 0.14f); c.drawRect(rf, fill)
        rf.set(cx - s * 0.22f, top + sh + s * 0.12f, cx + s * 0.22f, top + sh + s * 0.2f); c.drawRoundRect(rf, s * 0.04f, s * 0.04f, fill)
        fill.color = Color.WHITE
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

    // ---- Library as shelves ------------------------------------------------------------------------------
    // The same rows and columns as the grid (so moving, scrolling and tapping all work the same), drawn as game boxes standing on
    // wooden shelves, one stack of shelves per console. The box you are on comes forward off the shelf; choosing it pulls it out.
    private var shelfFor = -2; private var shelfLift = 0f
    private val shelfSelRect = RectF(); private val pullFrom = RectF()
    private var pullG: Game? = null; private var pullAt = 0L
    private val shelfNav = ArrayList<Pair<RectF, Int>>()                    // the little arrows by each console name: where they are, and which way they go
    private val wood = Paint(Paint.ANTI_ALIAS_FLAG)

    /** the shelf's look: wood (0), or plain ArmPlay dark (1), the same greys as the rest of the app */
    private fun th(wood: Int, plain: Int) = if (Prefs.shelfTheme == 1) plain else wood
    private fun shelfStep(d: Int) {
        if (combined()) { libSel = (libSel + d * 10).coerceIn(0, max(0, lib.size - 1)); clampLib(); rumble(Fx.DETENT); kick(); return }       // one long line: jump ten games
        val systems = lib.map { shelfSys(it) }.distinct(); if (systems.size < 2) return
        val cur = lib.getOrNull(libSel)?.system ?: return
        val j = (systems.indexOf(cur) + d + systems.size) % systems.size
        libSel = lib.indexOfFirst { shelfSys(it) == systems[j] }.coerceAtLeast(0); clampLib(); rumble(Fx.DETENT); kick()
    }
    private fun toggleShelf() {
        val s = if (!Prefs.libShelf) 0 else if (Prefs.libSpines) (if (Prefs.libAngle) 3 else 2) else 1; val n = (s + 1) % 4       // Grid, Shelves, Spines, Angled
        Prefs.libShelf = n != 0; Prefs.libSpines = n >= 2; Prefs.libAngle = n == 3; spineOpen = null; spinePlayAt = 0L; rebuild(); libSel = 0; libYTarget = 0f; kick()
    }
    private fun shelfPlay(g: Game) {
        if (Prefs.libShelf && Prefs.libSpines && tab == 1) {
            // spines: the first press slides the case out so you see its front; the second one starts the game
            val o = spineOpen
            if (o == null) { spineOpen = g; freeView = false; openTarget = 0f; openAmt = 0f; spineClear = false; spineClearT = 0.42f; spineCloseAt = 0L; spineAt = SystemClock.uptimeMillis(); spinePlayAt = 0L; spineFrom.set(spineSelRect); rumble(Fx.CLICK); kick() }
            else if (visiting != null) { if (spinePlayAt == 0L && spineCloseAt == 0L) toggleOpen() }          // someone else's game: it opens up, but nothing starts
            else if (spinePlayAt == 0L && spineCloseAt == 0L) {
                // the case opens, the game inside spins and the picture zooms into it, then the game starts
                spinePlayAt = SystemClock.uptimeMillis(); rumble(Fx.CLICK); kick()
                ui.postDelayed({ val x = spineOpen; spineOpen = null; spinePlayAt = 0L; if (x != null) playOrAsk(x); kick() }, 1900)
            }
            return
        }
        if (!Prefs.libShelf || tab != 1 || pullG != null) { playOrAsk(g); return }
        pullG = g; pullAt = SystemClock.uptimeMillis(); pullFrom.set(shelfSelRect); rumble(Fx.CLICK); kick()
        ui.postDelayed({ pullG = null; playOrAsk(g); kick() }, 300)
    }

    private fun drawShelfRows(c: Canvas, gy: Float, cw: Float, ch: Float, x0: Float) {
        val bot = contentBottom()
        shelfNav.clear(); shelfSelRect.setEmpty()
        val cols = libCols(); val gap = libGap()
        for (row in lrows) {
            val ry = gy + 6 * u + row.y - libY - libStr
            if (ry > bot || ry + rh(row) < gy) continue
            if (row.header != null) {
                val (nm, n) = row.header.split('\u0000')
                bold.textSize = 15 * u; val tw = bold.measureText(nm)
                txt.textSize = 12 * u; val cwid = txt.measureText(n)
                val pw = tw + cwid + 40 * u
                rf.set(x0, ry + 5 * u, x0 + pw, ry + 31 * u)
                wood.shader = LinearGradient(0f, rf.top, 0f, rf.bottom, th(0xFFE0BC74.toInt(), 0xFF2E3340.toInt()), th(0xFF9C7433.toInt(), 0xFF22262F.toInt()), Shader.TileMode.CLAMP)
                c.drawRoundRect(rf, 7 * u, 7 * u, wood); wood.shader = null
                stroke.color = 0x55000000; stroke.strokeWidth = 1.2f * u; c.drawRoundRect(rf, 7 * u, 7 * u, stroke)
                bold.color = th(0xFF3B2410.toInt(), 0xFFFFFFFF.toInt()); c.drawText(nm, rf.left + 15 * u, rf.centerY() + 5.3f * u, bold); bold.color = Color.WHITE
                txt.color = th(0xB33B2410.toInt(), 0xB3FFFFFF.toInt()); c.drawText(n, rf.left + 15 * u + tw + 9 * u, rf.centerY() + 4.4f * u, txt); txt.color = Color.WHITE
                if (lib.map { shelfSys(it) }.distinct().size > 1) {
                    for (dir in intArrayOf(-1, 1)) {
                        val cxn = rf.right + 22 * u + (if (dir < 0) 0f else 30 * u)
                        val rr = RectF(cxn - 13 * u, ry + 4 * u, cxn + 13 * u, ry + 32 * u)
                        fill.color = 0x66000000; c.drawRoundRect(rr, 14 * u, 14 * u, fill)
                        chevron(c, rr.centerX() + (if (dir < 0) -1 else 1) * 1.5f * u, rr.centerY(), dir < 0); shelfNav.add(rr to dir)
                    }
                }
                continue
            }
            val base = ry + ch
            // the shelf: its top surface, the front edge catching the light, and the shadow it throws below
            wood.shader = LinearGradient(0f, base - 3 * u, 0f, base + 12 * u, th(0xFF5E4029.toInt(), 0xFF2C303B.toInt()), th(0xFF40281A.toInt(), 0xFF1D2028.toInt()), Shader.TileMode.CLAMP)
            c.drawRect(0f, base - 3 * u, W, base + 12 * u, wood)
            wood.shader = LinearGradient(0f, base + 12 * u, 0f, base + 22 * u, th(0xFFC09A62.toInt(), 0xFF4A5060.toInt()), th(0xFF7E5A33.toInt(), 0xFF2A2E38.toInt()), Shader.TileMode.CLAMP)
            c.drawRect(0f, base + 12 * u, W, base + 22 * u, wood)
            wood.shader = LinearGradient(0f, base + 22 * u, 0f, base + 36 * u, 0x80000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
            c.drawRect(0f, base + 22 * u, W, base + 36 * u, wood); wood.shader = null
            fill.color = 0x33FFFFFF; c.drawRect(0f, base + 12 * u, W, base + 13.2f * u, fill)
            // the boxes, the one you are on last (it comes forward over its neighbours)
            val order = (0 until row.count).sortedBy { if (row.start + it == libSel && zone != 2) 1 else 0 }
            for (k in order) {
                val i = row.start + k; val g = lib[i]
                val focused = i == libSel && zone != 2
                val x = x0 + k * (cw + gap); val cxm = x + cw / 2
                val lift = if (i == libSel) shelfLift else 0f
                val yaw = 0.26f * ((cxm - W / 2) / (W / 2)).coerceIn(-1f, 1f) * (1f - lift)       // boxes turn a little toward the middle, like a real shelf seen from the front
                val f = W * 0.8f; val half = cw / 2 * cos(yaw); val zr = cw / 2 * sin(yaw)
                val grow = 1f + 0.10f * lift
                val sR = f / (f + zr) * grow; val sL = f / (f - zr) * grow
                val xl = cxm - half * sL; val xr = cxm + half * sR
                val up = 7 * u * lift
                val ybL = base - (1f - sL) * ch * 0.10f - up; val ybR = base - (1f - sR) * ch * 0.10f - up
                // the shadow on the shelf (a lifted box throws a wider, fainter one)
                fill.color = Color.argb((90 - 40 * lift).toInt(), 0, 0, 0)
                rf.set(min(xl, xr) - 3 * u, base - 2 * u, max(xl, xr) + 8 * u + 6 * u * lift, base + 7 * u + 3 * u * lift); c.drawOval(rf, fill)
                src[0] = 0f; src[1] = 0f; src[2] = cw; src[3] = 0f; src[4] = cw; src[5] = ch; src[6] = 0f; src[7] = ch
                dst[0] = xl; dst[1] = ybL - ch * sL; dst[2] = xr; dst[3] = ybR - ch * sR; dst[4] = xr; dst[5] = ybR; dst[6] = xl; dst[7] = ybL
                mtx.setPolyToPoly(src, 0, dst, 0, 4)
                c.save(); c.concat(mtx); drawCard(c, g, cw, ch, 0f, focused); c.restore()
                if (focused) {
                    shelfSelRect.set(min(xl, xr), min(dst[1], dst[3]), max(xl, xr), max(ybL, ybR))
                    // its name on a small tag at the front of the shelf
                    semi.textSize = 12.5f * u; semi.textAlign = Paint.Align.CENTER
                    val nm = ellipsize(g.name, semi, cw * 1.6f); val tw = semi.measureText(nm) + 22 * u
                    rf.set(cxm - tw / 2, base + 14 * u, cxm + tw / 2, base + 31 * u)
                    fill.color = 0xE6140C07.toInt(); c.drawRoundRect(rf, 8.5f * u, 8.5f * u, fill)
                    semi.color = Color.WHITE; c.drawText(nm, cxm, rf.centerY() + 4.4f * u, semi); semi.textAlign = Paint.Align.LEFT
                }
            }
        }
    }
    // ------------------------------------------------------------ spines
    private val spineRects = ArrayList<Pair<RectF, Int>>()
    private val spineSelRect = RectF(); private val spineFrom = RectF(); private val spineCover = RectF()
    // ---------- the open case: a 3D view you can turn round, and the case opened up ----------
    private var freeView = false; private var fvYaw = 0.55f; private var fvPitch = -0.18f; private var fvV = 0f; private var fvAt = 0L; private var fvDrag = false
    private var openTarget = 0f; private var openAmt = 0f
    private val viewRect = RectF(); private val openRect = RectF(); private val doneRect = RectF()
    private var fvDownX = 0f; private var fvDownY = 0f; private var fvLastX = 0f; private var fvLastY = 0f; private var fvLastT = 0L
    private fun floatBtn(c: Canvas, r: RectF, badge: String, label: String, a: Int) {
        val bh = r.height()
        fill.color = Color.argb((a * 0.94f).toInt(), 0x1C, 0x1F, 0x27); c.drawRoundRect(r, bh / 2, bh / 2, fill)
        var tx = r.left + 15 * u
        if (padMode) {
            txt.textSize = 10 * u; val bw = max(bh * 0.62f, txt.measureText(badge) + 10 * u)
            rf.set(r.left + 6 * u, r.centerY() - bh * 0.31f, r.left + 6 * u + bw, r.centerY() + bh * 0.31f)
            fill.color = Color.argb(a, 255, 255, 255); c.drawRoundRect(rf, rf.height() / 2, rf.height() / 2, fill)
            txt.textAlign = Paint.Align.CENTER; txt.color = Color.argb(a, 0x10, 0x12, 0x18); c.drawText(badge, rf.centerX(), rf.centerY() + 3.6f * u, txt)
            tx = rf.right + 8 * u
        }
        txt.textSize = 13 * u; txt.textAlign = Paint.Align.LEFT; txt.color = Color.argb(a, 255, 255, 255); c.drawText(label, tx, r.centerY() + 4.5f * u, txt)
        txt.textAlign = Paint.Align.CENTER
    }
    private fun toggleFree() { freeView = !freeView; if (freeView) { openTarget = 0f; openAmt = 0f; fvYaw = 0.55f; fvPitch = -0.18f; fvV = 0f; fvAt = 0L; fvZoom = 1f; fvPanX = 0f; fvPanY = 0f; spineOpen?.let { Art.back(it) } }; tiltListen(freeView); rumble(Fx.CLICK); kick() }
    // the controller: the right stick turns it (looks around), the left stick zooms in and out, and once zoomed in the D-pad moves
    // the view up, down, left and right (zoomed out, the D-pad does nothing). All smooth, for as long as they're held
    private var fvSX = 0f; private var fvSY = 0f          // turning
    private var fvZV = 0f                                 // zooming (up: in)
    private var fvPX = 0f; private var fvPY = 0f          // moving the view (D-pad), -1..1
    private var fvZoom = 1f; private var fvPanX = 0f; private var fvPanY = 0f
    // tilting the phone tilts the case a little, as if you were holding it (the sticks / your finger do the big turns). It compares the
    // phone's position now with where it was (both ways the same, so it goes as far left as right), and that "where it was" slowly
    // catches up with you, so it settles back and never drifts off
    private var tiltY = 0f; private var tiltP = 0f; private var tiltAt = 0L; private var tiltOn = false
    private var tiltBase: FloatArray? = null          // the phone's resting position, as a quaternion (w, x, y, z)
    private val tiltSensor = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(ev: android.hardware.SensorEvent) {
            val t = ev.timestamp; val dt = if (tiltAt == 0L) 0f else ((t - tiltAt) / 1e9f).coerceIn(0f, 0.1f); tiltAt = t
            val q = FloatArray(4); android.hardware.SensorManager.getQuaternionFromVector(q, ev.values)
            val b = tiltBase ?: q.copyOf().also { tiltBase = it }
            // the turn from the resting position to now, in the phone's own axes: conj(base) * now
            val w = b[0] * q[0] + b[1] * q[1] + b[2] * q[2] + b[3] * q[3]
            val x = b[0] * q[1] - b[1] * q[0] - b[2] * q[3] + b[3] * q[2]
            val y = b[0] * q[2] + b[1] * q[3] - b[2] * q[0] - b[3] * q[1]
            val sg = if (w < 0f) -2f else 2f
            val ax = x * sg; val ay = y * sg          // radians about the phone's x (across) and y (along) axes
            @Suppress("DEPRECATION") val rot = display?.rotation ?: android.view.Surface.ROTATION_90
            val (wy, wp) = when (rot) { android.view.Surface.ROTATION_90 -> -ax to ay; android.view.Surface.ROTATION_270 -> ax to -ay; android.view.Surface.ROTATION_180 -> -ay to -ax; else -> ay to ax }
            tiltY = wy.coerceIn(-0.5f, 0.5f); tiltP = wp.coerceIn(-0.4f, 0.4f)
            // the resting position follows slowly (faster when you've gone past the limit, so it never gets stuck there)
            val over = abs(wy) > 0.5f || abs(wp) > 0.4f
            val k = (dt * (if (over) 3f else 0.7f)).coerceIn(0f, 1f)
            val dot = b[0] * q[0] + b[1] * q[1] + b[2] * q[2] + b[3] * q[3]; val s = if (dot < 0f) -1f else 1f
            for (i in 0 until 4) b[i] = b[i] + (q[i] * s - b[i]) * k
            val n = sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2] + b[3] * b[3]).takeIf { it > 0f } ?: 1f; for (i in 0 until 4) b[i] /= n
            if (freeView) postInvalidateOnAnimation()
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }
    private fun tiltListen(on: Boolean) {
        val sm = context.getSystemService(android.hardware.SensorManager::class.java) ?: return
        sm.unregisterListener(tiltSensor); tiltY = 0f; tiltP = 0f; tiltAt = 0L; tiltOn = false; tiltBase = null
        if (on && Prefs.p.getBoolean("caseTilt", true)) (sm.getDefaultSensor(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_ROTATION_VECTOR))
            ?.let { tiltOn = sm.registerListener(tiltSensor, it, android.hardware.SensorManager.SENSOR_DELAY_GAME) }
    }
    private fun toggleOpen() { openTarget = if (openTarget > 0f) 0f else 1f; rumble(Fx.CLICK); kick() }
    /** the whole case in 3D: front, back, spine, and the plastic top, bottom and open edge, turned by fvYaw / fvPitch, lit from the upper left */
    private fun drawFree(c: Canvas, g: Game, cs0: CaseSize, h2: Float, tt: Float) {
        val cs = tint(g, cs0)
        val now = SystemClock.uptimeMillis(); val dt = if (fvAt == 0L) 0f else ((now - fvAt) / 1000f).coerceAtMost(0.05f); fvAt = now
        if (!fvDrag) { fvYaw += fvV * dt; fvV *= exp(-dt * 2.6f); if (abs(fvV) < 0.03f) fvV = 0f }
        if (fvSX != 0f || fvSY != 0f) { fvV = 0f; fvYaw += fvSX * 2.6f * dt; fvPitch = (fvPitch - fvSY * 1.7f * dt).coerceIn(-1.1f, 1.1f) }
        if (fvZV != 0f) fvZoom = (fvZoom * exp(-fvZV * 1.4f * dt)).coerceIn(1f, 3.2f)          // (stick up is negative: up zooms in)
        val room = (fvZoom - 1f) * h2 * 0.55f          // how far the view may move: none at all when zoomed out
        if (fvZoom > 1.01f) { fvPanX = (fvPanX - fvPX * h2 * 0.9f * dt).coerceIn(-room * W / h2, room * W / h2); fvPanY = (fvPanY + fvPY * h2 * 0.9f * dt).coerceIn(-room, room) }          // (up moves the case up)
        else { fvPanX *= exp(-dt * 10f); fvPanY *= exp(-dt * 10f); if (abs(fvPanX) < 0.5f) fvPanX = 0f; if (abs(fvPanY) < 0.5f) fvPanY = 0f }
        if (fvV != 0f || fvDrag || fvSX != 0f || fvSY != 0f || fvZV != 0f || ((fvPX != 0f || fvPY != 0f) && fvZoom > 1.01f) || (fvZoom <= 1.01f && (fvPanX != 0f || fvPanY != 0f))) postInvalidateOnAnimation()
        val k = h2 * 0.86f / cs.h * fvZoom
        val hw = cs.w * k / 2; val hh = cs.h * k / 2; val hd = cs.d * k / 2
        val cx = W / 2 + fvPanX; val cyc = tt + h2 / 2 + fvPanY
        val yaw = fvYaw - tiltY; val pitch = (fvPitch - tiltP).coerceIn(-1.3f, 1.3f)          // (the phone's tilt on top of where you've turned it)
        val sy = sin(yaw); val cyw = cos(yaw); val sp = sin(pitch); val cp = cos(pitch)
        val f = hh * 7f
        val out = FloatArray(2)
        fun rot(x: Float, y: Float, z: Float): FloatArray { val x1 = x * cyw + z * sy; val z1 = -x * sy + z * cyw; val y2 = y * cp - z1 * sp; val z2 = y * sp + z1 * cp; return floatArrayOf(x1, y2, z2) }
        fun proj(x: Float, y: Float, z: Float): FloatArray { val r = rot(x, y, z); val s = f / (f - r[2]); return floatArrayOf(cx + r[0] * s, cyc - r[1] * s) }
        // the shadow under it
        softP.color = 0x66000000; softP.maskFilter = blurFor(18 * u); rf.set(cx - hw * 1.1f, cyc + hh * 0.92f, cx + hw * 1.1f, cyc + hh * 1.08f); c.drawOval(rf, softP)
        class Face(val pts: Array<FloatArray>, val nx: Float, val ny: Float, val nz: Float, val kind: Int)
        val faces = listOf(
            Face(arrayOf(floatArrayOf(-hw, hh, hd), floatArrayOf(hw, hh, hd), floatArrayOf(hw, -hh, hd), floatArrayOf(-hw, -hh, hd)), 0f, 0f, 1f, 0),      // front
            Face(arrayOf(floatArrayOf(hw, hh, -hd), floatArrayOf(-hw, hh, -hd), floatArrayOf(-hw, -hh, -hd), floatArrayOf(hw, -hh, -hd)), 0f, 0f, -1f, 1),  // back
            Face(arrayOf(floatArrayOf(-hw, hh, -hd), floatArrayOf(-hw, hh, hd), floatArrayOf(-hw, -hh, hd), floatArrayOf(-hw, -hh, -hd)), -1f, 0f, 0f, 2),  // spine
            Face(arrayOf(floatArrayOf(hw, hh, hd), floatArrayOf(hw, hh, -hd), floatArrayOf(hw, -hh, -hd), floatArrayOf(hw, -hh, hd)), 1f, 0f, 0f, 3),      // the open edge
            Face(arrayOf(floatArrayOf(-hw, hh, -hd), floatArrayOf(hw, hh, -hd), floatArrayOf(hw, hh, hd), floatArrayOf(-hw, hh, hd)), 0f, 1f, 0f, 3),      // top
            Face(arrayOf(floatArrayOf(-hw, -hh, hd), floatArrayOf(hw, -hh, hd), floatArrayOf(hw, -hh, -hd), floatArrayOf(-hw, -hh, -hd)), 0f, -1f, 0f, 3),  // bottom
        )
        for (fc in faces) {
            val n = rot(fc.nx, fc.ny, fc.nz); if (n[2] <= 0.01f) continue          // facing away
            val q = fc.pts.map { proj(it[0], it[1], it[2]) }
            val light = (0.55f + 0.45f * (n[2] * 0.75f - n[0] * 0.35f + n[1] * 0.3f)).coerceIn(0.35f, 1f)
            val fw = when (fc.kind) { 2 -> hd * 2; 0, 1 -> hw * 2; else -> 10f }; val fh = hh * 2
            srcQ[0] = 0f; srcQ[1] = 0f; srcQ[2] = fw; srcQ[3] = 0f; srcQ[4] = fw; srcQ[5] = fh; srcQ[6] = 0f; srcQ[7] = fh
            for (i in 0..3) { dstQ[i * 2] = q[i][0]; dstQ[i * 2 + 1] = q[i][1] }
            path.reset(); path.moveTo(q[0][0], q[0][1]); for (i in 1..3) path.lineTo(q[i][0], q[i][1]); path.close()
            when (fc.kind) {
                0, 1, 2 -> {
                    tmx.setPolyToPoly(srcQ, 0, dstQ, 0, 4); c.save(); c.concat(tmx)
                    when (fc.kind) { 0 -> drawCaseFront(c, g, cs, fw, fh); 1 -> drawCaseBack(c, g, cs, fw, fh); else -> drawSpine(c, g, 0f, 0f, fw, fh, cs.band, false) }
                    c.restore()
                }
                else -> { val pc = plastic(cs, shelfSys(g)); fill.color = pc[1]; c.drawPath(path, fill) }
            }
            fill.color = Color.argb((150 * (1f - light)).toInt(), 0, 0, 0); c.drawPath(path, fill)          // its share of the light
        }
        // how to use it
        txt.textSize = 12 * u; txt.textAlign = Paint.Align.CENTER; txt.color = 0xCCFFFFFF.toInt()
        c.drawText(if (padMode) "D-pad or stick to turn it   \u00B7   B to go back" else "Drag to turn it   \u00B7   tap Done to go back", W / 2, tt + h2 + 30 * u, txt)
        txt.textSize = 13 * u; val dw = txt.measureText("Done") + 30 * u + (if (padMode) 32 * u else 0f)
        doneRect.set(W / 2 - dw / 2, tt + h2 + 42 * u, W / 2 + dw / 2, tt + h2 + 72 * u); floatBtn(c, doneRect, "B", "Done", 255)
        txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
    }
    /** the back of the case: its plastic (the open edge now on the left), and the back of the printed sleeve, or the front softened and darkened when there is no back picture */
    private fun drawCaseBack(c: Canvas, g: Game, cs: CaseSize, w: Float, h: Float) {
        val fr = Cases.frame(shelfSys(g)); val k = h / cs.h
        val l = fr[2] * k; val t = fr[1] * k; val r = fr[0] * k; val b = fr[3] * k
        val rr = if (cs.plastic) 2.2f * u else 0.5f * u
        rf.set(0f, 0f, w, h); casePath.reset(); casePath.addRoundRect(rf, rr, rr, Path.Direction.CW); c.save(); c.clipPath(casePath)
        spineP.shader = LinearGradient(0f, 0f, 0f, h, plastic(cs, shelfSys(g)), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP); c.drawRect(rf, spineP); spineP.shader = null
        val iw = w - l - r; val ih = h - t - b
        val bk = Art.back(g)
        val src = bk ?: Art.tall(g) ?: Art.cover(g)
        if (src != null) {
            val kk = max(iw / src.width, ih / src.height)
            crop.setScale(kk, kk); crop.postTranslate(l + (iw - src.width * kk) / 2, t + (ih - src.height * kk) / 2)
            val sh = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
            art.shader = sh; rf.set(l, t, l + iw, t + ih); c.drawRect(rf, art); art.shader = null
            if (bk == null) { fill.color = 0xB0000000.toInt(); c.drawRect(rf, fill)          // no real back: the front, dimmed, with the name on it
                bold.textAlign = Paint.Align.CENTER; bold.color = Color.WHITE; bold.textSize = (iw * 0.08f).coerceAtMost(18 * u)
                c.drawText(ellipsize(g.name, bold, iw * 0.85f), l + iw / 2, t + ih * 0.5f, bold); bold.textAlign = Paint.Align.LEFT }
        } else { fill.color = cs.band; rf.set(l, t, l + iw, t + ih); c.drawRect(rf, fill) }
        c.restore()
    }
    private fun freeTouch(e: MotionEvent) {
        val now = SystemClock.uptimeMillis()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { fvDrag = true; fvV = 0f; fvDownX = e.x; fvDownY = e.y; fvLastX = e.x; fvLastY = e.y; fvLastT = now }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - fvLastX; val dy = e.y - fvLastY; val dtt = max(1L, now - fvLastT) / 1000f
                fvYaw += dx / (W * 0.22f); fvPitch = (fvPitch - dy / (H * 0.5f)).coerceIn(-1.1f, 1.1f)
                fvV = fvV * 0.4f + (dx / (W * 0.22f) / dtt) * 0.6f
                fvLastX = e.x; fvLastY = e.y; fvLastT = now; kick()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                fvDrag = false; fvAt = 0L
                if (now - fvLastT > 120) fvV = 0f
                if (hypot(e.x - fvDownX, e.y - fvDownY) < 10 * u && doneRect.contains(e.x, e.y)) { freeView = false; buzz() }
                kick()
            }
        }
    }
    private var spineCloseAt = 0L; private var spineCloseT = 1f          // putting the case back: when, and how far out it was
    /** B / a tap outside: the case goes back into its place on the shelf (the pull-out, in reverse) rather than vanishing */
    private fun closeSpine() {
        if (spineOpen == null || spinePlayAt != 0L || spineCloseAt != 0L) return
        spineCloseT = ((SystemClock.uptimeMillis() - spineAt) / (if (Prefs.libAngle) 950f else 650f)).coerceIn(0f, 1f)
        spineCloseAt = SystemClock.uptimeMillis(); rumble(Fx.CLICK); kick()
    }
    private val customRect = RectF(); private val raceRect = RectF()
    /** the open case's "Customize" button: its cover and spine, from everything found for it, or your own pictures */
    private fun openCustomize(g: Game) {
        if (visiting != null) { viewOnly(); return }
        val items = arrayListOf(
            Item("Choose cover", sub = "Every cover found for it", pick = { menus.clear(); act.openPicker(g, 0) }),
            Item("Choose spine", sub = "Every spine found for it: GameTDB, LaunchBox, The Cover Project, your folder, or the generated one", pick = { menus.clear(); act.openPicker(g, 2) }),
            Item("Cover from your photos", sub = "Any picture, then fit it", pick = { menus.clear(); act.pickImage(g, 0) }),
            Item("Spine from your photos", sub = "A spine picture you saved (from The Spine Archive, say)", pick = { menus.clear(); act.pickImage(g, 2) }),
        )
        val cols = intArrayOf(-1, 0, 0xFFD42A2A.toInt(), 0xFF1E1F22.toInt(), 0xFFF2F2F0.toInt(), 0xFF2F6DD0.toInt(), 0xFF009AC7.toInt(), 0xFF2E9E4F.toInt(), 0xFFF2C230.toInt(), 0xFFC9CED6.toInt())
        val names = arrayOf("Auto", "Usual for the console", "Red", "Black", "White", "Blue", "Cyan", "Green", "Yellow", "Clear")
        fun colStep(d: Int) { val i = cols.indexOf(Art.caseColorPref(g)).coerceAtLeast(0); Art.setCaseColor(g, cols[(i + d + cols.size) % cols.size]); kick() }
        if (Cases.of(shelfSys(g)).plastic) items.add(Item("Case colour", { names[cols.indexOf(Art.caseColorPref(g)).coerceAtLeast(0)] },
            sub = "Special editions come in other colours (New Super Mario Bros. Wii\u2019s case is red). Auto works it out from the real spine",
            left = { colStep(-1) }, right = { colStep(1) }, pick = { colStep(1) }))
        items.add(Item("Trim plastic ends", { if (Art.spineTrim(g)) "On" else "Off" }, sub = "For a spine picture that has the case\u2019s plastic top and bottom in it",
            left = { Art.setSpineTrim(g, !Art.spineTrim(g)); kick() }, right = { Art.setSpineTrim(g, !Art.spineTrim(g)); kick() }, pick = { Art.setSpineTrim(g, !Art.spineTrim(g)); kick() }))
        items.add(Item("Use the generated spine", sub = "Its own blurred cover art and title, instead of a found spine picture", pick = { val go = { toast("Spine changed"); Thread { Art.setSpineFrom(g, "generated:") }.start(); Unit }
            if (Prefs.p.getBoolean("customS:${g.id}", false)) confirm("Your own spine picture for ${g.name} is replaced and deleted", "Keeps your own spine picture", "use the generated spine") { go() } else { menus.clear(); go(); kick() } }))
        if (Art.hasMySpine(g)) items.add(Item("Reset the spine", sub = "Back to the one found for it", pick = { confirm("Your spine picture for ${g.name} is deleted", "Keeps the spine you picked or added", "reset the spine") { Art.clearMySpine(g); toast("Spine reset") } }))
        push(Menu("Customize \u2022 " + g.name, items))
    }
    private var spineClearT = 0.42f
    private var spineClear = false          // the case being pulled out has turned clear of the one in front of it
    private var spineOpen: Game? = null; private var spineAt = 0L; private var spinePlayAt = 0L       // spinePlayAt: the case is opening to start the game
    private val spineP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val spineOn get() = spineOpen != null && tab == 1 && Prefs.libShelf && Prefs.libSpines && gamePage == null          // (the race board over the case: the page has the controls; B goes back to the case)
    /** screen units per millimetre of case: every console's case is drawn at the same scale, so a Switch case really is smaller than a PS2 one */
    private fun mm() = if (spineScale > 0f) spineScale else 0.85f * u
    private fun spineColor(g: Game): Int {
        val base = Art.accent(g) ?: Color.HSVToColor(floatArrayOf((abs(g.name.hashCode()) % 360).toFloat(), 0.55f, 0.5f))
        val hsv = FloatArray(3); Color.colorToHSV(base, hsv); hsv[1] = hsv[1].coerceIn(0.35f, 0.9f); hsv[2] = hsv[2].coerceIn(0.28f, 0.7f)
        return Color.HSVToColor(hsv)
    }
    private fun mix(a: Int, b: Int, t: Float): Int = Color.argb(255,
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(), (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(), (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
    private fun drawSpine(c: Canvas, g: Game, x: Float, yy: Float, sw: Float, shh: Float, band: Int, focused: Boolean) {
        val sys = shelfSys(g); val cs = tint(g, Cases.of(sys))
        spineCard = !cs.plastic
        // the case's plastic: the same amount at the top and the bottom, a hair at the sides, around the printed label
        val fr0 = Cases.frame(sys); val kk0 = shh / cs.h          // the same plastic top and bottom as the front has, so the two line up exactly
        val rimT = if (cs.plastic) fr0[1] * kk0 else 0.9f * u
        val rimB = if (cs.plastic) fr0[3] * kk0 else rimT
        rf.set(x, yy, x + sw, yy + shh)
        // the plastic: shaded exactly like the front's (lighter at the top, darker at the bottom), so the two meet without a lighter block at either end
        spineP.shader = LinearGradient(0f, yy, 0f, yy + shh, plastic(cs, sys), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        spineShape.reset(); spineShape.addRoundRect(rf, spineRadii(), Path.Direction.CW); c.drawPath(spineShape, spineP); spineP.shader = null
        if (cs.plastic) { fill.color = 0x55FFFFFF; c.drawRect(x + 0.4f * u, yy + 0.5f * u, x + sw - 0.4f * u, yy + 1.2f * u, fill) }       // light catching the top edge
        // the real spine from GameTDB's wraparound art, when there is one: it already has its own plastic, logo and title
        Art.spine(g)?.let { sp ->
            // the case's plastic above and below, the same amount and colour as on the front, with the printed spine between: so spine and front read as one case
            val fr = Cases.frame(sys); val kk = shh / cs.h
            val tp = fr[1] * kk; val bt = fr[3] * kk
            rf.set(x, yy, x + sw, yy + shh)
            spineP.shader = LinearGradient(0f, yy, 0f, yy + shh, plastic(cs, sys), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            spineShape.reset(); spineShape.addRoundRect(rf, spineRadii(), Path.Direction.CW); c.drawPath(spineShape, spineP); spineP.shader = null
            if (sys == "steam") {
                // a PC box's spine (LaunchBox's): keep its game art, but not its "PC DVD" / Windows logo bands at the ends; ArmPlay's own Steam tab goes on top instead
                val tabH = max(5 * u, (shh - tp - bt) * 0.07f)
                srcR.set(0, (sp.height * 0.145f).toInt(), sp.width, (sp.height * 0.91f).toInt())          // (enough to clear the taller "PC DVD" headers too)
                rf.set(x, yy + tp + tabH, x + sw, yy + shh - bt); c.drawBitmap(sp, srcR, rf, spineBmp)
                steamTab(c, x, yy + tp, sw, tabH)
            } else {
                rf.set(x, yy + tp, x + sw, yy + shh - bt)
                c.drawBitmap(sp, null, rf, spineBmp)
            }
            val sd2 = 1.2f * u
            // (the printed spine is left at its own brightness: no shading over it)
            if (focused) { stroke.color = 0xFFFFFFFF.toInt(); stroke.strokeWidth = 1.4f * u; c.drawRect(x, yy, x + sw, yy + shh, stroke) }
            return
        }
        val y = yy + rimT; val sh = shh - rimT - rimB
        val side = if (sys == "wiiu" || sys == "android" || sys == "steam") 0f else if (cs.plastic) min(0.6f * u, sw * 0.08f) else 0.5f * u          // a Wii U's white label runs right to the spine's edges (no blue down the sides)
                // the label: the colour every game of that console shares, or one taken from the cover
        val body = cs.body ?: spineColor(g)
        rf.set(x + side, y, x + sw - side, y + sh)
        fill.color = body; c.drawRect(rf, fill)
        val lum = (0.299f * Color.red(body) + 0.587f * Color.green(body) + 0.114f * Color.blue(body)) / 255f
        var light = lum > 0.62f
        // Android: a front that is a picture on one flat colour (an app icon on its own background colour) gets a spine in exactly that colour
        val flat = if (g.system == "pc") 0xFF16204A.toInt()          // My PC: the deep blue of its cover, with its title like every other Android spine
                   else if (sys == "android") (Art.tall(g) ?: Art.cover(g))?.let { iconBack(g.id, it).first } else null
        if (flat != null) {
            fill.color = flat; c.drawRect(rf, fill)
            light = (0.299f * Color.red(flat) + 0.587f * Color.green(flat) + 0.114f * Color.blue(flat)) / 255f > 0.62f
        } else if (sys == "android" || sys == "steam") Art.spineBg(g)?.let { bg ->          // Android: the game's background art fills the label (a slice from its middle), darkened a little so the title reads
            val k = max(rf.width() / bg.width, rf.height() / bg.height)
            crop.setScale(k, k); crop.postTranslate(rf.centerX() - bg.width * k / 2, rf.centerY() - bg.height * k / 2)
            val bs = BitmapShader(bg, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); bs.setLocalMatrix(crop)
            art.shader = bs; c.drawRect(rf, art); art.shader = null
            fill.color = 0x73000000; c.drawRect(rf, fill)          // darker, so it sits back behind the title
            light = false
        }
        // plastic edge: a little light on the left, shade on the right (softer on a light label)
        spineP.shader = LinearGradient(x, 0f, x + sw, 0f,
            if (light) intArrayOf(0x00FFFFFF, 0x00FFFFFF, 0x00000000, 0x00000000) else intArrayOf(0x40FFFFFF, 0x00FFFFFF, 0x00000000, 0x00000000),
            floatArrayOf(0f, 0.3f, 0.6f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(rf, spineP); spineP.shader = null
        // a bar at the top where the console's logo goes (not Switch, Wii or Wii U: their label is plain)
        val bar = !(sys == "switch" || sys == "wii" || sys == "wiiu")
        val bh = max(5 * u, sh * 0.07f)
        if (bar) { fill.color = band; c.drawRect(x + side, y, x + sw - side, y + bh, fill) }
        if (sys == "steam") steamTab(c, x + side, y, sw - 2 * side, bh)
        if (sys == "android") {          // the green tab in the official Android green (#3DDC84), with a small white phone mark
            fill.color = 0xFF3DDC84.toInt(); c.drawRect(x + side, y, x + sw - side, y + bh, fill)
            val ph = bh * 0.62f; val pw = min((sw - 2 * side) * 0.42f, ph * 0.58f); val cx = x + sw / 2; val cy = y + bh / 2
            stroke.color = Color.WHITE; stroke.strokeWidth = max(0.6f * u, pw * 0.14f)
            rf.set(cx - pw / 2, cy - ph / 2, cx + pw / 2, cy + ph / 2); c.drawRoundRect(rf, pw * 0.22f, pw * 0.22f, stroke)
            fill.color = Color.WHITE; c.drawCircle(cx, cy + ph * 0.32f, pw * 0.09f, fill)
        }
        var wiiuPad = 0f
        if (sys == "wiiu") {
            val blue = 0xFF009AC7.toInt()
            // where the paper insert starts and ends: a faint seam across the bare plastic
            fill.color = 0x30000000; c.drawRect(x, y - 0.35f * u, x + sw, y, fill); c.drawRect(x, y + sh, x + sw, y + sh + 0.35f * u, fill)
            // the insert's blue header: down to 6.2% of the case's height at both edges, its bottom crowning up only very gently (1.2%) in the middle
            val hh0 = shh
            spineBand.reset(); spineBand.moveTo(x, y); spineBand.lineTo(x + sw, y); spineBand.lineTo(x + sw, yy + 0.053f * hh0)
            spineBand.cubicTo(x + 0.75f * sw, yy + 0.041f * hh0, x + 0.25f * sw, yy + 0.041f * hh0, x, yy + 0.053f * hh0); spineBand.close()
            c.save(); c.clipRect(x, y, x + sw, y + sh); fill.color = 0xFF2BA9DD.toInt(); c.drawPath(spineBand, fill); c.restore()          // the printed blue: a little lighter than the plastic, like the front's header
            wiiuPad = yy + 0.053f * shh + sw * 0.6f - y          // no logo: the title starts just below the blue
        }
        // a shine down the case, like the glossy plastic in the photos
        if (sys == "switch") { fill.color = 0x22FFFFFF; c.drawRect(x + sw * 0.18f, y + sh * 0.04f, x + sw * 0.34f, y + sh * 0.96f, fill) }
        val ts = (sw * (if (sys == "switch") 0.5f else 0.56f)).coerceIn(4.2f * u, 15 * u)
        val pad = when (sys) { "switch" -> sh * 0.13f; "wii" -> sh * 0.09f; "wiiu" -> wiiuPad; else -> bh + 4 * u }      // room where a logo would be
        val avail = sh - pad - 5 * u
        semi.textSize = ts; semi.textAlign = Paint.Align.LEFT; semi.color = if (sys == "switch") Color.WHITE else if (sys == "wiiu") 0xFF3A3A3A.toInt() else if (light) 0xFF22201D.toInt() else Color.WHITE
        val title = if (sys == "switch") g.name.uppercase() else g.name
        val nm = ellipsize(title, semi, avail)
        c.save(); c.translate(x + sw / 2 - ts * 0.34f, y + pad); c.rotate(90f); c.drawText(nm, 0f, 0f, semi); c.restore()
        semi.color = Color.WHITE
        if (focused) { stroke.color = if (light) 0xFFFFB020.toInt() else 0xFFFFFFFF.toInt(); stroke.strokeWidth = 1.4f * u; c.drawRect(x, yy, x + sw, yy + shh, stroke) }
    }
    private val spineBmp = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    // the angled view, after the photo of cases held in a hand: each case turned about 23 degrees (mostly sideways), drawn with almost no perspective (a long-lens look: the far edge only a hair shorter), the next case overlapping most of the front
    private val ANG_TH = 0.663f                         // 38 degrees: the same for every case: the spine 38 degrees off the screen, the front 52 (turned the other way)
    private val ANG_C = cos(ANG_TH); private val ANG_S = sin(ANG_TH)
    private val shadowP = Path(); private val spineBand = Path(); private val caseOutline = Path()
    private val softP = Paint(Paint.ANTI_ALIAS_FLAG); private var blurR = -1f; private var blurF: BlurMaskFilter? = null
    private fun blurFor(r: Float): BlurMaskFilter { if (r != blurR || blurF == null) { blurR = r; blurF = BlurMaskFilter(r, BlurMaskFilter.Blur.NORMAL) }; return blurF!! }
    private val dimP = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP) }
    /** a soft oval of shade lying along the edge (x0,y0)-(x1,y1): darkest in the middle, fading smoothly to nothing all round */
    private fun softShadow(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, thick: Float, alpha: Int) {
        val len = hypot(x1 - x0, y1 - y0); if (len < 1f) return
        val r = len / 2f + thick
        c.save(); c.translate((x0 + x1) / 2f, (y0 + y1) / 2f); c.rotate(Math.toDegrees(atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())).toFloat()); c.scale(1f, thick / r)
        spineP.shader = RadialGradient(0f, 0f, r, intArrayOf(Color.argb(alpha, 0, 0, 0), Color.argb(alpha * 2 / 3, 0, 0, 0), 0x00000000), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(0f, 0f, r, spineP); spineP.shader = null
        c.restore()
    }
    private val tmx = Matrix(); private val srcQ = FloatArray(8); private val dstQ = FloatArray(8)
    /** a case turned by `th` (0: spine towards you, 90 degrees: front towards you), scaled by s, its top-left at x, y. One shared horizon (yh, the same for every case on the shelf) makes the far edges
        converge towards it, so all the cases agree about where the eye is. */
    private fun drawCaseTurned(c: Canvas, g: Game, cs: CaseSize, x: Float, y: Float, th: Float, s: Float, sw0: Float, sh0: Float, fw0: Float, yh: Float, ground: Boolean = false, shadowDy: Float = 0f, groundA: Float = 1f) {
        val cosT = cos(th); val sinT = sin(th)
        val spW = sw0 * cosT * s; val frW = fw0 * sinT * s; val hh = sh0 * s
        // real perspective: one camera for the whole shelf, centred on the screen (x) and on the horizon yh (y). The hinge edge, where the spine meets the front, sits at z = 0 and is drawn
        // at full height; the spine's far edge and the front's far edge lie further back (z > 0), so their tops and bottoms converge to the horizon.
        //   screenX = cx + (X - cx) * f / (f + z)      screenY = yh + (Y - yh) * f / (f + z)
        val f = 1500f * u; val camX = W / 2f
        val hx = x + spW                                          // the hinge edge's x on screen
        val zS = sw0 * sinT * s; val zF = fw0 * cosT * s          // how far back each far edge lies (the two faces are 90 degrees apart)
        val kS = f / (f + zS); val kF = f / (f + zF)
        val sX = camX + (x - camX) * kS; val fX = camX + (hx + frW - camX) * kF
        val sT = yh + (y - yh) * kS; val sB = yh + (y + hh - yh) * kS
        val fT = yh + (y - yh) * kF; val fB = yh + (y + hh - yh) * kF
        caseOutline.reset(); caseOutline.moveTo(sX, sT); caseOutline.lineTo(hx, y); caseOutline.lineTo(fX, fT); caseOutline.lineTo(fX, fB); caseOutline.lineTo(hx, y + hh); caseOutline.lineTo(sX, sB); caseOutline.close()
        if (ground && spW > 0.5f && frW > 0.5f) {
            // soft contact shadow where the case rests on the shelf: smooth radial-gradient ovals along each bottom edge (no stepped strips, so no pixelation), a little bigger and fainter under a propped-up case
            val dy = shadowDy + 1.2f * u; val th2 = (if (shadowDy > 0f) 7f else 4.5f) * u; val al = ((if (shadowDy > 0f) 0x58 else 0x78) * groundA).toInt()          // (groundA: fading, as a case leaves the shelf or settles back on it)
            softShadow(c, sX, sB + dy, hx, y + hh + dy, th2, al); softShadow(c, hx, y + hh + dy, fX, fB + dy, th2, al)
        }
        if (spW > 0.5f) {
            srcQ[0] = 0f; srcQ[1] = 0f; srcQ[2] = sw0; srcQ[3] = 0f; srcQ[4] = sw0; srcQ[5] = sh0; srcQ[6] = 0f; srcQ[7] = sh0
            dstQ[0] = sX; dstQ[1] = sT; dstQ[2] = hx; dstQ[3] = y; dstQ[4] = hx; dstQ[5] = y + hh; dstQ[6] = sX; dstQ[7] = sB
            tmx.setPolyToPoly(srcQ, 0, dstQ, 0, 4)
            c.save(); c.concat(tmx); spineSeam = true; drawSpine(c, g, 0f, 0f, sw0, sh0, cs.band, false)
            rf.set(0f, 0f, sw0, sh0); spineShape.reset(); spineShape.addRoundRect(rf, spineRadii(), Path.Direction.CW)
            spineSeam = false; c.restore()
        }
        if (frW > 0.5f) {
            srcQ[0] = 0f; srcQ[1] = 0f; srcQ[2] = fw0; srcQ[3] = 0f; srcQ[4] = fw0; srcQ[5] = sh0; srcQ[6] = 0f; srcQ[7] = sh0
            dstQ[0] = hx; dstQ[1] = y; dstQ[2] = fX; dstQ[3] = fT; dstQ[4] = fX; dstQ[5] = fB; dstQ[6] = hx; dstQ[7] = y + hh
            tmx.setPolyToPoly(srcQ, 0, dstQ, 0, 4)
            c.save(); c.concat(tmx)
            // a very faint scrim over the angled face (0.06), easing off as it turns to face you
            val sc = ((1f - sinT) / (1f - sin(ANG_TH))).coerceIn(0f, 1f)
            caseLeft = sinT * sinT; caseShade = (15 * sc).toInt(); drawCaseFront(c, g, cs, fw0, sh0); caseLeft = 1f; caseShade = 0
            c.restore()
        }
        // a thin specular line right along the corner where the spine meets the front (on the shelf only: while a case is being pulled out it would flash as a bright line)
        if (ground && spW > 0.5f && frW > 0.5f) {          // (it fades in and out with groundA, as the case lifts off or settles back)
            val cx2 = x + spW; val hl = Color.argb((0x38 * groundA).toInt(), 255, 255, 255)
            spineP.shader = LinearGradient(0f, y, 0f, y + hh, intArrayOf(0x00FFFFFF, hl, hl, 0x00FFFFFF), floatArrayOf(0f, 0.12f, 0.88f, 1f), Shader.TileMode.CLAMP)
            rf.set(cx2 - 0.5f * u, y, cx2 + 0.5f * u, y + hh); c.drawRect(rf, spineP); spineP.shader = null
        }
    }
    /** the outline of a case standing on the angled shelf at x (not propped up), with drawCaseTurned's own perspective */
    private val shelfPath = Path(); private val shelfSpine = Path(); private val shelfMx = Matrix()
    private val reDim = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP) }
    private fun shelfOutline(g: Game, x: Float): Path {
        val cs = Cases.of(shelfSys(g)); val sw0 = cs.d * mm(); val sh0 = cs.h * mm(); val fw0 = cs.w * mm()
        val y = spineBaseY() - sh0; val yh = spineBaseY() - 127f * mm()
        val cosT = cos(ANG_TH); val sinT = sin(ANG_TH); val f = 1500f * u; val camX = W / 2f
        val hx = x + sw0 * cosT; val frW = fw0 * sinT
        val kS = f / (f + sw0 * sinT); val kF = f / (f + fw0 * cosT)
        val sX = camX + (x - camX) * kS; val fX = camX + (hx + frW - camX) * kF
        // the spine as drawCaseTurned draws it: its own rounded rectangle (round on the outer corners) through the same perspective, so the
        // cut-away matches it to the pixel (a square corner here left a dark nick where the spine's corner is rounded)
        val sT = yh + (y - yh) * kS; val sB = yh + (y + sh0 - yh) * kS
        srcQ[0] = 0f; srcQ[1] = 0f; srcQ[2] = sw0; srcQ[3] = 0f; srcQ[4] = sw0; srcQ[5] = sh0; srcQ[6] = 0f; srcQ[7] = sh0
        dstQ[0] = sX; dstQ[1] = sT; dstQ[2] = hx; dstQ[3] = y; dstQ[4] = hx; dstQ[5] = y + sh0; dstQ[6] = sX; dstQ[7] = sB
        shelfMx.setPolyToPoly(srcQ, 0, dstQ, 0, 4)
        val r = if (cs.plastic) 2.2f * u else 0.5f * u
        rf.set(0f, 0f, sw0, sh0); shelfSpine.reset(); shelfSpine.addRoundRect(rf, floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r), Path.Direction.CW); shelfSpine.transform(shelfMx)
        // and the front, as drawCaseFront cuts it: its own rounded rectangle (the far corners round, the hinge side a little, as caseLeft has
        // it at this angle), through the front's perspective. (Square corners here left a dark chip at the top of the far edge)
        srcQ[0] = 0f; srcQ[1] = 0f; srcQ[2] = fw0; srcQ[3] = 0f; srcQ[4] = fw0; srcQ[5] = sh0; srcQ[6] = 0f; srcQ[7] = sh0
        dstQ[0] = hx; dstQ[1] = y; dstQ[2] = fX; dstQ[3] = yh + (y - yh) * kF; dstQ[4] = fX; dstQ[5] = yh + (y + sh0 - yh) * kF; dstQ[6] = hx; dstQ[7] = y + sh0
        shelfMx.setPolyToPoly(srcQ, 0, dstQ, 0, 4)
        val rr = if (cs.plastic) 2.2f * u else 0.5f * u; val rl = if (cs.plastic) 2.2f * u * sinT * sinT else 0.5f * u
        rf.set(-0.6f, 0f, fw0, sh0); shelfPath.reset(); shelfPath.addRoundRect(rf, floatArrayOf(rl, rl, rr, rr, rr, rr, rl, rl), Path.Direction.CW); shelfPath.transform(shelfMx)
        shelfPath.op(shelfSpine, Path.Op.UNION)
        return shelfPath
    }
    private fun drawAngled(c: Canvas, g: Game, x: Float, y: Float, focused: Boolean) {
        val cs = Cases.of(shelfSys(g)); val sw0 = cs.d * mm(); val sh0 = cs.h * mm(); val fw0 = cs.w * mm()
        // the shadow this case throws on the one behind it (the one to its left): soft, a little longer for the propped-up one
        val sl = 9 * u          // narrow (8-10), faint (0.16) at the edge and gone by the end; it is drawn before this case, so it falls only on the cover behind, never on a spine in front
        spineP.shader = LinearGradient(x - sl, 0f, x, 0f, 0x00000000, 0x29000000, Shader.TileMode.CLAMP)
        rf.set(x - sl, y + 1.5f * u, x, y + sh0); c.drawRect(rf, spineP); spineP.shader = null
        // the camera looks from the top third of the tallest case, the same for all, so the bottom edges stay close to the shelf
        drawCaseTurned(c, g, cs, x, y, ANG_TH, 1f, sw0, sh0, fw0, spineBaseY() - 127f * mm(), true, max(0f, spineBaseY() - (y + sh0)))
        // the one you are on: a light mark on the shelf under it
        if (focused) { fill.color = 0xFFFFFFFF.toInt(); c.drawRoundRect(x, spineBaseY() + 2.5f * u, x + sw0 * ANG_C * 3f, spineBaseY() + 4.5f * u, 1f * u, 1f * u, fill) }
    }
    private var spineScale = 0f
    private var spineXs = FloatArray(0); private var spineWs = FloatArray(0)
    private class Sec(val name: String, val n: Int, val x: Float, val w: Float, val first: Int)
    private var secs: List<Sec> = emptyList()
    private val spinePills = ArrayList<Pair<RectF, Int>>()
    private fun spineBaseY() = contentBottom() - 64 * u
    private fun pillW(name: String, n: Int): Float { bold.textSize = 14 * u; txt.textSize = 12 * u; return bold.measureText(name) + txt.measureText("$n") + 40 * u }
    /** one long shelf: every game side by side, a section per console, the cases scaled up so the tallest one fills the screen's height */
    private fun layoutSpines() {
        var maxH = 120f; for (g in lib) maxH = max(maxH, Cases.of(shelfSys(g)).h)
        val room = spineBaseY() - (contentTop() + libHeaderH()) - 34 * u
        spineScale = (room / maxH).coerceIn(0.4f * u, 1.7f * u)
        val out = ArrayList<LRow>(); val sl = ArrayList<Sec>()
        spineXs = FloatArray(lib.size); spineWs = FloatArray(lib.size)
        var x = libSide(); var i = 0
        while (i < lib.size) {
            val sys = shelfSys(lib[i]); var e = i; if (combined()) e = lib.size else while (e < lib.size && shelfSys(lib[e]) == sys) e++
            val x0 = x
            for (k in i until e) {
                val cz = Cases.of(shelfSys(lib[k]))
                val w = if (Prefs.libAngle) cz.d * mm() * ANG_C * 3f else cz.d * mm()      // angled: the spine and a slice of the front twice its width (the next case hides the rest), so a thin case stays thin
                spineXs[k] = x; spineWs[k] = w; x += w + 0.7f * u
            }
            if (Prefs.libAngle) { val cz = Cases.of(shelfSys(lib[e - 1])); x += max(0f, cz.w * mm() * ANG_S - cz.d * mm() * ANG_C * 2f) }         // the last case's whole front has room
            val name = if (combined()) SORTS[curSort()] else (Systems.byId(sys)?.name ?: sys)
            val end = max(x, x0 + pillW(name, e - i))              // a short console still leaves room for its name
            out.add(LRow(x0, null, i, e - i, end - x0)); sl.add(Sec(name, e - i, x0, end - x0, i))
            x = end + 22 * u; i = e
        }
        lrows = out; secs = sl; libTotalH = x - 22 * u + libSide()
        for (i in lib.indices.sortedBy { abs(it - libSel) }) { Art.spine(lib[i]); if (abs(i - libSel) < 40) Art.tall(lib[i]) }         // real spines load in the background, nearest the selection first
    }
    private fun drawSpineStrip(c: Canvas, gy: Float) {
        if (spineXs.size != lib.size) { layoutSpines(); clampLib() }
        val bot = contentBottom(); val base = spineBaseY()
        // the back of the shelf: a darker recessed plane going back from where the cases stand, meeting the lighter top surface
        wood.shader = LinearGradient(0f, base - 30 * u, 0f, base - 3 * u, 0x00000000, 0x77000000, Shader.TileMode.CLAMP)
        c.drawRect(0f, base - 30 * u, W, base - 3 * u, wood); wood.shader = null
        fill.color = 0x55000000; c.drawRect(0f, base - 4.5f * u, W, base - 3 * u, fill)          // the dark seam where the back plane meets the shelf
        // the shelf, running the whole way across
        wood.shader = LinearGradient(0f, base - 3 * u, 0f, base + 12 * u, th(0xFF4A3220.toInt(), 0xFF262A34.toInt()), th(0xFF6A4A2E.toInt(), 0xFF30343F.toInt()), Shader.TileMode.CLAMP)
        c.drawRect(0f, base - 3 * u, W, base + 12 * u, wood)
        wood.shader = LinearGradient(0f, base + 12 * u, 0f, base + 22 * u, th(0xFFC09A62.toInt(), 0xFF4A5060.toInt()), th(0xFF7E5A33.toInt(), 0xFF2A2E38.toInt()), Shader.TileMode.CLAMP)
        c.drawRect(0f, base + 12 * u, W, base + 22 * u, wood)
        wood.shader = LinearGradient(0f, base + 22 * u, 0f, base + 36 * u, 0x80000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
        c.drawRect(0f, base + 22 * u, W, base + 36 * u, wood); wood.shader = null
        fill.color = 0x33FFFFFF; c.drawRect(0f, base + 12 * u, W, base + 13.2f * u, fill)
        spineRects.clear(); spinePills.clear()
        val mmu = mm()
        for (k in (libSel - 14)..(libSel + 14)) if (k in lib.indices) Art.tall(lib[k])       // the fronts near the selection are ready before a case is pulled out
        for (pass in 0..1) for (k in lib.indices) {
            val sx = spineXs[k] - libY
            if (sx > W + 20 * u) break
            // skip only cases wholly off the left edge: an angled case reaches well past its slot (its front runs on under the next one), so measure all of it
            val reach = if (Prefs.libAngle) Cases.of(shelfSys(lib[k])).let { z -> max(spineWs[k], (z.d * ANG_C + z.w * ANG_S) * mm()) } else spineWs[k]
            if (sx + reach < -20 * u) continue
            val focused = k == libSel && zone != 2
            if (Prefs.libAngle) { if (pass == 1) continue } else if ((pass == 1) != focused) continue      // angled: the selected case stays in its place in the line (only lifted a little), never over its neighbours
            val cs = Cases.of(shelfSys(lib[k])); val sw = spineWs[k]; val sh = cs.h * mmu
            val lift = if (k == libSel) (if (Prefs.libAngle) 6 else 10) * u * shelfLift else 0f          // angled: the one you are on is propped up a little, still in line with the others
            val top = base - sh - lift
            if (focused && !Prefs.libAngle) { fill.color = 0x4D000000; c.drawRect(sx + sw, top + 3 * u, sx + sw + 3 * u, base, fill) }
            if (Prefs.libAngle) { if (spineOpen?.id != lib[k].id) drawAngled(c, lib[k], sx, top, focused) } else drawSpine(c, lib[k], sx, top, sw, sh, cs.band, focused)
            spineRects.add(RectF(sx, top, sx + sw, base) to k)
            if (focused) {
                if (spineOpen == null) spineSelRect.set(sx, top, sx + sw, base)
                semi.textSize = 13 * u; semi.textAlign = Paint.Align.CENTER
                val nm = ellipsize(lib[k].name, semi, W * 0.7f); val tw = semi.measureText(nm) + 24 * u
                rf.set(W / 2 - tw / 2, gy + 4 * u, W / 2 + tw / 2, gy + 22 * u)
                fill.color = 0xE6140C07.toInt(); c.drawRoundRect(rf, 9 * u, 9 * u, fill)
                semi.color = Color.WHITE; c.drawText(nm, W / 2, rf.centerY() + 4.5f * u, semi); semi.textAlign = Paint.Align.LEFT
            }
        }
        // each console's name on the front of the shelf; it stays in view while you are inside that console
        for (sec in secs) {
            val sxp = sec.x - libY; val sxe = sec.x + sec.w - libY
            if (sxe < 0f || sxp > W) continue
            val pw = pillW(sec.name, sec.n)
            val px = max(sxp, 6 * u).coerceAtMost(sxe - pw)
            rf.set(px, base + 25 * u, px + pw, base + 47 * u)
            wood.shader = LinearGradient(0f, rf.top, 0f, rf.bottom, th(0xFFE0BC74.toInt(), 0xFF2E3340.toInt()), th(0xFF9C7433.toInt(), 0xFF22262F.toInt()), Shader.TileMode.CLAMP)
            c.drawRoundRect(rf, 7 * u, 7 * u, wood); wood.shader = null
            stroke.color = 0x55000000; stroke.strokeWidth = 1.2f * u; c.drawRoundRect(rf, 7 * u, 7 * u, stroke)
            bold.textSize = 14 * u; bold.color = th(0xFF3B2410.toInt(), 0xFFFFFFFF.toInt()); c.drawText(sec.name, rf.left + 14 * u, rf.centerY() + 5 * u, bold); bold.color = Color.WHITE
            txt.textSize = 12 * u; txt.color = th(0xB33B2410.toInt(), 0xB3FFFFFF.toInt()); c.drawText("${sec.n}", rf.left + 14 * u + bold.measureText(sec.name) + 9 * u, rf.centerY() + 4.2f * u, txt); txt.color = Color.WHITE
            spinePills.add(RectF(rf) to sec.first)
        }
    }
    private val CARTS = setOf("switch", "ds", "3ds", "vita", "gba", "gbc", "gb", "nes", "snes", "n64")
    /** the disc: silver with a rainbow sheen, the game's colour on its label, a hub and a hole. It spins by `deg`. */
    private fun drawDisc(c: Canvas, cx: Float, cy: Float, r: Float, g: Game, cs: CaseSize, deg: Float) {
        Art.disc(g)?.let { bm ->               // the real disc picture, when there is one
            c.save(); c.rotate(deg, cx, cy); rf.set(cx - r, cy - r, cx + r, cy + r); c.drawBitmap(bm, null, rf, spineBmp); c.restore()
            fill.color = 0x2AFFFFFF; rf.set(cx - r * 0.9f, cy - r * 0.78f, cx - r * 0.2f, cy - r * 0.62f); c.drawOval(rf, fill)
            return
        }
        c.save(); c.rotate(deg, cx, cy)
        spineP.shader = SweepGradient(cx, cy, intArrayOf(0xFFE9EDF1.toInt(), 0xFFB3BBC5.toInt(), 0xFFF6F8FA.toInt(), 0xFF98A4B2.toInt(), 0xFFEFF2F5.toInt(), 0xFFAEB7C2.toInt(), 0xFFE9EDF1.toInt()), null)
        c.drawCircle(cx, cy, r, spineP)
        spineP.shader = SweepGradient(cx, cy, intArrayOf(0x00FFFFFF, 0x33FF5C5C, 0x3340FFB0, 0x334C8DFF, 0x00FFFFFF, 0x33FFD24C, 0x00FFFFFF), null)
        c.drawCircle(cx, cy, r, spineP); spineP.shader = null
        val lab = mix(Art.accent(g) ?: cs.band, Color.BLACK, 0.15f)
        fill.color = lab; c.drawCircle(cx, cy, r * 0.62f, fill)
        fill.color = 0x30FFFFFF; c.drawCircle(cx, cy, r * 0.62f * 0.82f, fill)
        fill.color = 0xFFD5DAE0.toInt(); c.drawCircle(cx, cy, r * 0.27f, fill)
        fill.color = 0xFF16181C.toInt(); c.drawCircle(cx, cy, r * 0.11f, fill)
        c.restore()
        stroke.color = 0x66000000; stroke.strokeWidth = 0.8f * u; c.drawCircle(cx, cy, r, stroke)
        fill.color = 0x2AFFFFFF; rf.set(cx - r * 0.9f, cy - r * 0.78f, cx - r * 0.2f, cy - r * 0.62f); c.drawOval(rf, fill)     // a glint that stays put while the disc turns
    }
    /** a cartridge or game card: dark plastic, the game's colour on its label, a notch and the contacts */
    private fun drawCart(c: Canvas, cx: Float, cy: Float, ch: Float, g: Game, cs: CaseSize) {
        Art.disc(g)?.let { bm ->               // the real card picture, when there is one
            val ww = ch * bm.width / bm.height; rf.set(cx - ww / 2, cy - ch / 2, cx + ww / 2, cy + ch / 2); c.drawBitmap(bm, null, rf, spineBmp); return
        }
        val cw = ch * (if (g.system == "switch") 0.68f else if (g.system == "ds" || g.system == "3ds") 0.95f else 0.82f)
        rf.set(cx - cw / 2, cy - ch / 2, cx + cw / 2, cy + ch / 2)
        fill.color = 0xFF2E3138.toInt(); c.drawRoundRect(rf, cw * 0.07f, cw * 0.07f, fill)
        fill.color = mix(Art.accent(g) ?: cs.band, Color.BLACK, 0.1f)
        rf.set(cx - cw * 0.40f, cy - ch * 0.40f, cx + cw * 0.40f, cy + ch * 0.12f); c.drawRoundRect(rf, cw * 0.04f, cw * 0.04f, fill)
        fill.color = 0x28FFFFFF; rf.set(cx - cw * 0.36f, cy - ch * 0.37f, cx - cw * 0.1f, cy + ch * 0.09f); c.drawRect(rf, fill)
        fill.color = 0xFFC9A64E.toInt()
        for (k in 0 until 6) { val x = cx - cw * 0.36f + k * cw * 0.144f; c.drawRect(x, cy + ch * 0.36f, x + cw * 0.08f, cy + ch * 0.48f, fill) }       // the gold contacts
        fill.color = 0xFF16181C.toInt(); path.reset(); path.moveTo(cx + cw / 2 - cw * 0.16f, cy - ch / 2); path.lineTo(cx + cw / 2, cy - ch / 2); path.lineTo(cx + cw / 2, cy - ch / 2 + cw * 0.16f); path.close(); c.drawPath(path, fill)
    }
    /** play was chosen: the front swings open like a book, the disc (or card) is inside, and the picture zooms into it */
    /** the front of a case, filling the case's real shape: GameTDB / box-scan art is the whole front (plastic, logo and all), so it is drawn as the case itself, not framed inside one */
    private val casePath = Path(); private val casePath2 = Path(); private val spineShape = Path()
    private var spineSeam = false          // a spine drawn up against its front (turning, angled): the corners at the join stay square
    private val srcR = Rect()
    /** the Steam tab at the top of a Steam game's spine: Steam's dark blue, with a small white game-controller mark (ArmPlay's own: not Valve's logo) */
    /** the PC tab at the top of every PC game's spine (Steam, Epic, Xbox...): dark blue, with a big white "PC" */
    private fun steamTab(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        fill.color = 0xFF1B2838.toInt(); c.drawRect(x, y, x + w, y + h, fill)
        bold.textAlign = Paint.Align.CENTER; bold.color = Color.WHITE
        bold.textSize = 100f; val tw = bold.measureText("PC")
        bold.textSize = min(100f * (w * 0.62f) / tw, h * 0.56f)          // a little smaller...
        bold.isFakeBoldText = true                                        // ...and heavier
        c.drawText("PC", x + w / 2, y + h / 2 + bold.textSize * 0.36f, bold)
        bold.isFakeBoldText = false; bold.textAlign = Paint.Align.LEFT
    }
    /** clear plastic cases (PS3, PSP, Switch, CD jewel cases): their plastic is see-through, so what's behind shows faintly through it (the PS3's big top bar reads as smoked plastic, not a white block) */
    private val CLEAR = setOf("ps3", "psp", "switch", "psx", "dc", "saturn", "segacd")
    private fun plastic(cs: CaseSize, sys: String): IntArray {
        val a = intArrayOf(mix(cs.rim, Color.WHITE, 0.25f), cs.rim, mix(cs.rim, Color.BLACK, 0.12f))
        return if (sys in CLEAR) intArrayOf((a[0] and 0x00FFFFFF) or 0xD8000000.toInt(), (a[1] and 0x00FFFFFF) or 0xC4000000.toInt(), (a[2] and 0x00FFFFFF) or 0xD0000000.toInt()) else a          // frosted: mostly the plastic's colour, only a hint of what's behind
    }
    private var spineCard = false          // the spine being drawn is a cardboard box's: square-cut corners
    private fun spineRadii(): FloatArray { val r = if (spineCard) 0.5f * u else 2.2f * u; val q = if (spineSeam) 0f else r; return floatArrayOf(r, r, q, q, q, q, r, r) }
    private var caseShade = 0          // darkening of the front while it is still turning towards you (drawn inside the case's shape, so the corners stay clean)
    private var caseLeft = 1f          // how round the front's left corners are: they close up against the spine while the case turns, then open out
    private val backCache = HashMap<String, Triple<Bitmap, Int?, Bitmap?>>()
    /** what goes behind a small / square picture on a case front: its edge colour when that is solid (first), otherwise a heavily blurred copy of the picture (second) */
    private fun iconBack(id: String, ib: Bitmap): Pair<Int?, Bitmap?> {
        backCache[id]?.let { if (it.first === ib) return it.second to it.third }
        if (backCache.size > 60) backCache.clear()
        var solid: Int? = null; var blur: Bitmap? = null
        try {
            val sm = Bitmap.createScaledBitmap(ib, 16, 16, true)
            val px = ArrayList<Int>()
            for (i in 0 until 16) { px.add(sm.getPixel(i, 0)); px.add(sm.getPixel(i, 15)); px.add(sm.getPixel(0, i)); px.add(sm.getPixel(15, i)) }
            val opaque = px.all { Color.alpha(it) > 200 }
            var lo = intArrayOf(255, 255, 255); var hi = intArrayOf(0, 0, 0); var sum = longArrayOf(0, 0, 0)
            for (q in px) { val ch = intArrayOf(Color.red(q), Color.green(q), Color.blue(q)); for (n in 0..2) { lo[n] = min(lo[n], ch[n]); hi[n] = max(hi[n], ch[n]); sum[n] += ch[n] } }
            if (opaque && (0..2).all { hi[it] - lo[it] < 26 }) solid = Color.rgb((sum[0] / px.size).toInt(), (sum[1] / px.size).toInt(), (sum[2] / px.size).toInt())
            else if (opaque) blur = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(ib, 10, 16, true), 40, 64, true)       // shrunk and grown again, smoothly: a soft blur
            sm.recycle()
        } catch (e: Throwable) {}
        backCache[id] = Triple(ib, solid, blur)
        return solid to blur
    }
    /** this game's case: the console's, in the game's own plastic colour when it has one (a special edition) */
    private fun tint(g: Game, cs: CaseSize): CaseSize {
        if (!cs.plastic) return cs
        val col = Art.caseColor(g) ?: return cs
        return CaseSize(cs.w, cs.h, cs.d, cs.band, col, cs.body, cs.plastic)
    }
    private fun drawCaseFront(c: Canvas, g: Game, cs0: CaseSize, w: Float, h: Float) {
        val cs = tint(g, cs0)
        val bm = Art.tall(g)
        val f = Cases.frame(shelfSys(g)); val k = h / cs.h
        val l = f[0] * k; val t = f[1] * k; val r = f[2] * k; val b = f[3] * k
        // the case: softly rounded (the left, spine side a little rounder, since the front wraps round it), plastic top / right / bottom, none on the left
        val card = !cs.plastic          // a cardboard box (NES, SNES, N64, Game Boy): square-cut corners, a flat front, no curve round the spine
        val rr = if (card) 0.5f * u else 2.2f * u; val rl = if (card) 0.5f * u else 2.2f * u * caseLeft
        casePath.reset(); rf.set(0f, 0f, w, h)
        casePath.addRoundRect(rf, floatArrayOf(rl, rl, rr, rr, rr, rr, rl, rl), Path.Direction.CW)
        c.save(); c.clipPath(casePath)
        spineP.shader = LinearGradient(0f, 0f, 0f, h, plastic(cs, shelfSys(g)), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(rf, spineP); spineP.shader = null
        val iw = w - l - r; val ih = h - t - b
        val ratio = if (bm != null) (bm.width.toFloat() / bm.height) / (iw / ih) else 0f
        if (bm != null && Art.tallReady(g) && ratio in 0.75f..1.33f) {
            // fill the case front. Art wider than the case: trimmed at the sides. Art taller than it: never trimmed at the top or bottom (that's where a PSP box's banner
            // and a console's logo are): squeezed a touch instead (up to 10%, too little to see), and only beyond that trimmed evenly
            val kx0 = iw / bm.width; val ky0 = ih / bm.height
            val kx: Float; val ky: Float
            if (ky0 >= kx0) { kx = ky0; ky = ky0 } else { kx = kx0; ky = max(ky0, kx0 * 0.9f) }
            crop.setScale(kx, ky); crop.postTranslate(l + (iw - bm.width * kx) / 2, t + (ih - bm.height * ky) / 2)
            val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
            art.shader = sh; rf.set(l, t, l + iw, t + ih); c.drawRect(rf, art); art.shader = null
            // the insert sits a little below the plastic: a soft shadow just inside its top, bottom and right edges (no hard outline)
            val sd = 1.5f * u
            spineP.shader = LinearGradient(0f, t, 0f, t + sd, 0x48000000, 0x00000000, Shader.TileMode.CLAMP); rf.set(l, t, l + iw, t + sd); c.drawRect(rf, spineP)
            spineP.shader = LinearGradient(0f, t + ih, 0f, t + ih - sd, 0x30000000, 0x00000000, Shader.TileMode.CLAMP); rf.set(l, t + ih - sd, l + iw, t + ih); c.drawRect(rf, spineP)
            spineP.shader = LinearGradient(l + iw, 0f, l + iw - sd, 0f, 0x30000000, 0x00000000, Shader.TileMode.CLAMP); rf.set(l + iw - sd, t, l + iw, t + ih); c.drawRect(rf, spineP)
            spineP.shader = null
        } else {
            // art that isn't tall (an app icon, a square cover): shown at its own shape, centred on a plain panel of its colour: never stretched or blurred up to fill
            val ib = bm ?: Art.cover(g)
            val acc = Art.accent(g) ?: cs.band
            val back = if (ib != null) iconBack(g.id, ib) else null
            rf.set(l, t, l + iw, t + ih)
            if (back?.second != null) c.drawBitmap(back.second!!, null, rf, spineBmp)                    // the icon's own colours, blurred, behind it
            else if (back?.first != null) { fill.color = back.first!!; c.drawRect(rf, fill) }            // a solid icon: the same colour carried on, so you can't see where the icon ends
            else { spineP.shader = LinearGradient(0f, t, 0f, t + ih, mix(acc, Color.BLACK, 0.35f), mix(acc, Color.BLACK, 0.72f), Shader.TileMode.CLAMP); c.drawRect(rf, spineP); spineP.shader = null }
            if (ib != null) {
                val pad = iw * 0.1f
                val sc = min((iw - 2 * pad) / ib.width, (ih - 2 * pad) / ib.height)
                val bw = ib.width * sc; val bh = ib.height * sc
                rf.set(l + (iw - bw) / 2, t + (ih - bh) / 2, l + (iw + bw) / 2, t + (ih + bh) / 2)
                c.save()
                if (g.system == "android") { casePath2.reset(); casePath2.addRoundRect(rf, min(bw, bh) * 0.2f, min(bw, bh) * 0.2f, Path.Direction.CW); c.clipPath(casePath2) }
                c.drawBitmap(ib, null, rf, spineBmp)
                c.restore()
            }
        }
        // the curve of the spine side: light, then a soft shade rolling away along the left edge
        // (only on the printed cover: the case's plastic around it stays flat)
        if (!card) {
            spineP.shader = LinearGradient(l, 0f, l + iw * 0.1f, 0f, intArrayOf(0x38000000, 0x30FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
            rf.set(l, t, l + iw * 0.1f, t + ih); c.drawRect(rf, spineP)
        }
        spineP.shader = LinearGradient(0f, 0f, w, h, intArrayOf(0x30FFFFFF, 0x00FFFFFF, 0x00FFFFFF, 0x1CFFFFFF), floatArrayOf(0f, 0.35f, 0.7f, 1f), Shader.TileMode.CLAMP)
        rf.set(0f, 0f, w, h); c.drawRect(rf, spineP); spineP.shader = null
        // the moulded edge of the plastic: a bright line catching the light along the top and left, a darker one along the bottom and right
        stroke.shader = LinearGradient(0f, 0f, w, h, intArrayOf(0xA0FFFFFF.toInt(), 0x30FFFFFF, 0x00FFFFFF, 0x38000000, 0x70000000), floatArrayOf(0f, 0.25f, 0.5f, 0.8f, 1f), Shader.TileMode.CLAMP)
        stroke.strokeWidth = 1.1f * u; rf.set(0.55f * u, 0.55f * u, w - 0.55f * u, h - 0.55f * u)
        c.drawRoundRect(rf, rr, rr, stroke); stroke.shader = null
        if (caseShade > 0) { fill.color = Color.argb(caseShade, 0, 0, 0); c.drawRect(0f, 0f, w, h, fill) }
        c.restore()
    }
    /** the inside of a keep case, in the case's own plastic: a raised rim, the hinge strip with its clips, and either the disc side (right) or the booklet side (left) with its two holders */
    private fun drawTray(c: Canvas, x: Float, y: Float, w: Float, h: Float, cs: CaseSize, discSide: Boolean) {
        val base = cs.rim
        val hi = mix(base, Color.WHITE, 0.22f); val lo = mix(base, Color.BLACK, 0.14f)
        rf.set(x, y, x + w, y + h)
        spineP.shader = LinearGradient(x, y, x + w, y + h, intArrayOf(mix(base, Color.WHITE, 0.08f), base, mix(base, Color.BLACK, 0.06f)), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRoundRect(rf, 1.8f * u, 1.8f * u, spineP); spineP.shader = null
        // the raised rim round the edge
        val m = w * 0.035f
        stroke.strokeWidth = 0.9f * u; stroke.color = lo; rf.set(x + m, y + m, x + w - m, y + h - m); c.drawRect(rf, stroke)
        stroke.strokeWidth = 0.6f * u; stroke.color = hi; rf.set(x + m + 0.8f * u, y + m + 0.8f * u, x + w - m - 0.8f * u, y + h - m - 0.8f * u); c.drawRect(rf, stroke)
        // the hinge strip (the side next to the other half) and its two clips
        val hx = if (discSide) x else x + w - w * 0.06f
        fill.color = lo; rf.set(hx, y + m, hx + w * 0.06f, y + h - m); c.drawRect(rf, fill)
        fill.color = hi
        val cl = w * 0.06f
        for (fy in floatArrayOf(0.09f, 0.88f)) { rf.set(hx + cl * 0.15f, y + h * fy, hx + cl * 0.95f, y + h * (fy + 0.05f)); c.drawRoundRect(rf, cl * 0.25f, cl * 0.25f, fill) }
        if (discSide) {
            // two small tabs on the open edge
            for (fy in floatArrayOf(0.08f, 0.86f)) { rf.set(x + w - m - w * 0.035f, y + h * fy, x + w - m, y + h * (fy + 0.06f)); fill.color = lo; c.drawRoundRect(rf, 1.2f * u, 1.2f * u, fill) }
        } else {
            // the two rounded holders that keep the booklet in
            for (fy in floatArrayOf(0.1f, 0.84f)) {
                rf.set(x + m + w * 0.02f, y + h * fy, x + w * 0.34f, y + h * (fy + 0.045f))
                fill.color = 0x26000000; c.drawRoundRect(rf.apply { offset(0.5f * u, 0.8f * u) }, h * 0.025f, h * 0.025f, fill)
                rf.offset(-0.5f * u, -0.8f * u); fill.color = hi; c.drawRoundRect(rf, h * 0.025f, h * 0.025f, fill)
            }
        }
    }
    private fun drawOpening(c: Canvas, g: Game, cs0: CaseSize, w2: Float, h2: Float, tt: Float, pin: Float = -1f) {
        val cs = tint(g, cs0)
        val p = if (pin >= 0f) pin else ((SystemClock.uptimeMillis() - spinePlayAt) / 1900f).coerceIn(0f, 1f)          // (pin: held open part way, for "Open the case")
        fun sm(x: Float) = x * x * (3f - 2f * x)
        if (!cs.plastic) { drawBoxOpening(c, g, cs, w2, h2, tt, p); return }          // a cardboard box doesn't swing open: its top flap does
        val a = sm((p / 0.3f).coerceIn(0f, 1f))                      // the front swinging open
        val z = sm(((p - 0.26f) / 0.74f).coerceIn(0f, 1f))           // the zoom into the middle of the disc
        val lx = W / 2 - w2 / 2 + w2 / 2 * a                         // the whole case slides over so both halves stay on screen
        val cart = g.system in CARTS
        val item = min(w2, h2) * (if (cart) 0.5f else 0.44f)
        val cxD = lx + w2 / 2; val cyD = tt + h2 / 2
        val zoom = 1f + 0f * z          // (no zoom into the disc any more: the case opens, then everything fades out)
        c.save(); c.translate(cxD, cyD); c.scale(zoom, zoom); c.translate(-cxD, -cyD)
        fill.color = 0x88000000.toInt(); rf.set(lx - w2 * 0.02f + 3 * u, tt + 6 * u, lx + w2 + 3 * u, tt + h2 + 6 * u); c.drawRoundRect(rf, 3 * u, 3 * u, fill)
        // the inside: the dark tray the game sits in
        drawTray(c, lx, tt, w2, h2, cs, true)
        if (cart) { rf.set(cxD - item * 0.95f, cyD - item * 0.95f, cxD + item * 0.95f, cyD + item * 0.95f); fill.color = 0x22000000; c.drawRoundRect(rf, item * 0.12f, item * 0.12f, fill) }
        else { fill.color = 0x24000000; c.drawCircle(cxD, cyD, item * 1.06f, fill) }             // the dip the disc sits in
        if (cart) drawCart(c, cxD, cyD, item * 1.7f, g, cs) else {
            drawDisc(c, cxD, cyD, item, g, cs, (SystemClock.uptimeMillis() - spinePlayAt) * 0.12f)
            // the four little lips that hold the disc in
            val lip = mix(cs.rim, Color.WHITE, 0.22f)
            stroke.strokeWidth = item * 0.1f; stroke.strokeCap = Paint.Cap.ROUND
            rf.set(cxD - item * 1.1f, cyD - item * 1.1f, cxD + item * 1.1f, cyD + item * 1.1f)
            for (a in intArrayOf(40, 130, 220, 310)) {
                stroke.color = 0x33000000; c.drawArc(rf, a.toFloat() - 20f, 40f, false, stroke)
                stroke.color = lip; c.save(); c.translate(0f, -item * 0.02f); c.drawArc(rf, a.toFloat() - 20f, 40f, false, stroke); c.restore()
            }
            stroke.strokeCap = Paint.Cap.BUTT
        }
        // the front: seen from the front until it is edge-on, then its inside as it lies open to the left
        val phi = (Math.PI * 165.0 / 180.0).toFloat() * a
        val cw = cos(phi)
        if (cw > 0.01f) {
            c.save(); c.translate(lx, tt); c.scale(cw, 1f)
            caseShade = (130 * (1f - cw)).toInt(); drawCaseFront(c, g, cs, w2, h2); caseShade = 0
            c.restore()
        } else if (cw < -0.01f) {
            val ww = w2 * -cw
            c.save(); c.translate(lx - ww, tt); c.scale(-cw, 1f); drawTray(c, 0f, 0f, w2, h2, cs, false); c.restore()
        }
        c.restore()
        val f = sm(((p - 0.6f) / 0.4f).coerceIn(0f, 1f))          // the fade to the game, once it's open
        if (f > 0f) { fill.color = Color.argb((f * 255).toInt(), 0, 0, 0); c.drawRect(0f, 0f, W, H, fill) }
    }
    /** a cardboard box (NES, SNES, N64, Game Boy): the top flap folds up and back, the cartridge rises out of the top, and the view zooms into it */
    private fun drawBoxOpening(c: Canvas, g: Game, cs: CaseSize, w2: Float, h2: Float, tt: Float, p: Float) {
        fun sm(x: Float) = x * x * (3f - 2f * x)
        val k = h2 / cs.h; val d = cs.d * k
        val ht = d * 0.42f                                             // the top of the box, seen a little from above
        val lx = W / 2 - w2 / 2
        val a = sm((p / 0.28f).coerceIn(0f, 1f))                       // the flap opening
        val rise = sm(((p - 0.2f) / 0.4f).coerceIn(0f, 1f))           // the cartridge coming up out of it
        val z = sm(((p - 0.55f) / 0.45f).coerceIn(0f, 1f))            // the zoom into the cartridge
        val item = min(w2, h2) * 0.5f; val ch = item * 1.7f
        val top = tt + ht                                              // where the front starts
        val cyStart = top + ch * 0.55f; val cyEnd = top - ht - ch * 0.38f
        val cyC = cyStart + (cyEnd - cyStart) * rise; val cxC = W / 2
        val zoom = 1f + 0f * z          // (no zoom into the cartridge: the box opens, the cartridge rises, then it fades out)
        c.save(); c.translate(cxC, cyEnd); c.scale(zoom, zoom); c.translate(-cxC, -cyEnd)
        val acc = Art.accent(g) ?: cs.band
        val card = mix(acc, Color.BLACK, 0.25f)
        // its shadow
        softP.color = 0x77000000; softP.maskFilter = blurFor(12 * u); rf.set(lx + 4 * u, top + 8 * u, lx + w2 + 4 * u, top + h2 + 8 * u); c.drawRect(rf, softP)
        // the flap, hinged along the back edge of the top, standing up as it opens
        val inset = w2 * 0.03f
        val flapH = ht * (1f - a) + d * 0.9f * sin(a * 1.75f)
        if (a > 0.01f) {
            fill.color = mix(card, Color.WHITE, 0.12f); rf.set(lx + inset, top - ht - (flapH - ht * (1f - a)), lx + w2 - inset, top - ht + ht * (1f - a)); c.drawRect(rf, fill)
            fill.color = 0x30000000; c.drawRect(rf.left, rf.bottom - 1.2f * u, rf.right, rf.bottom, fill)
        }
        // the top face: closed, the box's top; open, the dark inside
        path.reset(); path.moveTo(lx, top); path.lineTo(lx + inset, top - ht); path.lineTo(lx + w2 - inset, top - ht); path.lineTo(lx + w2, top); path.close()
        fill.color = mix(card, Color.WHITE, 0.2f); c.drawPath(path, fill)
        if (a > 0.01f) { fill.color = Color.argb((235 * a).toInt(), 18, 14, 12); c.save(); c.clipPath(path); rf.set(lx + w2 * 0.06f, top - ht * 0.85f, lx + w2 * 0.94f, top); c.drawRect(rf, fill); c.restore() }
        // the cartridge, rising out of the top (its lower part still hidden by the box front, drawn over it)
        if (rise > 0f) drawCart(c, cxC, cyC, ch, g, cs)
        // the front of the box
        c.save(); c.translate(lx, top); drawCaseFront(c, g, cs, w2, h2); c.restore()
        c.restore()
        val f = sm(((p - 0.6f) / 0.4f).coerceIn(0f, 1f))          // the fade to the game, once it's open
        if (f > 0f) { fill.color = Color.argb((f * 255).toInt(), 0, 0, 0); c.drawRect(0f, 0f, W, H, fill) }
    }
    /** a spine chosen: the case lifts out of its slot, turns to face you and comes forward, in the real shape of that console's case */
    private fun drawSpineOpen(c: Canvas) {
        val g = spineOpen ?: return
        customRect.setEmpty(); viewRect.setEmpty(); openRect.setEmpty(); raceRect.setEmpty()
        val dur = if (Prefs.libAngle) 950f else 650f
        var t = ((SystemClock.uptimeMillis() - spineAt) / dur).coerceIn(0f, 1f)
        // putting it back: the very same movement played backwards, from wherever it had got to, into its own place on the shelf
        if (spineCloseAt != 0L) {
            val e = ((SystemClock.uptimeMillis() - spineCloseAt) / (dur * 1.05f)).coerceIn(0f, 1f)
            t = spineCloseT * (1f - e * e * (3f - 2f * e))          // eased at both ends: it settles into its slot gently instead of shooting in
            if (e >= 1f) { t = 0f; ui.post { if (spineCloseAt != 0L) { spineOpen = null; spineCloseAt = 0L; kick() } } }      // its last frame is drawn exactly in its slot, then the shelf takes over
        }
        fun sm(x: Float) = x * x * (3f - 2f * x)
        fun eo(x: Float) = 1f - (1f - x) * (1f - x) * (1f - x)          // eases out: quick start, long soft finish
        fun eio(x: Float) = if (x < 0.5f) 4f * x * x * x else 1f - (-2f * x + 2f).let { it * it * it } / 2f
        fun lerp(a: Float, b: Float, k: Float) = a + (b - a) * k
        val dimA = (sm(min(1f, t * 1.6f)) * 190).toInt(); fill.color = Color.argb(dimA, 0, 0, 0); c.drawRect(0f, 0f, W, H, fill)
        val cs = Cases.of(shelfSys(g))
        // the front's shape: the real art's own when it is near the case's (so it fills with no crop and no frame), else the console's case
        val rat = cs.w / cs.h
        Art.tall(g); Art.disc(g)               // the case's front and the disc inside it start loading as it comes off the shelf
        val sw0 = cs.d * mm(); val sh0 = cs.h * mm(); val fw0 = sh0 * rat
        // the case, then under it its name, the hint line and the buttons (about 96 dp in all, with room to breathe at the bottom)
        val belowCase = 98 * u; val room = H - topH - 4 * u - belowCase
        var h2 = min((H - topH) * 0.68f, room); var w2 = h2 * rat
        if (w2 > W * 0.5f) { w2 = W * 0.5f; h2 = w2 / rat }
        val tt = topH + 4 * u + (room - h2) / 2
        spineCover.set(W / 2 - w2 / 2, tt, W / 2 + w2 / 2, tt + h2)
        if (spinePlayAt != 0L) { drawOpening(c, g, cs, w2, h2, tt); return }
        if (freeView && spineCloseAt == 0L) { drawFree(c, g, cs, h2, tt); return }
        openAmt += (openTarget - openAmt) * 0.16f; if (abs(openTarget - openAmt) > 0.002f) postInvalidateOnAnimation() else openAmt = openTarget
        val from = if (spineFrom.isEmpty) RectF(W / 2 - sw0 / 2, H - sh0, W / 2 + sw0 / 2, H) else spineFrom
        val base = from.bottom; val startCy = from.top + sh0 / 2          // (its top: a selected case sits propped up a little)
        val startCx = if (Prefs.libAngle) from.left + (sw0 * cos(ANG_TH) + fw0 * sin(ANG_TH)) / 2 else from.centerX()
        // the empty slot it came from
        if (t < 1f && !Prefs.libAngle) { fill.color = 0x99000000.toInt(); c.drawRect(from.left, base - sh0, from.right, base, fill) }
        // angled: (1) it slides straight out to the left, the same size and angle, from under the case in front of it, exactly far enough to be clear of it;
        // (2) overlapping that, it comes forward to the middle, turning to face you and growing. The cases in front of it stay solidly in front until it is clear.
        val ang = Prefs.libAngle
        val th0 = if (ang) ANG_TH else 0f
        val frontW0 = sw0 * cos(th0) + fw0 * sin(th0)
        val k0 = lib.indexOfFirst { it.id == g.id }
        val nextX = if (k0 >= 0 && k0 + 1 < lib.size && spineXs.size == lib.size) spineXs[k0 + 1] - libY else Float.MAX_VALUE
        val hidden = if (ang && nextX != Float.MAX_VALUE) max(0f, from.left + frontW0 - nextX + 3 * u) else 0f          // how much of it is under the next case
        val out = if (ang) eio((t / 0.42f).coerceIn(0f, 1f)) else sm(min(1f, t / 0.3f))
        val lift = if (ang) -sh0 * 0.015f * out else -sh0 * 0.2f * out
        val m = if (ang) eio(((t - 0.3f) / 0.7f).coerceIn(0f, 1f)) else sm(((t - 0.22f) / 0.78f).coerceIn(0f, 1f))
        val th = th0 + ((Math.PI / 2).toFloat() - th0) * (if (ang) eio(((t - 0.32f) / 0.66f).coerceIn(0f, 1f)) else sm(((t - 0.22f) / 0.7f).coerceIn(0f, 1f)))
        val away = 0f
        val s = lerp(1f, h2 / sh0, m)
        val cosT = cos(th); val sinT = sin(th)
        val totalW = (sw0 * cosT + fw0 * sinT) * s; val hh = sh0 * s
        val cx = lerp((if (ang) from.left + totalW / 2 else startCx) - hidden * out, W / 2, m); val cy = lerp(startCy + lift, tt + h2 / 2, m)
        val left = cx - totalW / 2; val top = cy - hh / 2
        // shadow it throws on the dimmed shelf behind
        // its shadow on the dimmed shelf behind: soft all round (blurred), never a hard-edged box
        val sa = (110 * sm(t) + 40 * away).toInt().coerceAtMost(150); val so = (6 + 6 * away) * u
        softP.color = Color.argb(sa, 0, 0, 0); softP.maskFilter = blurFor(14 * u)
        rf.set(left + so * 0.6f, top + so, left + totalW + so * 0.6f, top + hh + so); c.drawRoundRect(rf, 6 * u, 6 * u, softP)
        // the same camera as the shelf's at first (its horizon), moving to the case's own middle as it comes forward: so its first frame is
        // exactly the picture of it standing on the shelf, and its last one going back too, with no jump to another view of it
        val yh = if (ang) lerp(spineBaseY() - 127f * mm(), top + hh / 2, m) else top + hh / 2
        // while it is still under the case in front of it, that case (and the ones after it) stay in front: the moving case is simply not
        // drawn where they stand (cut away along the front case's own edge), so no second copy of them is pasted over it and no seam shows.
        // Only during the sideways slide, and only where it still overlaps: the same moment both ways.
        val under = ang && t < 0.36f && left + totalW > nextX
        if (openAmt > 0.002f && t >= 1f && spineCloseAt == 0L) drawOpening(c, g, cs, w2, h2, tt, openAmt * (if (cs.plastic) 0.27f else 0.55f))          // "Open": the case opened up, the game inside
        else {

            // its shadows on the shelf (where it stands, and the soft one it throws on the case behind it) fade as it lifts off and come
            // back gradually as it settles in, instead of appearing all at once when the shelf takes over
            val gA = if (ang) (1f - out).coerceIn(0f, 1f) else 0f
            if (gA > 0.01f && k0 > 0) {
                val sl = 9 * u
                spineP.shader = LinearGradient(left - sl, 0f, left, 0f, 0x00000000, Color.argb((0x29 * gA).toInt(), 0, 0, 0), Shader.TileMode.CLAMP)
                rf.set(left - sl, top + 1.5f * u, left, top + hh); c.drawRect(rf, spineP); spineP.shader = null
            }
            drawCaseTurned(c, g, cs, left, top, th, s, sw0, sh0, fw0, yh, gA > 0.01f, max(0f, spineBaseY() - (top + hh)), gA)
            // the light mark on the shelf under the one you're on (drawAngled's): it stays in the slot, fading as the case leaves and
            // coming back as it settles, rather than vanishing on the tap and popping back at the end
            if (ang && gA > 0.01f) { fill.color = Color.argb((255 * gA).toInt(), 255, 255, 255); c.drawRoundRect(from.left, spineBaseY() + 2.5f * u, from.left + sw0 * ANG_C * 3f, spineBaseY() + 4.5f * u, 1f * u, 1f * u, fill) }
            // while it's still under the case in front of it, that case and the ones after it are drawn again over it: whole, with no cut or
            // clip at all, by the very same call the shelf uses (so on the first and last frames the picture is the shelf's, pixel for pixel:
            // no seam, no chip, no line), and darkened exactly as much as the shelf behind them (only where they are: SRC_ATOP)
            if (under && k0 + 1 < lib.size) {
                val lay = c.saveLayer(0f, 0f, W, H, null)
                val base = spineBaseY(); var k = k0 + 1
                while (k < lib.size) {
                    val sx = spineXs[k] - libY; if (sx > W + 20 * u) break
                    drawAngled(c, lib[k], sx, base - Cases.of(shelfSys(lib[k])).h * mm(), false); k++
                }
                if (dimA > 0) { reDim.color = Color.argb(dimA, 0, 0, 0); c.drawRect(0f, 0f, W, H, reDim) }
                c.restoreToCount(lay)
            }
        }
        if (t > 0.6f) {          // the name and the hints fade in as the case arrives, rising a touch
            val ta = sm(((t - 0.6f) / 0.4f).coerceIn(0f, 1f)); val ty = (1f - ta) * 6 * u
            bold.textSize = 15 * u; bold.textAlign = Paint.Align.CENTER; bold.color = Color.argb((255 * ta).toInt(), 255, 255, 255)
            c.drawText(ellipsize(g.name, bold, W * 0.8f), W / 2, tt + h2 + 22 * u + ty, bold)
            txt.textSize = 12 * u; txt.textAlign = Paint.Align.CENTER; txt.color = Color.argb((204 * ta).toInt(), 255, 255, 255)
            c.drawText("A or tap the cover to play   \u00B7   B or tap outside to put it back", W / 2, tt + h2 + 40 * u + ty, txt)
            // the buttons under it: Customize (Y), the 3D view (X), Open / Close the case (R1)
            run {
                val a = (255 * ta).toInt(); val bh = 30 * u; val gap = 10 * u
                val items = listOfNotNull(Triple("Y", if (visiting == null) "Customize" else "Challenges", customRect), if (visiting == null && (racer(g) || hasStats(g))) Triple("L1", "Stats", raceRect) else null, Triple("X", "3D view", viewRect), Triple("R1", if (openTarget > 0f) "Close the case" else "Open the case", openRect))
                txt.textSize = 13 * u
                val ws = items.map { txt.measureText(it.second) + 30 * u + (if (padMode) 32 * u else 0f) }
                var x = W / 2 - (ws.sum() + gap * (items.size - 1)) / 2
                val y = tt + h2 + 50 * u + ty
                for ((i, it) in items.withIndex()) { it.third.set(x, y, x + ws[i], y + bh); floatBtn(c, it.third, it.first, it.second, a); x += ws[i] + gap }
            }
            bold.textAlign = Paint.Align.LEFT; txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE; bold.color = Color.WHITE
        }
    }
    /** choosing a box: it comes off the shelf toward you, and then the game starts */
    private fun drawPull(c: Canvas, cw: Float, ch: Float) {
        val g = pullG ?: return
        val t = ((SystemClock.uptimeMillis() - pullAt) / 300f).coerceIn(0f, 1f); val e = 1f - (1f - t) * (1f - t) * (1f - t)
        fill.color = Color.argb((e * 175).toInt(), 0, 0, 0); c.drawRect(0f, 0f, W, H, fill)
        val h2 = (H - topH) * 0.8f; val w2 = h2 * cw / ch
        val tl = W / 2 - w2 / 2; val tt = topH + ((H - topH) - h2) / 2
        val fr = if (pullFrom.isEmpty) RectF(W / 2 - cw / 2, H - ch, W / 2 + cw / 2, H) else pullFrom
        val l = fr.left + (tl - fr.left) * e; val tp = fr.top + (tt - fr.top) * e
        val w = fr.width() + (w2 - fr.width()) * e; val h = fr.height() + (h2 - fr.height()) * e
        c.save(); c.translate(l, tp); c.scale(w / cw, h / ch); drawCard(c, g, cw, ch, 0f, true); c.restore()
    }

    /** the back wall behind the shelves, from the very top of the screen: dark wood (or ArmPlay's dark grey), lit from the top, with soft
     *  vertical boards (they slide along with the spines when those scroll sideways) */
    private fun drawShelfWall(c: Canvas, shift: Float) {
        val bot = contentBottom()
        wood.shader = LinearGradient(0f, 0f, 0f, bot, intArrayOf(th(0xFF3A2619.toInt(), 0xFF20232C.toInt()), th(0xFF24160E.toInt(), 0xFF15171E.toInt()), th(0xFF170E09.toInt(), 0xFF0C0D12.toInt())), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, W, bot, wood); wood.shader = null
        val k0 = floor(shift / (86 * u)).toInt(); var bx = k0 * 86 * u - shift; var bi = k0
        while (bx < W) { fill.color = if (bi % 2 == 0) 0x10000000 else 0x08FFFFFF; c.drawRect(bx, 0f, bx + 1.4f * u, bot, fill); bx += 86 * u; bi++ }
    }
    private fun drawLibrary(c: Canvas, alpha: Float) {
        if (alpha <= 0f) return
        // switching from Home: the whole library fades in (the shelf's wall is opaque, so without this it appeared all at once)
        if (alpha < 0.999f) { val lay = c.saveLayerAlpha(0f, 0f, W, H, (alpha * 255).toInt()); drawLibraryNow(c, alpha); c.restoreToCount(lay) } else drawLibraryNow(c, alpha)
    }
    private fun drawLibraryNow(c: Canvas, alpha: Float) {
        val top = contentTop()
        val gy = top + libHeaderH()
        if (Prefs.libShelf) drawShelfWall(c, if (Prefs.libSpines) libY else 0f)          // the shelf's back wall goes right up under the top bar: no game colours showing above it
        c.save(); c.clipRect(0f, gy, W, contentBottom())
        val gridFade = !Prefs.libShelf && libY > 0.5f          // the grid: covers fade out as they scroll up under the header (like Settings)
        val gLayer = if (gridFade) c.saveLayer(0f, gy, W, contentBottom(), null) else -1
        val cols = libCols(); val cw = libCardW(); val ch = libCardH(); val x0 = libX0()
        if (Prefs.libShelf) { if (Prefs.libSpines) drawSpineStrip(c, gy) else drawShelfRows(c, gy, cw, ch, x0) } else for (row in lrows) {
            val ry = gy + 6 * u + row.y - libY - libStr
            if (ry > contentBottom() || ry + rh(row) < gy) continue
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
                val sv = c.save(); c.translate(x, ry)
                drawCard(c, lib[i], cw, ch, 0f, focused)
                semi.textSize = 13.5f * u; semi.textAlign = Paint.Align.LEFT; semi.color = if (focused) Color.WHITE else 0xE0FFFFFF.toInt()
                c.drawText(ellipsize(lib[i].name, semi, cw), 0f, ch + 17 * u, semi)
                semi.color = Color.WHITE
                c.restoreToCount(sv)
            }
        }
        if (gridFade) { val h = TOP_FADE * u; fadeP.shader = edgeFade(gy, gy + h, ((libY + min(libStr, 0f)) / (28 * u)).coerceIn(0f, 1f)); c.drawRect(0f, gy, W, gy + h, fadeP); c.restoreToCount(gLayer) }
        c.restore()
        if (lib.isEmpty()) {
            txt.textSize = 16 * u; txt.textAlign = Paint.Align.CENTER
            c.drawText("No games here", W / 2, gy + 80 * u, txt); txt.textAlign = Paint.Align.LEFT
        }
        // floating buttons, bottom right: what's shown (and how many) opens the filter; the sort beside it
        val title = if (filter == null) "All Games" else if (filter == NIGHT) "Game Night" else Systems.byId(filter!!)?.name ?: "Games"
        val fl = "$title \u2022 ${lib.size}"; val sl = "Sort: " + SORTS[curSort()]
        val bh = 32 * u; val right = W - libSide(); val bot = H - 12 * u
        txt.textSize = 13 * u
        val badgeW = if (padMode) 30 * u else 0f
        val fw = txt.measureText(fl) + 30 * u + badgeW; val sw = txt.measureText(sl) + 30 * u + badgeW + (if (padMode) 8 * u else 0f)
        filterRect.set(right - fw, bot - bh, right, bot)
        sortRect.set(filterRect.left - 8 * u - sw, bot - bh, filterRect.left - 8 * u, bot)
        floatPill(c, sortRect, sl, if (padMode) "SEL" else null, zone == 2 && hdrSel == 0 && menus.isEmpty() && picker == null)
        floatPill(c, filterRect, fl, if (padMode) "Y" else null, zone == 2 && hdrSel == 1 && menus.isEmpty() && picker == null)
        // a case pulled out (and its dimming) goes over everything else, the Sort / Filter buttons too
        if (Prefs.libShelf) drawPull(c, cw, ch)
        if (Prefs.libShelf && Prefs.libSpines) drawSpineOpen(c)
        if (visiting != null) { if (tab != 1) endVisit() else drawVisitBar(c) }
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
        if (!dragging && scStep(m, max(0f, rows * menuRowH() - view))) postInvalidateOnAnimation()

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
    /** where a game sits in the case library: My PC (Moonlight, an Android app) goes with the Android games, in an Android case */
    private fun shelfSys(g: Game) = if (g.system == "pc") "android" else g.system
    private fun sysName(g: Game) = Systems.byId(g.system)?.name ?: g.system
    /** a PC game's store: Steam for Steam games, else what DroidDeck says it came from (Epic, Xbox, GOG...), else plain PC */
    private fun storeOf(g: Game): String? = if (g.system != "steam") null else if (g.id.startsWith("steam:") || g.steamAppId > 0) "Steam" else Prefs.p.getString("store:${g.id}", null)
    /** consoles from newest to oldest (your PC, Steam and Android first; anything unknown at the end) */
    private val SYS_ORDER = listOf("pc", "steam", "android", "switch2", "switch", "ps5", "xsx", "ps4", "xone", "wiiu", "vita", "3ds", "ps3", "x360",
        "wii", "psp", "ds", "xbox", "ps2", "gc", "gba", "dc", "gbc", "n64", "psx", "saturn", "32x", "segacd", "gg", "snes", "gb", "genesis", "md",
        "pce", "sms", "nes", "ngp", "wswan", "lynx", "atari7800", "atari2600", "arcade")
    private fun sysRank(id: String) = SYS_ORDER.indexOf(id).let { if (it < 0) 999 else it }
    private fun detail(g: Game): String = details.getOrPut(g.id) { detailNow(g) }
    private fun detailNow(g: Game): String {
        val parts = ArrayList<String>()
        parts.add(sysName(g)); storeOf(g)?.let { parts.add(it) }          // "PC • Steam", "PC • Epic Games"
        if (g.system != "android") Launch.emulatorFor(context, g)?.let { parts.add(it.name) } ?: parts.add("no emulator installed")
        if (g.minutes > 0) parts.add(playTime(g.minutes))
        if (g.id == Prefs.playing) parts.add("Playing now") else if (g.lastPlayed > 0) parts.add(ago(g.lastPlayed))
        if (Couch.info.running && Party.members.isNotEmpty() && visiting == null) {
            if (Party.everyoneHas(g)) parts.add("Everyone in the party has it") else Art.players(g).takeIf { it >= 2 }?.let { parts.add("Stream it: up to $it players") }
        }
        Challenges.forGame(g).firstOrNull { it.open }?.let { parts.add("Challenge \u2022 ${Challenges.KINDS[it.kind]}: ${it.line()}") }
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
    private var quietRumble = false
    private fun rumble(fx: Fx) { if (!quietRumble) Rumble.play(context, Rumble.Fx.valueOf(fx.name), lastPadId, padMode) }

    /** A tap on a setting that has several values no longer flips it straight away: a small list opens, and only the row you choose changes anything. */
    private fun isCycle(it: Item) = it.value != null && it.left != null && it.right != null
    private fun activate(item: Item) {
        if (!isCycle(item)) { (item.pick ?: item.right)?.invoke(); return }
        val start = item.value!!.invoke() ?: ""
        val labels = arrayListOf(start); var steps = 0; var closed = false
        quietRumble = true
        try {
            while (steps < 24) {                                 // step through the values (this ends back where it started), noting each name
                item.right!!.invoke(); steps++
                val v = item.value?.invoke() ?: ""
                if (v == start) { closed = true; break }
                labels.add(v)
            }
            if (!closed) repeat(steps) { item.left!!.invoke() }    // no end to the values (a number): put it back and just do what a tap did before
        } finally { quietRumble = false }
        if (!closed || labels.size < 2) { if (!closed) (item.pick ?: item.right)?.invoke(); return }
        val rows = labels.mapIndexed { i, name ->
            Item(name, if (i == 0) ({ "Now" }) else null, pick = {
                if (menus.isNotEmpty()) menus.removeAt(menus.size - 1)
                if (i > 0) { quietRumble = true; try { repeat(i) { item.right!!.invoke() } } finally { quietRumble = false } }
                rumble(Fx.CLICK); kick()
            })
        }
        push(Menu(item.label, rows))
    }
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
        } else lib.getOrNull(libSel)?.let { shelfPlay(it) }
    }

    private fun focusSig() = "${trophy?.row} ${trophy?.rows?.getOrNull(trophy?.row ?: 0)?.sel} ${story?.i} ${gallery?.i} ${gamePage?.sel} ${achView?.sel} ${worldView?.sel} ${setPage?.cat} ${setPage?.col} ${setPage?.sel} $tab $zone $topSel $hdrSel ${picker?.sel} $homeSel $homeBtn $libSel ${menus.size} ${menus.lastOrNull()?.sel} $setupSel"

    /** the controller takes over from a finger's fling at once: the glide stops on the game it's passing, and the press moves from there
     *  (before, the glide kept setting the selection until it finished, so the stick and D-pad seemed dead while it coasted) */
    private fun padTakesOver() {
        if (!flinging) return
        flinging = false; flingV = 0f
        if (tab == 0) homeSel = scroll.roundToInt().coerceIn(0, homeLast())
        else { libYTarget = libY; if (Prefs.libShelf && Prefs.libSpines) { libYTarget = libY.coerceIn(0f, maxLibY()); spineFollow() } else clampLibScroll() }
    }
    private fun move(dx: Int, dy: Int) {
        padTakesOver()
        if (party != null) { partyMove(dx, dy); return }
        val before = focusSig()
        moveInner(dx, dy)
        if (focusSig() != before) rumble(Fx.TICK)
    }

    /** right-stick wheel: one step forward/back through whatever list has focus */
    private fun moveAny(d: Int) {
        padTakesOver()
        val before = focusSig()
        cropper?.let { k -> cropZoom(k, if (d > 0) 1.06f else 1f / 1.06f, cropFrame.centerX(), cropFrame.centerY()); kick(); return }
        story?.let { st -> storyStep(st, d); return }
        gallery?.let { gl -> galStep(gl, d); return }
        worldView?.let { w -> if (menus.isEmpty()) { w.follow = true; w.sel = (w.sel + d).coerceIn(0, max(0, w.items.size - 1)); if (focusSig() != before) { rumble(Fx.DETENT); kick() }; return } }
        when {
            achView != null -> { val v = achView!!; v.follow = true; v.sel = (v.sel + d).coerceIn(0, max(0, achCount(v) - 1)) }
            picker != null -> { val p = picker!!; p.sel = (p.sel + d).coerceIn(0, max(0, p.opts.size - 1)) }
            menus.isNotEmpty() -> { val m = menus.last(); m.sel = (m.sel + d).coerceIn(0, m.items.size - 1); m.follow = true }
            gamePage != null -> { val p = gamePage!!; p.follow = true; p.sel = (p.sel + d).coerceIn(0, max(0, p.items.size - 1)) }
            trophy != null -> trMove(trophy!!, d, 0)
            setPage != null -> { val p = setPage!!; if (p.col == 0) spMove(p, 0, d) else { p.follow = true; val its = p.cats[p.cat].second
                var k = p.sel + d; while (k in its.indices && isHead(its[k])) k += d; if (k in its.indices) p.sel = k } }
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
        worldView?.let { w -> if (menus.isEmpty()) { w.follow = true; w.sel = (w.sel + dx + dy * worldCols()).coerceIn(0, max(0, w.items.size - 1)); kick(); return } }
        achView?.let { v -> if (dy != 0) { v.follow = true; v.sel = (v.sel + dy).coerceIn(0, max(0, achCount(v) - 1)) }; kick(); return }
        picker?.let { p -> val cols = pickerCols(p); p.sel = (p.sel + dx + dy * cols).coerceIn(0, max(0, p.opts.size - 1)); kick(); return }
        if (menus.isNotEmpty()) {
            val m = menus.last()
            if (dy != 0) { m.sel = (m.sel + dy).coerceIn(0, m.items.size - 1); m.follow = true }
            else { val it = m.items.getOrNull(m.sel); val f = if (dx < 0) it?.left else it?.right; if (f != null) { f(); rumble(Fx.CLICK) } }
            kick(); return
        }
        if (spineOn) return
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
            if (libFree && !(Prefs.libShelf && Prefs.libSpines) && (dx != 0 || dy != 0) && libPickVisible()) { libFree = false; clampLib(); kick(); return }
            val r = rowIndexOf(libSel)
            if (r < 0) { if (dy < 0) { zone = 0; topSel = 1 } else if (dy > 0) { zone = 2; hdrSel = 1 } }
            else if (Prefs.libShelf && Prefs.libSpines) {
                // one long shelf: left / right walk along it, up and down leave it (L2 / R2 jump between consoles)
                if (dx != 0) libSel = (libSel + dx).coerceIn(0, lib.size - 1)
                else if (dy < 0) { zone = 0; topSel = 1 } else if (dy > 0) { zone = 2; hdrSel = 1 }
            }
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

    private fun cycleSort() { setSort((curSort() + 1) % 3); rebuild(); libSel = 0; libYTarget = 0f; kick() }

    private fun openFilter() {
        val present = all.map { shelfSys(it) }.toSet()
        val systems = (Systems.LIST + listOf(Systems.STEAM, Systems.ANDROID)).filter { it.id in present }.sortedBy { sysRank(it.id) }
        val items = ArrayList<Item>()
        items.add(Item("All Games", { if (filter == null) "✓" else null }, pick = { filter = null; rebuild(); libSel = 0; libYTarget = 0f; menus.clear() }))
        if (Couch.info.running && Party.members.isNotEmpty()) items.add(Item("Game Night", { if (filter == NIGHT) "✓" else "${visible().count { nightGame(it) }}" },
            sub = "What this party can play: games everyone has, and games for 2 or more players to stream from your phone", pick = { filter = NIGHT; rebuild(); libSel = 0; libYTarget = 0f; menus.clear() }))
        for (s in systems) {
            val count = all.count { it.system == s.id && (Prefs.showHidden || !it.hidden) }
            items.add(Item(s.name, { if (filter == s.id) "✓" else "$count" }, pick = { filter = s.id; rebuild(); libSel = 0; libYTarget = 0f; menus.clear() }))
        }
        push(Menu("Show", items))
    }

    private fun push(m: Menu) { menus.add(m); rumble(Fx.CLICK); kick() }

    // ---------- the party games screen: what this party can play, Link (you all have it) and Cast (only you, 2+ players) ----------
    // Full screen and home-screen style: the selected game's art behind, its name and details, and two rows of cards (square or
    // tall, as in Settings). It comes up when a friend with ArmPlay joins; Library > Game Night still has the same games afterwards.
    private class PartyScreen(val rows: List<List<Game>>) {
        var row = if (rows[0].isNotEmpty()) 0 else 1
        val sel = intArrayOf(0, 0); val scroll = floatArrayOf(0f, 0f)
        val rects = ArrayList<Triple<Int, Int, RectF>>(); val closeR = RectF(); val goR = RectF()
        var a = 0f; var closing = false
        fun cur(): Game? = rows.getOrNull(row)?.getOrNull(sel[row])
        fun link() = row == 0
    }
    private var party: PartyScreen? = null
    private var partySeen = 0
    private val NOT_LINKABLE = setOf("ds", "3ds", "psp")          // (Link doesn't do these yet: touch screens and huge save states)
    // Link: everyone has this very ROM (by its contents, not its file name), or it's marked Free to share (then it's sent to whoever needs it)
    private fun linkable(g: Game) = g.path != null && Emus.builtinFor(g.system) != null && g.system !in NOT_LINKABLE && Art.players(g) != 1 &&
        (Party.everyoneHasRom(g) || RomId.shareable(context, g.path))
    private fun toggleShare(g: Game) {
        val p = g.path ?: return
        if (RomId.shareable(context, p)) { RomId.setShareable(context, p, false); kick(); return }
        push(Menu("Is ${g.name} free to share?", listOf(
            Item("No", sub = "It stays on this phone only", pick = { if (menus.isNotEmpty()) menus.removeAt(menus.size - 1); rumble(Fx.CLICK); kick() }),
            Item("Yes, it\u2019s free to share", sub = "Only if its makers let anyone copy it for free (homebrew, public domain, a free release). Sharing games you bought, or copies of them, isn\u2019t allowed",
                pick = { RomId.setShareable(context, p, true); if (menus.isNotEmpty()) menus.removeAt(menus.size - 1); rumble(Fx.CLICK); kick() }))))
    }
    private fun openParty() {
        val v = visible()
        val order = compareByDescending<Game> { it.lastPlayed }.thenBy { it.name.lowercase() }
        val link = v.filter { linkable(it) }.sortedWith(order)
        val cast = v.filter { !linkable(it) && Art.players(it) >= 2 }.sortedWith(order)
        if (link.isEmpty() && cast.isEmpty()) return
        menus.clear(); picker = null
        party = PartyScreen(listOf(link, cast)); rumble(Fx.CLICK); kick()
    }
    private fun closeParty() { party?.closing = true; kick() }
    private fun partyGo() {
        val p = party ?: return; val g = p.cur() ?: return
        if (p.link()) try { java.io.File(context.filesDir, "linkup").writeText(g.path ?: "") } catch (_: Exception) { }          // the game opens and links up by itself
        else java.io.File(context.filesDir, "linkup").delete()
        party = null; rumble(Fx.HEAVY); act.play(g)
    }
    private fun partyMove(dx: Int, dy: Int) {
        val p = party ?: return
        if (dy != 0) { val r = (p.row + dy).coerceIn(0, 1); if (r != p.row && p.rows[r].isNotEmpty()) { p.row = r; rumble(Fx.TICK) } }
        if (dx != 0) { val n = p.rows[p.row].size; val i = (p.sel[p.row] + dx).coerceIn(0, max(0, n - 1)); if (i != p.sel[p.row]) { p.sel[p.row] = i; rumble(Fx.TICK) } }
        kick()
    }
    private fun partyKey(k: Int): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> partyMove(-1, 0); KeyEvent.KEYCODE_DPAD_RIGHT -> partyMove(1, 0)
            KeyEvent.KEYCODE_DPAD_UP -> partyMove(0, -1); KeyEvent.KEYCODE_DPAD_DOWN -> partyMove(0, 1)
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> partyGo()
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> closeParty()
        }
        return true
    }
    private fun partyTap(x: Float, y: Float) {
        val p = party ?: return
        if (p.closeR.contains(x, y)) { closeParty(); return }
        if (p.goR.contains(x, y)) { partyGo(); return }
        for ((r, i, rect) in p.rects) if (rect.contains(x, y)) {
            if (r == p.row && i == p.sel[r]) partyGo() else { p.row = r; p.sel[r] = i; rumble(Fx.TICK); kick() }
            return
        }
    }
    /** true while it's still moving */
    private fun drawParty(c: Canvas, p: PartyScreen, dt: Float): Boolean {
        p.a = pEase(p.a, if (p.closing) 0f else 1f, 9f, dt)
        if (p.closing && p.a < 0.02f) { party = null; return false }
        val g = p.cur()
        c.saveLayerAlpha(0f, 0f, W, H, (p.a * 255).toInt())
        c.drawColor(0xFF0B0D12.toInt())
        drawBlur(c, g, 1f); fill.color = 0xE0000000.toInt(); c.drawRect(0f, 0f, W, H, fill)
        drawHero(c, g, 1f)
        drawFade(c, false)
        val left = edge + 6 * u
        // top: what this is, who's here, and Close
        val who = Party.members.values.map { it.name }.take(3).joinToString(", ")
        semi.textSize = 14 * u; semi.color = Color.WHITE; semi.textAlign = Paint.Align.LEFT
        c.drawText(ellipsize("Party games  \u00B7  You and $who", semi, W * 0.6f), left, contentTop() + 4 * u, semi)
        txt.textSize = 13 * u
        val cwid = txt.measureText("Close") + 44 * u; val bh = 26 * u
        p.closeR.set(W - edge - cwid, contentTop() - 14 * u, W - edge, contentTop() - 14 * u + bh)
        pill(c, p.closeR, "Close", false, false, badge = "B")
        // the selected game: its name and how you'd play it
        val ch = min(H * 0.2f, cardH() * 0.6f); val cw = ch * (if (sq) 1f else 2f / 3f)
        val gap = 10 * u; val labelH = 22 * u
        val row2Top = H - barH - ch - 4 * u; val row1Top = row2Top - labelH - ch - 8 * u
        val nameY = row1Top - labelH - 34 * u
        if (g != null) {
            heavy.textSize = 30 * u; heavy.textAlign = Paint.Align.LEFT
            c.drawText(ellipsize(g.name, heavy, W - left - 30 * u), left, nameY, heavy)
            val players = Art.players(g)
            val sub = listOfNotNull(Systems.byId(g.system)?.name, if (players >= 2) "$players players" else null, if (!p.link()) "Cast: plays on your phone, sent to theirs" else if (Party.everyoneHasRom(g)) "Link: you all have it" else "Link: free to share, sent to anyone who needs it").joinToString("  \u00B7  ")
            semi.textSize = 14 * u; semi.color = 0xE6FFFFFF.toInt()
            c.drawText(ellipsize(sub, semi, W - left - 30 * u), left, nameY + 22 * u, semi); semi.color = Color.WHITE
        }
        // the two rows
        p.rects.clear()
        var moving = abs(p.a - (if (p.closing) 0f else 1f)) > 0.01f
        for (r in 0..1) {
            val top = if (r == 0) row1Top else row2Top
            val list = p.rows[r]
            bold.textSize = 13 * u; bold.textAlign = Paint.Align.LEFT; bold.color = if (r == p.row) Color.WHITE else 0xB3FFFFFF.toInt()
            fill.color = if (r == 0) 0xFF3AB7FF.toInt() else 0xFFC3A6FF.toInt(); c.drawCircle(left + 4 * u, top - 11.5f * u, 4 * u, fill)          // Link blue, Cast purple
            c.drawText(if (r == 0) "Link" else "Cast", left + 14 * u, top - 7 * u, bold)
            semi.textSize = 12 * u; semi.color = 0x99FFFFFF.toInt()
            val lw = 14 * u + bold.measureText(if (r == 0) "Link" else "Cast")
            c.drawText(if (r == 0) "you both have it, as smooth as playing alone" else "only you have it, 2+ players", left + lw + 10 * u, top - 7 * u, semi); semi.color = Color.WHITE
            bold.color = Color.WHITE
            if (list.isEmpty()) {
                semi.textSize = 13 * u; semi.color = 0x80FFFFFF.toInt()
                c.drawText(if (r == 0) "No games you both have yet" else "No other games for 2 or more players", left, top + ch / 2, semi); semi.color = Color.WHITE
                continue
            }
            // keep the selected card in view, gliding
            val visible = max(1, ((W - left - edge) / (cw + gap)).toInt())
            val want = (p.sel[r] - visible + 2).coerceAtLeast(0).toFloat()
            p.scroll[r] = pEase(p.scroll[r], want, 10f, dt); if (abs(p.scroll[r] - want) > 0.01f) moving = true
            for (i in list.indices) {
                val x = left + (i - p.scroll[r]) * (cw + gap)
                if (x > W || x + cw < 0) continue
                val focused = r == p.row && i == p.sel[r]
                c.save(); c.translate(x, top); drawCard(c, list[i], cw, ch, 0f, focused); c.restore()
                p.rects.add(Triple(r, i, RectF(x, top, x + cw, top + ch)))
            }
        }
        // A: play it this way
        val go = if (p.link()) "Link up" else "Cast"
        val gw = txt.measureText(go) + 44 * u
        p.goR.set(W - edge - gw, H - barH / 2 - bh / 2 - barLift, W - edge, H - barH / 2 + bh / 2 - barLift)
        if (g != null) pill(c, p.goR, go, true, padMode, badge = "A") else p.goR.setEmpty()
        c.restore()
        return moving
    }

    private fun pEase(v: Float, t: Float, k: Float, dt: Float): Float { val n = v + (t - v) * (1f - exp(-dt * k)); return if (abs(t - n) > 0.0015f) n else t }

    // ---------- Game Night (a party): what everyone can play ----------
    private val NIGHT = "\u0000night"
    private fun nightGame(g: Game) = Party.members.isNotEmpty() && (Party.everyoneHas(g) || Art.players(g) >= 2)
    private var nightBefore: String? = null; private var nightAuto = false
    /** guests with ArmPlay came or went: the Library turns to Game Night by itself (and back when the party is over) */
    private fun partyChanged() {
        val on = Couch.info.running && Party.members.isNotEmpty()
        // someone new joined: the party games screen comes up (full screen, like the home screen)
        val count = if (Couch.info.running) Party.members.size else 0
        if (count > partySeen && visiting == null) openParty()
        partySeen = count
        if (count == 0) party = null
        if (on && !nightAuto && visiting == null) {
            nightAuto = true; nightBefore = filter; filter = NIGHT; rebuild(); libSel = 0; libYTarget = 0f
            toast("Game Night: ${lib.size} games this party can play (Library \u2192 Show to change)")
        } else if (!on && nightAuto) { nightAuto = false; if (filter == NIGHT) { filter = nightBefore; rebuild(); libSel = 0; libYTarget = 0f } }
        else if (filter == NIGHT) rebuild()
        kick()
    }

    // ---------- challenges ----------
    private fun chalSub(c: Challenges.Ch): String {
        val who = if (c.from == PalPass.myId) "You set it" + (if (c.toN.isNotEmpty()) " for ${c.toN}" else " for anyone") else "From ${c.fromN}" + (if (c.to == PalPass.myId) " to you" else "")
        val state = if (c.open) "Open" else if (c.bestBy == PalPass.myId) "You beat it!" else "Beaten by ${c.bestByN}"
        return listOfNotNull(who, c.note.ifEmpty { null }, state).joinToString(" \u2022 ")
    }
    private fun openChallenges(g: Game) {
        val v = visiting
        val mine = Challenges.forGame(g)
        val theirs = if (v != null) PalPass.shelfChallenges(v.id).filter { it.key == Challenges.keyOf(g) && it.open && mine.none { m -> m.id == it.id } } else emptyList()
        val items = ArrayList<Item>()
        for (c in theirs) items.add(Item("${Challenges.KINDS[c.kind]}: ${c.line()}", { "Take it on" }, sub = chalSub(c), pick = { Challenges.adopt(c); menus.removeAt(menus.size - 1); openChallenges(g) }))
        for (c in mine) items.add(Item("${Challenges.KINDS[c.kind]}: ${c.line()}", { if (c.open) null else "Done" }, sub = chalSub(c), pick = { openChallenge(c, g) }))
        items.add(Item(if (v != null) "Challenge ${v.name} on this game" else "New challenge", sub = "Your result, for them to beat", pick = { newChallenge(g, v) }))
        push(Menu("Challenges \u2022 ${g.name}", items))
    }
    private fun openAllChallenges() {
        val l = Challenges.all().sortedWith(compareByDescending<Challenges.Ch> { it.open && it.bestBy != PalPass.myId }.thenByDescending { it.open }.thenByDescending { maxOf(it.made, it.beatAt) })
        push(Menu("Challenges", if (l.isEmpty()) listOf(Item("None yet: open a game\u2019s options (or a friend\u2019s shelf) and pick Challenges"))
            else l.map { c -> Item("${c.game}", { Challenges.KINDS[c.kind] }, sub = c.line() + " \u2022 " + chalSub(c), pick = { openChallenge(c, null) }) }))
    }
    private fun openChallenge(c: Challenges.Ch, g: Game?) {
        val items = ArrayList<Item>()
        items.add(Item("Best so far", { c.line() }, sub = chalSub(c)))
        if (c.open) items.add(Item("Post my result", sub = if (c.kind == Challenges.TIME) "As m:ss.xxx (1:52.330) or seconds" else "A number", pick = {
            act.askText("Your result", Challenges.KINDS[c.kind], "") { t ->
                val v = Challenges.parse(c.kind, t)
                if (v == null) toast("That doesn\u2019t look like a ${if (c.kind == Challenges.TIME) "time" else "number"}")
                else if (!Challenges.better(c.kind, v, c.best)) toast("Not quite: ${c.line()} is still ahead")
                else { val prev = if (c.bestBy == PalPass.myId) null else c.bestByN; val beat = Challenges.post(c, v); menus.clear(); rumble(Fx.HEAVY); toast(if (beat) "You beat ${prev ?: "it"}! ${Challenges.fmt(c.kind, v)}" else "New best: ${Challenges.fmt(c.kind, v)}") }
                kick()
            } }))
        if (!c.open && c.bestBy == PalPass.myId && c.from != PalPass.myId) items.add(Item("Challenge back", sub = "Set your ${Challenges.fmt(c.kind, c.best)} for ${c.fromN} to beat", pick = {
            menus.clear(); Challenges.create(Game("x", c.game, c.sys), c.kind, c.best, "", c.from, c.fromN); toast("Challenge sent to ${c.fromN} (next time you party or pass)"); kick() }))
        items.add(Item("Delete", sub = "Only from this phone", pick = { confirm("This challenge (${c.game}, ${c.line()}) is deleted from this phone", "Keeps the challenge", "delete it") { Challenges.remove(c.id) } }))
        push(Menu("${Challenges.KINDS[c.kind]} \u2022 ${c.game}", items))
    }
    private fun newChallenge(g: Game, v: PalPass.Pal?) {
        push(Menu("What kind?", Challenges.KINDS.mapIndexed { k, name -> Item(name, sub = when (k) { Challenges.TIME -> "Lowest time wins: a time trial, a speedrun"; Challenges.ACH -> "Most achievements unlocked in it"; else -> "Highest score wins" }, pick = {
            act.askText("Your ${name.lowercase()}", if (k == Challenges.TIME) "1:52.330" else "12345", "") { t ->
                val value = Challenges.parse(k, t)
                if (value == null) { toast("That doesn\u2019t look like a ${if (k == Challenges.TIME) "time" else "number"}"); return@askText }
                fun send(to: String, toN: String) { Challenges.create(g, k, value, "", to, toN); menus.clear(); rumble(Fx.HEAVY); toast("Challenge set: ${Challenges.fmt(k, value)}" + if (toN.isNotEmpty()) " for $toN" else ""); kick() }
                if (v != null) { send(v.id, v.name); return@askText }
                // who for: anyone, the people in this party, or someone you've passed
                val who = ArrayList<Item>()
                who.add(Item("Anyone", sub = "Your party and everyone who sees your shared shelf", pick = { send("", "") }))
                for (m in Party.members.values.distinctBy { it.id }) who.add(Item(m.name, { "In the party" }, pick = { send(m.id, m.name) }))
                for (e in PalPass.encounters().sortedByDescending { it.last }.take(12)) if (Party.members.values.none { it.id == e.id }) who.add(Item("${PalPass.ICONS[e.icon]} ${e.name}", { palAgo(e.last) }, pick = { send(e.id, e.name) }))
                push(Menu("Who for?", who))
            } }) }))
    }
    /** anything that deletes: two screens, "keep it" first (where the cursor starts), and the final button only works after a moment, so a mashed A can't get through */
    private fun confirm(what: String, lost: String, verb: String, then: () -> Unit) {
        push(Menu("Are you sure?", listOf(
            Item("No, keep it", sub = lost, pick = { if (menus.isNotEmpty()) menus.removeAt(menus.size - 1); rumble(Fx.CLICK); kick() }),
            Item("Yes, $verb", sub = what, pick = {
                val at = SystemClock.uptimeMillis(); fun ready() = SystemClock.uptimeMillis() - at >= 1500
                push(Menu("Last check", listOf(
                    Item("No, go back", sub = "Nothing is deleted", pick = { menus.clear(); kick() }),
                    Item("${verb.replaceFirstChar { it.uppercase() }} for good", { if (ready()) null else "wait\u2026" }, sub = "$what. This can\u2019t be undone",
                        pick = { if (!ready()) toast("Wait a moment, then press it again") else { menus.clear(); rumble(Fx.HEAVY); then(); kick() } }))))
                ui.postDelayed({ kick() }, 1550)
            }))))
    }

    private fun palAgo(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60000
        return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} d ago" }
    }
    private fun openFriends() {
        val l = PalFriends.friends()
        push(Menu("PalPass friends", listOf(Item("Add a friend", sub = "Shows your code. Your friend scans it with their camera app, then you scan theirs", pick = { act.showMyCode() })) +
            l.map { f ->
                val near = f.kid in PalFriends.nearbyNow().map { it.kid }
                Item("\u2605 ${f.name}", { if (near) "Nearby" else null }, sub = "Added ${palAgo(f.added)}" + (if (near) "" else ". Shows up here once you are both on PalPass and close"),
                    pick = { push(Menu(f.name, listOf(Item("Remove friend", sub = "They won\u2019t show as nearby any more", pick = { confirm("${f.name} is removed from your friends. You both have to scan codes again to be friends", "Keeps ${f.name} as a friend", "remove ${f.name}") { PalFriends.remove(f.kid); toast("Removed ${f.name}") } })))) })
            }))
    }
    private fun drawNearby(c: Canvas) {
        if (!PalPass.on) return
        val near = PalFriends.nearbyNow(); if (near.isEmpty()) return
        val s = "\u2605 " + near.take(3).joinToString(", ") { it.name } + (if (near.size > 3) " +${near.size - 3}" else "") + " nearby"
        txt.textSize = 13 * u; txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
        val w = txt.measureText(s) + 24 * u; val x = topEdge(); val y = topH + 8 * u
        rf.set(x, y, x + w, y + 26 * u); fill.color = 0x73000000; c.drawRoundRect(rf, 13 * u, 13 * u, fill)
        c.drawText(s, x + 12 * u, y + 18 * u, txt)
    }
    private fun openPalList() {
        val l = PalPass.encounters()
        push(Menu("PalPass encounters", if (l.isEmpty()) listOf(Item(if (PalPass.on) "Nobody yet: it works when you pass another ArmPlay player with PalPass on" else "Turn PalPass on first"))
        else l.map { e ->
            Item("${PalPass.ICONS[e.icon]} ${e.name}", { if (e.count > 1) "\u00D7${e.count}" else null },
                sub = listOfNotNull(palAgo(e.last), e.greeting.ifEmpty { null }, if (e.mutual.isNotEmpty()) "In common: " + e.mutual.take(4).joinToString(", ") + (if (e.mutual.size > 4) " +${e.mutual.size - 4}" else "") else null).joinToString(" \u2022 "),
                pick = { openPal(e) })
        } + listOf(Item("Forget everyone", sub = "Clears this list (people you blocked stay blocked)", pick = { confirm("Everyone you have met, how often, games in common and any shelves they shared are deleted", "Keeps your encounters", "forget everyone") { PalPass.forgetAll() } }))))
    }
    private fun openPal(e: PalPass.Pal) {
        push(Menu("${PalPass.ICONS[e.icon]} ${e.name}", listOfNotNull(
            Item("Met", { "${e.count} time${if (e.count == 1) "" else "s"}" }, sub = "First: ${palAgo(e.first)}. Last: ${palAgo(e.last)}"),
            e.greeting.takeIf { it.isNotEmpty() }?.let { Item("Says", { it }) },
            e.fav.takeIf { it.isNotEmpty() }?.let { Item("Favorite game", { it }) },
            e.top.takeIf { it.isNotEmpty() }?.let { Item("Most played", { it }) },
            if (PalPass.shelfOf(e.id).isNullOrEmpty()) null else Item("View their shelf", { "View only" }, sub = "Their game cases, as they have them on their shelf", pick = { startVisit(e) }),
            Item("Games in common", { "${e.mutual.size}" }, sub = if (e.mutual.isEmpty()) "None found (or they don\u2019t share their games)" else e.mutual.joinToString(", ")),
            *(if (e.recent.isEmpty()) emptyArray() else arrayOf(Item("Their games", sub = "Played lately first"))),
            *e.recent.map { Item("   " + it.second, { Systems.byId(it.first)?.name ?: it.first }) }.toTypedArray(),
            Item("Block", sub = "Removes them and ignores them from now on", pick = { confirm("${e.name} and everything saved about them (their card, shelf, times met) are deleted, and they're ignored from now on", "Keeps ${e.name}", "block ${e.name}") { PalPass.block(e.id); toast("Blocked ${e.name}") } }))))
    }
    private fun openWorld() {
        val w = PalPass.world()
        if (w.isEmpty()) { push(Menu("PalPass World Library", listOf(Item("Empty so far: games show up here as you pass players who share what they play")))); return }
        val top = w.take(300)
        val games = top.map { Game("world:${it.system}:${PalPass.norm(it.title)}", it.title, it.system) }
        val have = all.map { it.system + ":" + PalPass.norm(it.name) }.toHashSet()
        menus.clear(); worldView = WorldView(games, top.map { it.players }, have); rumble(Fx.CLICK); kick()
    }
    private fun worldCols() = max(4, ((W - 2 * edge + 8 * u) / (92 * u)).toInt())
    private fun worldCw() = (W - 2 * edge - (worldCols() - 1) * 8 * u) / worldCols()
    private fun worldCh() = worldCw() * (if (Prefs.cardShape == 1) 1f else 1.38f)
    private fun worldRowH() = worldCh() + 22 * u
    private fun worldTop() = 76 * u
    private fun worldFootH() = 50 * u
    private fun worldMaxTop(v: WorldView) = max(0f, ((v.items.size + worldCols() - 1) / worldCols()) * worldRowH() - (H - worldTop() - worldFootH()))
    private fun worldInfo(v: WorldView) {
        val g = v.items.getOrNull(v.sel) ?: return
        val who = v.who.getOrNull(v.sel) ?: return
        toast(g.name + ": " + who.take(6).joinToString(", ") + (if (who.size > 6) " +${who.size - 6}" else ""))
    }
    private fun drawWorld(c: Canvas, v: WorldView) {
        fill.color = 0xF70B0D12.toInt(); c.drawRect(0f, 0f, W, H, fill)
        heavy.textSize = 22 * u; heavy.textAlign = Paint.Align.LEFT
        c.drawText("PalPass World Library", edge, 40 * u, heavy)
        txt.textSize = 13.5f * u; txt.color = 0xB3FFFFFF.toInt(); txt.textAlign = Paint.Align.LEFT
        c.drawText("${v.items.size} games played by the people you have passed", edge, 62 * u, txt); txt.color = Color.WHITE
        val xx = W - edge - 14 * u; val xy = 34 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        val cols = worldCols(); val cw = worldCw(); val ch = worldCh(); val rh = worldRowH(); val top = worldTop(); val foot = worldFootH(); val gap = 8 * u
        val view = H - top - foot
        if (v.follow) { val sy = (v.sel / cols) * rh; if (sy < v.topTarget) v.topTarget = sy; if (sy + rh > v.topTarget + view) v.topTarget = sy + rh - view }
        if (!dragging && scStep(v, worldMaxTop(v))) postInvalidateOnAnimation()
        c.save(); c.clipRect(0f, top - 4 * u, W, H - foot)
        for ((i, g) in v.items.withIndex()) {
            val y = top + (i / cols) * rh - v.top
            if (y > H || y + rh < top - 4 * u) continue
            val x = edge + (i % cols) * (cw + gap)
            c.save(); c.translate(x, y)
            drawCard(c, g, cw, ch, 0f, i == v.sel && padMode)
            if (v.have.contains(g.system + ":" + PalPass.norm(g.name))) {               // you have this one too
                fill.color = 0xE6101218.toInt(); c.drawCircle(cw - 10 * u, ch - 10 * u, 8 * u, fill)
                stroke.color = 0xFF7CE0A0.toInt(); stroke.strokeWidth = 2 * u
                c.drawLine(cw - 14 * u, ch - 10 * u, cw - 11 * u, ch - 7 * u, stroke); c.drawLine(cw - 11 * u, ch - 7 * u, cw - 6 * u, ch - 13 * u, stroke)
            }
            semi.textSize = 10.5f * u; semi.textAlign = Paint.Align.LEFT; semi.color = if (i == v.sel) Color.WHITE else 0xCCFFFFFF.toInt()
            c.drawText(ellipsize(g.name, semi, cw), 0f, ch + 15 * u, semi); semi.color = Color.WHITE
            c.restore()
        }
        c.restore()
        // the picked game, along the bottom
        val g = v.items.getOrNull(v.sel)
        if (g != null) {
            fill.color = 0xF0151821.toInt(); c.drawRect(0f, H - foot, W, H, fill)
            val who = v.who.getOrNull(v.sel).orEmpty()
            semi.textSize = 15 * u; c.drawText(ellipsize(g.name, semi, W - 2 * edge), edge, H - foot + 20 * u, semi)
            txt.textSize = 12.5f * u; txt.color = 0xB3FFFFFF.toInt()
            c.drawText(ellipsize(sysName(g) + "  \u2022  " + who.take(4).joinToString(", ") + (if (who.size > 4) " +${who.size - 4}" else ""), txt, W - 2 * edge), edge, H - foot + 39 * u, txt)
            txt.color = Color.WHITE
        }
    }

    private fun onOff(b: Boolean) = if (b) "On" else "Off"

    fun openSettings() {
        if (setPage == null) snapBehind()
        val items = listOf(
            Item("Games folder", { Prefs.romDir.substringAfterLast("/0/").ifEmpty { Prefs.romDir } }, sub = "One folder per console inside it: ROMs/GBA, ROMs/PS1\u2026", pick = { act.pickFolder() }),
            Item("Game data folder", { Prefs.dataDir.substringAfterLast("/0/").ifEmpty { Prefs.dataDir } }, sub = "Saves, states, BIOS and emulator files, never in your ROMs folder: Game Data/GBA, Game Data/PS1\u2026", pick = { act.pickDataFolder() }),
            Item("Scan for games", pick = { act.rescan(); toast("Scanning…") }),
            Item("Home layout", { if (Prefs.layout == 0) "Carousel" else "Row" },
                left = { Prefs.layout = 1 - Prefs.layout; kick() }, right = { Prefs.layout = 1 - Prefs.layout; kick() }, pick = { Prefs.layout = 1 - Prefs.layout; kick() }),
            Item("Card shape", { if (sq) "Square" else "Tall" }, sub = "Tall box art, or square",
                left = { toggleShape() }, right = { toggleShape() }, pick = { toggleShape() }),
            Item("Library sort", { SORTS[curSort()] },
                left = { setSort((curSort() + 2) % 3); rebuild() }, right = { cycleSort() }, pick = { cycleSort() }),
            Item("Tilt to look around", { if (Prefs.p.getBoolean("caseTilt", true)) "On" else "Off" },
                sub = "In a game case\u2019s 3D view, tilting the phone tilts the case a little, like holding it. The sticks and your finger still turn it all the way",
                left = { toggleTilt() }, right = { toggleTilt() }, pick = { toggleTilt() }),
            Item("Shelf look", { if (Prefs.shelfTheme == 1) "ArmPlay" else "Wood" }, sub = "Wood: a wooden bookshelf. ArmPlay: plain dark shelves in the app's own colours",
                left = { Prefs.shelfTheme = 1 - Prefs.shelfTheme; kick() }, right = { Prefs.shelfTheme = 1 - Prefs.shelfTheme; kick() }, pick = { Prefs.shelfTheme = 1 - Prefs.shelfTheme; kick() }),
            Item("Library style", { if (!Prefs.libShelf) "Grid" else if (Prefs.libSpines) (if (Prefs.libAngle) "Angled" else "Spines") else "Shelves" }, sub = "Angled: the same shelf, with each case turned so you see its front as well as its spine. Spines: games stand on the shelf by their spines, in real case sizes; pick one to pull it out and see the front. Shelves: box art standing on wooden shelves, one stack per console. L2 / R2 (or the arrows by a console\u2019s name) jump between consoles",
                left = { toggleShelf() }, right = { toggleShelf() }, pick = { toggleShelf() }),
            Item("Home button setup", { if (act.homeButtonOn()) "On" else "Off" },
                sub = "So the controller\u2019s Home button opens ArmPlay from any game", pick = { openHomeSetup() }),
            Item("Back up settings and art", sub = "Saves everything you set up (settings, history, covers) as one file you choose where to keep",
                pick = { act.exportBackup() }),
            Item("Restore from backup", sub = "Brings it all back after reinstalling ArmPlay. ArmPlay restarts when it\u2019s done",
                pick = { confirm("Everything in ArmPlay now (settings, play history, covers) is replaced by what's in the backup", "Keeps everything as it is", "restore the backup") { act.importBackup() } }),
            Item("PalPass", { if (PalPass.on) "On" else "Off" }, sub = "Swap gamer cards with other ArmPlay players you pass, over Bluetooth. No account, no internet: it all stays on your phone. Off until you turn it on",
                left = { act.togglePalPass() }, right = { act.togglePalPass() }, pick = { act.togglePalPass() }),
            Item("PalPass name", { PalPass.name.ifEmpty { "Player" } }, sub = "Shown to everyone you pass: use a nickname if you would rather not use your real name",
                pick = { act.askText("PalPass name", "Your name", PalPass.name) { if (PalPass.ok(it)) { PalPass.name = it; kick() } else toast("That name isn\u2019t allowed on PalPass") } }),
            Item("PalPass greeting", { PalPass.greeting.ifEmpty { "None" } }, sub = "A short line on your card",
                pick = { act.askText("PalPass greeting", "Say hi (40 letters)", PalPass.greeting) { if (PalPass.ok(it)) { PalPass.greeting = it; kick() } else toast("That greeting isn\u2019t allowed on PalPass") } }),
            Item("PalPass icon", { PalPass.ICONS[PalPass.icon] }, left = { PalPass.icon -= 1; kick() }, right = { PalPass.icon += 1; kick() }, pick = { PalPass.icon += 1; kick() }),
            Item("PalPass: share my games", { if (PalPass.shareLib) "On" else "Off" },
                sub = "Lets people see which of THEIR games you also have. They get fingerprints, never your list. Hidden games are never shared",
                left = { PalPass.shareLib = !PalPass.shareLib; kick() }, right = { PalPass.shareLib = !PalPass.shareLib; kick() }, pick = { PalPass.shareLib = !PalPass.shareLib; kick() }),
            Item("Challenges", { Challenges.waiting().size.takeIf { it > 0 }?.let { "$it to beat" } ?: "${Challenges.all().count { it.open }}" },
                sub = "Scores, times and achievement counts set between you and your friends. They travel in parties and on shared shelves", pick = { openAllChallenges() }),
            Item("PalPass: share my shelf", { if (PalPass.shareShelf) "On" else "Off" },
                sub = "Lets people you pass look through your shelf, view only: every game's case, its art and play time. Hidden games are never shared",
                left = { PalPass.shareShelf = !PalPass.shareShelf; kick() }, right = { PalPass.shareShelf = !PalPass.shareShelf; kick() }, pick = { PalPass.shareShelf = !PalPass.shareShelf; kick() }),
            Item("PalPass: share what I play", { if (PalPass.shareFav) "On" else "Off" },
                sub = "The names of your games (up to 100, never hidden ones), so they show up in other players\u2019 World Library",
                left = { PalPass.shareFav = !PalPass.shareFav; kick() }, right = { PalPass.shareFav = !PalPass.shareFav; kick() }, pick = { PalPass.shareFav = !PalPass.shareFav; kick() }),
            Item("PalPass friends", { PalFriends.nearbyNow().size.let { n -> PalFriends.friends().size.toString() + if (n > 0) " \u2022 $n nearby" else "" } },
                sub = PalFriends.nearbyNow().let { n -> if (n.isEmpty()) "Show your code to a friend and scan theirs. Both of you need to add each other" else "Nearby: " + n.joinToString(", ") { it.name } },
                pick = { openFriends() }),
            Item("PalPass: friends of friends", { if (PalPass.shareRelay) "On" else "Off" },
                sub = "Friends you added swap, in secret, the game titles in their World Library (no names). Only friends can read it. Turn it on to give and get",
                left = { PalPass.shareRelay = !PalPass.shareRelay; kick() }, right = { PalPass.shareRelay = !PalPass.shareRelay; kick() }, pick = { PalPass.shareRelay = !PalPass.shareRelay; kick() }),
            Item("PalPass encounters", { "${PalPass.encounters().size}" }, sub = "Everyone you have passed",
                pick = { openPalList() }),
            Item("PalPass World Library", { "${PalPass.world().size}" }, sub = "Games the people you passed play",
                pick = { openWorld() }),
            Item("Party", { if (CouchService.instance != null) "On" else "Off" }, sub = "Make a party of up to 8 players that carries on from game to game: guests see your screen and play as Player 2 to 8. No internet needed",
                pick = { act.startActivity(Intent(act, CouchLobbyActivity::class.java)) }),
            Item("Join a party", sub = "Tap phones with the host (NFC), or paste the link from the host\u2019s party screen",
                pick = { act.startActivity(Intent(act, CouchJoinActivity::class.java)) }),
            Item("Discord", { DiscordPresence.label() }, sub = "Show what you\u2019re playing on your Discord profile, for your Discord friends to see",
                pick = { openDiscord() }),
            Item("Save game records", { if (Races.on) "On" else "Off" }, sub = "While you play in ArmPlay\u2019s own emulator: races (place, time, laps) and, for games ArmPlay can read, time played, lives lost and progress (each game\u2019s Stats page). Small text files",
                pick = { Races.on = !Races.on; kick() }),
            Item("Clear game records", { val k = (Races.size(act) + GameStats.size(act)) / 1024; if (k > 0) "$k KB" else null }, sub = "Deletes every saved result in every game",
                pick = { confirm("Every saved result in every game is deleted", "Keeps your records", "clear game records") { Races.clear(act); GameStats.clearAll(act) } }),
            Item("Party log", { "${CrashLog.notes(act).size}" }, sub = "What the party did last (joins, leaves, why it ended): useful if something closes by itself",
                pick = { val n = CrashLog.notes(act)
                    push(Menu("Party log", (if (n.isEmpty()) listOf(Item("Nothing yet")) else n.take(80).flatMap { l -> l.chunked(70).map { Item(it) } }) + listOf(Item("Clear it", pick = { confirm("The party log is deleted", "Keeps the log", "clear the log") { CrashLog.clearNotes(act) } })))) }),
            Item("Controllers Android sees", sub = "Every controller, keyboard or mouse Android lists right now. If a game thinks a controller is plugged in, it is one of these",
                pick = {
                    val lines = ArrayList<String>()
                    try {
                        for (id in android.view.InputDevice.getDeviceIds()) {
                            val d = android.view.InputDevice.getDevice(id) ?: continue
                            val srcs = d.sources
                            val pad = (srcs and android.view.InputDevice.SOURCE_GAMEPAD) == android.view.InputDevice.SOURCE_GAMEPAD || (srcs and android.view.InputDevice.SOURCE_JOYSTICK) == android.view.InputDevice.SOURCE_JOYSTICK
                            val mouse = (srcs and android.view.InputDevice.SOURCE_MOUSE) == android.view.InputDevice.SOURCE_MOUSE
                            val kb = d.keyboardType == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC
                            if (id < 0 || !(pad || mouse || kb || d.name.contains("ArmPlay"))) continue
                            lines.add(d.name + " \u2014 " + (if (pad) "controller" else if (mouse) "mouse" else if (kb) "keyboard" else "other"))
                        }
                    } catch (_: Exception) {}
                    val rows = ArrayList<Item>()
                    if (lines.isEmpty()) rows.add(Item("Nothing listed")) else for (ln in lines) for (part in ln.chunked(70)) rows.add(Item(part))
                    push(Menu("Controllers Android sees", rows)) }),
            Item("Remove leftover controllers", sub = "If a party\u2019s virtual controller is still listed in a game after the party ended",
                pick = { Thread { CouchPads.killStray() }.start(); toast("Asked Android to remove them") }),
            Item("Party network", { if (Couch.netMode == 0) "Private hotspot" else "Current Wi-Fi or my hotspot" },
                sub = "Private hotspot makes a Wi-Fi just for the party. If your phone can\u2019t do that, use a Wi-Fi everyone is on, or turn on your own hotspot",
                left = { Couch.netMode = 1 - Couch.netMode; kick() }, right = { Couch.netMode = 1 - Couch.netMode; kick() }, pick = { Couch.netMode = 1 - Couch.netMode; kick() }),
            Item("Party quality", { Couch.qualityName() }, sub = "Sharper looks better but needs a stronger Wi-Fi. Split-screen zooms in, so use Sharp or Ultra for it. It lowers by itself as more players join",
                left = { Couch.quality = (Couch.quality + 3) % 4; kick() }, right = { Couch.quality = (Couch.quality + 1) % 4; kick() }, pick = { Couch.quality = (Couch.quality + 1) % 4; kick() }),
            // Profile > Help: short guides, each a page to read (see GUIDES)
            Item("Getting around", sub = "The buttons on Home, in the Library and on the shelf", pick = { openGuide(0) }),
            Item("Playing games", sub = "The game menu, saving, controls and screens", pick = { openGuide(1) }),
            Item("Parties", sub = "Playing together on one game", pick = { openGuide(2) }),
            Item("Records and achievements", sub = "Races, best times and RetroAchievements", pick = { openGuide(3) }),
            Item("Discord and your PC", sub = "Showing what you play, and PC games", pick = { openGuide(4) }),
            Item("Last crash", { if (CrashLog.last(act) != null) "Saved" else "None" }, sub = "If ArmPlay closes by itself, what went wrong is saved here (it never leaves your phone)",
                pick = { val t = CrashLog.last(act)
                    if (t == null) toast("No crash saved")
                    else push(Menu("Last crash", t.lines().filter { it.isNotBlank() }.flatMap { l -> l.trim().chunked(70) }.take(40).map { Item(it) } + listOf(Item("Clear it", pick = { confirm("The saved crash report is deleted", "Keeps the report", "clear it") { CrashLog.clear(act) } })))) }),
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
                        Item("Forget", sub = "Turns off FPS, airplane mode and the other extras", pick = { confirm("The wireless debugging pairing is deleted: FPS, airplane mode and the other extras stop until you pair again", "Keeps the helper paired", "forget the helper") { Adb.forget() } }))))
                    else { toast("Connecting\u2026"); Adb.ensure { ok -> toast(if (ok) "Connected" else if (Adb.state == Adb.State.NO_WIFI) "Needs Wi-Fi" else "Turn on Wireless debugging, then try again") } }
                }),
            Item("Where you play", { if (Prefs.wherePlay && Places.allowed(context)) "On" else "Off" },
                sub = "Recaps show where you play: rough area only (about 1 km), kept on your phone",
                left = { act.toggleWherePlay() }, right = { act.toggleWherePlay() }, pick = { act.toggleWherePlay() }),
            Item("Forget my places", sub = "Removes every place from your sessions", pick = { confirm("Every place saved with your play sessions is deleted", "Keeps your places", "forget my places") { Places.forgetAll(); toast("Places forgotten") } }),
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
            Item("My PC picture", { if (Prefs.pcComputer) "Computer" else "Moonlight icon" }, sub = "What the My PC card shows",
                left = { Prefs.pcComputer = !Prefs.pcComputer }, right = { Prefs.pcComputer = !Prefs.pcComputer }, pick = { Prefs.pcComputer = !Prefs.pcComputer }),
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
            Item("DroidDeck loading screen", { "${Prefs.ddLoadSecs} s" }, sub = "How long ArmPlay\u2019s loading screen covers DroidDeck\u2019s SteamOS menu and startup animation. Raise it if you still see them, lower it if the game is ready sooner",
                left = { Prefs.ddLoadSecs -= 5; kick() }, right = { Prefs.ddLoadSecs += 5; kick() }, pick = { Prefs.ddLoadSecs = if (Prefs.ddLoadSecs >= 120) 10 else Prefs.ddLoadSecs + 5; kick() }),
            Item("Check DroidDeck", sub = "What ArmPlay found in DroidDeck (if games are missing, send a screenshot of this)", pick = {
                push(Menu("DroidDeck", (DroidDeck.report.ifEmpty { listOf("Nothing yet: tap Scan for games first") } +
                    (if (LoadingCover.winLog.isEmpty()) emptyList() else listOf("Last launch, DroidDeck windows:") + LoadingCover.winLog)).flatMap { it.split("\n") }.map { Item(it) }))
            }),
            Item("Play time from Android", { if (Usage.allowed(context)) "On" else "Allow" },
                sub = "Usage access: Android games\u2019 play time, and exact time in emulators", pick = { act.openUsageAccess() }),
            Item("Achievement pop-ups", { onOff(Prefs.achPopups) }, sub = "A banner over the game when you unlock one (needs the Home button helper on)",
                left = { Prefs.achPopups = !Prefs.achPopups }, right = { Prefs.achPopups = !Prefs.achPopups }, pick = { Prefs.achPopups = !Prefs.achPopups }),
            Item("Second screen", { act.otherScreen()?.let { Screens.name(it) } ?: "None connected" },
                sub = "A TV, monitor, or a handheld\u2019s second screen"),
            Item("Display", { act.displayList().joinToString("  |  ") { act.nowMode(it) } }, sub = "Resolution and refresh rate of this screen and the other one. Tap to change",
                pick = { openDisplayMenu() }),
            Item("Phone as remote", { if (Prefs.remote) "On" else "Off" }, sub = "With a TV or second screen: ArmPlay moves to the big screen and this phone shows your games and quick buttons. Games open on the big screen",
                left = { act.toggleRemote() }, right = { act.toggleRemote() }, pick = { act.toggleRemote() }),
            Item("Games open on", { if (Prefs.gamesOnOther) "Other screen" else "This screen" }, sub = "When a second screen is connected",
                left = { Prefs.gamesOnOther = !Prefs.gamesOnOther }, right = { Prefs.gamesOnOther = !Prefs.gamesOnOther }, pick = { Prefs.gamesOnOther = !Prefs.gamesOnOther }),
            Item("Show the game on it", { onOff(Prefs.bannerScreen) }, sub = "Its art and name, big, while you browse",
                left = { Prefs.bannerScreen = !Prefs.bannerScreen; act.updateScreens() }, right = { Prefs.bannerScreen = !Prefs.bannerScreen; act.updateScreens() },
                pick = { Prefs.bannerScreen = !Prefs.bannerScreen; act.updateScreens() }),
            Item("Allow games on it", sub = "If games open on this phone instead of the monitor: lets Android put apps on the other screen (helper needed). Then unplug and replug it",
                pick = { act.allowGamesOnOther() }),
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
            Item("Get all box art again", sub = "Downloads every cover fresh (your own picks stay)", pick = { confirm("Every downloaded cover and spine is deleted and downloaded fresh (your own picks stay)", "Keeps the box art you have", "get all box art again") { Art.redoAll(); toast("Getting all box art again\u2026") } }),
            Item("Cover style", { if (Prefs.boxCovers) "Game boxes" else "Artwork" }, sub = "Artwork: plain cover art. Game boxes: the real box, uncropped",
                left = { toggleCovers() }, right = { toggleCovers() }, pick = { toggleCovers() }),
            Item("Retry missing box art", pick = { Art.retryMissing(); toast("Looking again…"); kick() }),
            Item("Emulators", sub = "Which app opens each console", pick = { openEmulators() }),
            Item("Run & jump buttons", { if (!java.io.File(context.filesDir, "originalJump").exists()) "Y run, B jump" else "Original" },
                sub = "NES, Game Boy and other two-button consoles in ArmPlay’s emulator. Original: B and A side by side like the real controller. Y run, B jump: like Super Mario World (Nintendo layout)",
                left = { toggleComfy() }, right = { toggleComfy() }, pick = { toggleComfy() }),
            Item("Outside emulators get games", { if (Prefs.handoff == 0) "From ArmPlay" else "From their own folder" },
                sub = if (Prefs.handoff == 0) "Only for games you open in another app (RetroArch, PPSSPP\u2026): ArmPlay hands it the game, no setup needed" else "Only for games you open in another app: it reads the game from your ROMs folder, which you add inside that app",
                left = { Prefs.handoff = 1 - Prefs.handoff; kick() }, right = { Prefs.handoff = 1 - Prefs.handoff; kick() }, pick = { Prefs.handoff = 1 - Prefs.handoff; kick() }),
            Item("Rumble", { onOff(Prefs.vibration) },
                left = { Prefs.vibration = !Prefs.vibration }, right = { Prefs.vibration = !Prefs.vibration }, pick = { Prefs.vibration = !Prefs.vibration }),
            Item("Rumble strength", { Rumble.LEVELS[Prefs.rumbleLevel.coerceIn(0, 3)] },
                left = { Prefs.rumbleLevel = (Prefs.rumbleLevel + 3) % 4; rumble(Fx.HEAVY) }, right = { Prefs.rumbleLevel = (Prefs.rumbleLevel + 1) % 4; rumble(Fx.HEAVY) },
                pick = { Prefs.rumbleLevel = (Prefs.rumbleLevel + 1) % 4; rumble(Fx.HEAVY) }),
            Item("Mouse mode", { if (act.homeButtonOn()) "Hold Select + Start" else "Set up" },
                sub = "Turns the controller into a mouse anywhere. Needs the ArmPlay Home button switched on in Accessibility",
                pick = { if (act.homeButtonOn()) openMouseHelp() else act.openAccessibility() }),
            Item("Mouse mode type", { if (Prefs.mouseSystem) "Real mouse (helper)" else "ArmPlay pointer" },
                sub = "Real mouse: with the wireless-debugging helper connected, mouse mode is a virtual mouse that works in every app and game, on any screen. ArmPlay pointer: its own pointer, taps only",
                left = { Prefs.mouseSystem = !Prefs.mouseSystem }, right = { Prefs.mouseSystem = !Prefs.mouseSystem }, pick = { Prefs.mouseSystem = !Prefs.mouseSystem }),
            Item("Pointer speed", { arrayOf("Slow", "Normal", "Fast")[Prefs.pointerSpeed.coerceIn(0, 2)] },
                left = { Prefs.pointerSpeed = (Prefs.pointerSpeed + 2) % 3 }, right = { Prefs.pointerSpeed = (Prefs.pointerSpeed + 1) % 3 }, pick = { Prefs.pointerSpeed = (Prefs.pointerSpeed + 1) % 3 }),
            Item("Use controller rumble", { if (Prefs.padRumble) "Controller" else "Phone" },
                sub = if (padHasRumble()) "Your controller has rumble motors" else "No controller with rumble connected, so the phone vibrates",
                left = { Prefs.padRumble = !Prefs.padRumble }, right = { Prefs.padRumble = !Prefs.padRumble }, pick = { Prefs.padRumble = !Prefs.padRumble }),
            Item("Controller shortcuts", { if (Prefs.p.getBoolean("padShortcuts", true)) "On" else "Off (fastest)" },
                sub = "Home button, quick menu and mouse mode. Turn off if buttons feel delayed in a game: they then go straight to the game",
                left = { toggleShortcuts() }, right = { toggleShortcuts() }, pick = { toggleShortcuts() }),
            Item("Open games without asking", sub = "Opens ArmPlay\u2019s permissions: allow it to open other apps", pick = { act.openAppPermissions() }),
            Item("Show hidden games", { onOff(Prefs.showHidden) },
                left = { Prefs.showHidden = !Prefs.showHidden; rebuild() }, right = { Prefs.showHidden = !Prefs.showHidden; rebuild() },
                pick = { Prefs.showHidden = !Prefs.showHidden; rebuild() }),
            Item("ArmPlay " + (try { context.packageManager.getPackageInfo(context.packageName, 0).versionName } catch (_: Exception) { "" }), sub = "${all.size} games • ${Prefs.romDir}"),
        )
        val by = items.associateBy { it.label }
        fun pick(vararg names: String) = names.mapNotNull { n -> by[n] ?: items.firstOrNull { it.label.startsWith(n) } }
        val keep = setPage?.let { it.cat } ?: 0
        fun head(t: String) = Item("\u00A7" + t)          // a section heading inside a page
        fun sec(vararg parts: Any): List<Item> = parts.flatMap { x -> if (x is String) listOf(head(x)) else (x as List<*>).filterIsInstance<Item>() }
        allSettings = items
        setPage = SetPage(listOf(
            "Appearance" to sec("Home", pick("Home layout", "Card shape"), "Library", pick("Library sort", "Library style", "Shelf look", "Tilt to look around"),
                "Box art", pick("Cover style", "SteamGridDB key", "Get all box art again", "Retry missing box art")),
            "Games" to sec("Folders", pick("Games folder", "Game data folder", "Scan for games"), "What shows", pick("Show hidden games", "Removed games"),
                "Add games", pick("Add a Steam game", "Add an Android app", "Add a DroidDeck game", "Auto-find Android games"),
                "Emulators", pick("Emulators", "Open games without asking", "Run & jump buttons"), "Game records", pick("Save game records", "Clear game records"),
                "Advanced", pick("Outside emulators get games")),
            "Play" to sec("Controller", pick("Rumble", "Rumble strength", "Use controller rumble", "Controller shortcuts", "Screenshot", "Home button setup"),
                "Mouse", pick("Mouse mode", "Mouse mode type", "Pointer speed"),
                "TV or second screen", pick("Second screen", "Games open on", "Show the game on it", "Allow games on it", "Move ArmPlay to the other screen", "Display"),
                "Over your games", pick("Quick menu", "Performance display", "Volume", "Mini notifications"), "Home screen", pick("Use as Home screen")),
            "Multiplayer" to sec("Party", pick("Party", "Party network", "Party quality", "Join a party"),
                "PalPass", pick("PalPass", "PalPass name", "PalPass greeting", "PalPass icon"),
                "What you share", pick("PalPass: share my games", "PalPass: share my shelf", "PalPass: share what I play", "PalPass: friends of friends"),
                "People", pick("PalPass friends", "PalPass encounters", "Challenges", "PalPass World Library"), "Discord", pick("Discord"),
                "If something\u2019s wrong", pick("Controllers Android sees", "Remove leftover controllers", "Party log")),
            "Devices" to sec("My PC", pick("My PC (Moonlight)", "My PC picture", "App to open on My PC"),
                "DroidDeck", pick("DroidDeck games", "Check DroidDeck", "DroidDeck loading screen"), "Android", pick("Play time from Android"),
                "Remote", pick("Phone as remote")),
            "Profile" to sec("RetroAchievements", pick("RetroAchievements username", "RetroAchievements key", "Check sign-in", "Achievement pop-ups"),
                "Places", pick("Where you play", "Forget my places"),
                "Backup", pick("Back up settings and art", "Restore from backup"), "Help", pick("Getting around", "Playing games", "Parties", "Records and achievements", "Discord and your PC"), "Fix a problem", pick("Wireless debugging helper", "Check FPS", "Last crash", "ArmPlay\u2019s memory"),
                "About", pick("App update", "Support ArmPlay on Ko-fi", "ArmPlay ")),
        ), icons = true).also { it.cat = keep.coerceIn(0, it.cats.size - 1) }
        rumble(Fx.CLICK); kick()
    }

    /** Settings > Screens > Display: each screen with what it runs at now; tap one to pick another mode for it */
    private fun openDisplayMenu() {
        val ds = act.displayList()
        val rows = ArrayList<Item>()
        for (d in ds) {
            val name = if (d.displayId == android.view.Display.DEFAULT_DISPLAY) "This phone" else Screens.name(d)
            rows.add(Item(name, { act.nowMode(d) }, sub = if (act.chosenMode(d) != 0) "ArmPlay asks for a set mode here" else "Automatic", pick = { openModeMenu(d, name) }))
        }
        rows.add(Item("Hold the phone at its top refresh rate", { if (Prefs.p.getBoolean("holdRefresh", false)) "On" else "Off" },
            sub = "Everywhere, not only in ArmPlay. Some phones still drop to 60 Hz while sending video out",
            pick = { act.holdTopRefresh(!Prefs.p.getBoolean("holdRefresh", false)); kick() }))
        push(Menu("Display", rows))
    }
    private fun openModeMenu(d: android.view.Display, name: String) {
        val modes = d.supportedModes.sortedWith(compareByDescending<android.view.Display.Mode> { it.physicalWidth * it.physicalHeight }.thenByDescending { it.refreshRate })
        val rows = ArrayList<Item>()
        rows.add(Item("Automatic", { if (act.chosenMode(d) == 0) "Now" else null }, pick = { act.chooseMode(d, 0); closeTopMenu() }))
        for (m in modes) rows.add(Item(act.modeLabel(m), { if (act.chosenMode(d) == m.modeId) "Now" else null }, pick = { act.chooseMode(d, m.modeId); closeTopMenu() }))
        push(Menu(name, rows))
    }
    private fun closeTopMenu() { if (menus.isNotEmpty()) menus.removeAt(menus.size - 1); rumble(Fx.CLICK); kick() }

    private fun toggleTilt() { Prefs.p.edit().putBoolean("caseTilt", !Prefs.p.getBoolean("caseTilt", true)).apply(); kick() }
    private fun toggleComfy() { val f = java.io.File(context.filesDir, "originalJump"); try { if (f.exists()) f.delete() else f.createNewFile() } catch (_: Exception) { }; kick() }
    private fun toggleShortcuts() { Prefs.p.edit().putBoolean("padShortcuts", !Prefs.p.getBoolean("padShortcuts", true)).apply(); HomeButtonService.instance?.applyKeyFilter(); kick() }
    private fun toggleCovers() { Prefs.boxCovers = !Prefs.boxCovers; Art.shapeChanged(); kick() }

    private fun toggleShape() {
        Prefs.cardShape = 1 - Prefs.cardShape
        Art.shapeChanged(); Art.targetH = (cardH() * 1.05f).toInt().coerceAtLeast(200)
        layoutLib(); clampLib(); libY = libYTarget; kick()
    }

    private fun closeSettings() { if (prevSet != null) { setPage = prevSet; prevSet = null } else { setPage = null; setBg = null }; kick() }

    // ---------- settings page geometry ----------
    private var allSettings: List<Item> = emptyList()
    private fun isHead(it: Item) = it.label.startsWith("\u00A7")
    private fun firstTile(p: SetPage) = p.cats[p.cat].second.indexOfFirst { !isHead(it) }.coerceAtLeast(0)
    /** Settings > Search: every setting whose name (or note) has what you typed */
    private fun searchSettings() {
        act.askText("Search settings", "Rumble, party, folder\u2026", "") { q ->
            val t = q.trim().lowercase(); if (t.isEmpty()) return@askText
            val hits = allSettings.filter { !isHead(it) && (it.label.lowercase().contains(t) || (it.sub ?: "").lowercase().contains(t)) }
            push(Menu("\u201C${q.trim()}\u201D", if (hits.isEmpty()) listOf(Item("Nothing matches: try another word")) else hits))
        }
    }
    /** where each tile and section heading of the open page sits (x, y from the top of the page), and the page's height */
    private fun spLayout(p: SetPage): Pair<List<FloatArray>, Float> {
        val items = p.cats[p.cat].second; val cols = spCols(); val tw = spTileW(); val th = spTileH(); val gap = 10 * u; val hh = 30 * u
        val out = ArrayList<FloatArray>(); var y = 0f; var col = 0
        for ((i, it) in items.withIndex()) {
            if (isHead(it)) { if (col > 0) { y += th + gap; col = 0 }; if (i > 0) y += 8 * u; out.add(floatArrayOf(spX0(), y)); y += hh; continue }
            out.add(floatArrayOf(spX0() + col * (tw + gap), y)); col++
            if (col == cols) { col = 0; y += th + gap }
        }
        if (col > 0) y += th + gap
        return out to y
    }
    private fun spTop() = 66 * u
    private fun spSideW() = 150 * u
    private fun spX0() = edge + spSideW() + 18 * u
    private fun spCols() = max(1, ((W - edge - spX0() + 10 * u) / (185 * u + 10 * u)).toInt())
    private fun spTileW() = (W - edge - spX0() - (spCols() - 1) * 10 * u) / spCols()
    private fun spTileH() = 54 * u
    private fun spMaxTop(p: SetPage): Float = max(0f, spLayout(p).second - (H - spTop() - 14 * u))

    // the Settings page's background: what was behind it when it opened, blurred, under a dark see-through layer (so it isn't distracting)
    private var setBg: Bitmap? = null; private var snapping = false
    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private fun snapBehind() {
        if (W <= 0f || H <= 0f) return
        try {
            val w = max(1, (W / 6).toInt()); val h = max(1, (H / 6).toInt())
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val cv = Canvas(b); cv.scale(w / W, h / H)
            snapping = true; draw(cv); snapping = false
            boxBlur(b, max(2, w / 60)); boxBlur(b, max(2, w / 60)); boxBlur(b, max(2, w / 60))          // (three box blurs make a smooth, Gaussian-like blur)
            setBg = b
        } catch (_: Throwable) { snapping = false; setBg = null }
    }
    /** one box blur of [r] pixels each way, in place (horizontal, then vertical; running sums, so it's quick) */
    private fun boxBlur(b: Bitmap, r: Int) {
        val w = b.width; val h = b.height; val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h); val out = IntArray(w * h)
        fun pass(src: IntArray, dst: IntArray, n: Int, lines: Int, step: Int, lineStep: Int) {
            val d = 2 * r + 1
            for (l in 0 until lines) {
                var sr = 0; var sg = 0; var sb = 0; val base = l * lineStep
                for (k in -r..r) { val p = src[base + k.coerceIn(0, n - 1) * step]; sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF }
                for (i in 0 until n) {
                    dst[base + i * step] = (0xFF shl 24) or ((sr / d) shl 16) or ((sg / d) shl 8) or (sb / d)
                    val pOut = src[base + (i - r).coerceIn(0, n - 1) * step]; val pIn = src[base + (i + r + 1).coerceIn(0, n - 1) * step]
                    sr += ((pIn shr 16) and 0xFF) - ((pOut shr 16) and 0xFF); sg += ((pIn shr 8) and 0xFF) - ((pOut shr 8) and 0xFF); sb += (pIn and 0xFF) - (pOut and 0xFF)
                }
            }
        }
        pass(px, out, w, h, 1, w); pass(out, px, h, w, w, 1)
        b.setPixels(px, 0, w, 0, 0, w, h)
    }
    private fun drawSettings(c: Canvas, p: SetPage) {
        val bg = setBg
        if (bg != null) { rf.set(0f, 0f, W, H); c.drawBitmap(bg, null, rf, bgPaint); fill.color = 0xEB0B0D12.toInt() } else fill.color = 0xF70B0D12.toInt()          // (as dark as before: only blurred)
        c.drawRect(0f, 0f, W, H, fill)
        bold.textSize = 22 * u; bold.textAlign = Paint.Align.LEFT
        c.drawText(p.title, edge, 42 * u, bold)
        if (p.icons) setIcon(c, "Search", searchX(), 34 * u, 18 * u, 0xCCFFFFFF.toInt())          // search: the magnifying glass by the title (Y)
        val xx = W - edge - 14 * u; val xy = 34 * u
        stroke.color = 0xCCFFFFFF.toInt(); stroke.strokeWidth = 2.4f * u
        c.drawLine(xx - 8 * u, xy - 8 * u, xx + 8 * u, xy + 8 * u, stroke); c.drawLine(xx + 8 * u, xy - 8 * u, xx - 8 * u, xy + 8 * u, stroke)
        // categories
        val pitch = spCatPitch(p)          // rows squeeze together when there are more categories than the screen is tall
        for ((i, cat) in p.cats.withIndex()) {
            val y = spTop() + i * pitch
            val rh = pitch - 4 * u
            rf.set(edge - 8 * u, y, edge + spSideW(), y + rh)
            if (p.icons) {          // the main Settings: each section a wide button, its icon on the left and its name beside it
                val rr = 14 * u
                fill.color = if (i == p.cat) 0x33FFFFFF else 0x14FFFFFF; c.drawRoundRect(rf, rr, rr, fill)
                if (i == p.cat && p.col == 0 && padMode && menus.isEmpty()) accentRing(c, rf, rr, 2.5f * u, false)
                val col = Color.WHITE
                val isz = min(22 * u, rh * 0.5f)
                setIcon(c, cat.first, edge + 6 * u + isz / 2, y + rh / 2, isz, col)
                txt.textSize = (if (rh < 40 * u) 14f else 15.5f) * u; txt.color = col
                val tx = edge + 14 * u + isz
                c.drawText(ellipsize(cat.first, txt, spSideW() - (tx - edge) - 4 * u), tx, y + rh / 2 + txt.textSize * 0.35f, txt)
                if (cat.second.any { it.dot?.invoke() == true }) dot(c, edge + spSideW() - 10 * u, y + rh / 2, 4 * u)
            } else {
            if (i == p.cat) { fill.color = 0x2EFFFFFF; c.drawRoundRect(rf, rh / 2, rh / 2, fill) }
            if (i == p.cat && p.col == 0 && padMode && menus.isEmpty()) accentRing(c, rf, rh / 2, 2.5f * u, false)
            txt.textSize = (if (rh < 34 * u) 14 else 15) * u; txt.color = if (i == p.cat) Color.WHITE else 0xA6FFFFFF.toInt()
            c.drawText(cat.first, edge + 8 * u, y + rh / 2 + txt.textSize * 0.35f, txt)
            if (cat.second.any { it.dot?.invoke() == true }) dot(c, edge + 8 * u + txt.measureText(cat.first) + 10 * u, y + rh / 2 - 4 * u, 4 * u)
            }
        }
        txt.color = Color.WHITE
        // tiles
        val items = p.cats[p.cat].second
        val tw = spTileW(); val th = spTileH()
        val view = H - spTop() - 14 * u
        val lay = spLayout(p).first
        if (p.col == 1 && p.follow) {
            val sy = lay.getOrNull(p.sel)?.get(1) ?: 0f
            if (sy < p.topTarget) p.topTarget = sy
            if (sy + th > p.topTarget + view) p.topTarget = sy + th - view
        }
        p.topTarget = p.topTarget.coerceIn(0f, spMaxTop(p))
        if (!dragging) {
            val mx = spMaxTop(p)
            val now = SystemClock.uptimeMillis(); val dt = ((now - p.velAt) / 1000f).coerceIn(0f, 0.034f); p.velAt = now
            if (p.vel != 0f) {          // gliding after a fling: friction slows it smoothly
                p.top += p.vel * dt; p.vel *= exp(-dt * 3.4f)
                if (p.top < 0f || p.top > mx) {          // it reached an end: like Android, the list stretches with the leftover speed, then springs back
                    p.top = p.top.coerceIn(0f, mx); p.strV = p.vel.coerceIn(-5000f * u / 2.6f, 5000f * u / 2.6f); p.vel = 0f
                }
                if (abs(p.vel) < 25f) p.vel = 0f
                p.topTarget = p.top
                postInvalidateOnAnimation()
            } else {
                p.topTarget = p.topTarget.coerceIn(0f, mx)
                p.top += (p.topTarget - p.top) * 0.2f; if (abs(p.top - p.topTarget) > 0.5f) postInvalidateOnAnimation() else p.top = p.topTarget
            }
            if (p.str != 0f || p.strV != 0f) {          // the overshoot springs back: a soft, critically damped spring (glides out, eases home, no wobble)
                val k = 170f; val d = 2f * sqrt(k)
                var left = dt; while (left > 0f) { val h = min(left, 0.008f); p.strV += (-k * p.str - d * p.strV) * h; p.str += p.strV * h; left -= h }
                if (abs(p.str) < 0.5f && abs(p.strV) < 20f) { p.str = 0f; p.strV = 0f } else postInvalidateOnAnimation()
            }
        } else p.velAt = SystemClock.uptimeMillis()
        c.save(); c.clipRect(spX0() - 6 * u, spTop() - 6 * u, W, H)
        val fadeLayer = c.saveLayer(spX0() - 6 * u, spTop() - 6 * u, W, H, null)          // (its own layer, so the edges can fade out below)
        c.save()
        if (p.str != 0f) c.translate(0f, -p.str)          // past an end: the list moves on past the edge, then springs back
        for ((i, it) in items.withIndex()) {
            val x = lay[i][0]; val y = spTop() + lay[i][1] - p.top
            if (y > H || y + th < 0) continue
            if (isHead(it)) {          // a section heading: small grey caps over its tiles
                txt.textSize = 12 * u; txt.color = 0x99FFFFFF.toInt(); txt.letterSpacing = 0.08f
                c.drawText(it.label.substring(1).uppercase(), x + 4 * u, y + 20 * u, txt); txt.letterSpacing = 0f; txt.color = Color.WHITE
                stroke.color = 0x1FFFFFFF; stroke.strokeWidth = 1f * u; c.drawLine(x + 4 * u + txt.run { textSize = 12 * u; measureText(it.label.substring(1).uppercase()) * 1.1f } + 12 * u, y + 16 * u, W - edge, y + 16 * u, stroke)
                continue
            }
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
        // soft edges: tiles fade out under the title as you scroll (and at the bottom while there's more below), instead of a hard cut
        val fx0 = spX0() - 6 * u; val ft = spTop() - 6 * u; val fb = spTop() + view + 14 * u
        val topA = ((p.top + min(p.str, 0f)) / (28 * u)).coerceIn(0f, 1f); val botA = ((spMaxTop(p) - p.top - max(p.str, 0f)) / (28 * u)).coerceIn(0f, 1f)
        if (topA > 0f) { val h = TOP_FADE * u; fadeP.shader = edgeFade(ft, ft + h, topA); c.drawRect(fx0, ft, W, ft + h, fadeP) }
        if (botA > 0f) { val h = 14 * u; fadeP.shader = edgeFade(fb, fb - h, botA); c.drawRect(fx0, fb - h, W, fb, fadeP) }
        c.restoreToCount(fadeLayer)
        c.restore()
    }
    private val TOP_FADE = 22f          // how tall (dp) the soft edge is where things scroll up under a header: the Library grid and Settings share it
    private val fadeP = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    /** erases fully at [edge], easing (smoothstep, so no visible start line) to nothing at [inner] */
    private fun edgeFade(edge: Float, inner: Float, a: Float): Shader {
        val n = 8; val cols = IntArray(n + 1); val pos = FloatArray(n + 1)
        for (k in 0..n) { val t = k / n.toFloat(); val e = 1f - t * t * (3f - 2f * t); cols[k] = Color.argb((255 * a * e).toInt(), 0, 0, 0); pos[k] = t }
        return LinearGradient(0f, edge, 0f, inner, cols, pos, Shader.TileMode.CLAMP)
    }

    private fun spTileAt(p: SetPage, x: Float, y: Float): Int? {
        if (x < spX0() || y < spTop()) return null
        val tw = spTileW(); val th = spTileH(); val lay = spLayout(p).first; val items = p.cats[p.cat].second
        val yy = y - spTop() + p.top + p.str
        return items.indices.firstOrNull { i -> !isHead(items[i]) && x >= lay[i][0] && x <= lay[i][0] + tw && yy >= lay[i][1] && yy <= lay[i][1] + th }
    }

    // ---------- Help guides: pages to read (Profile > Help). Text and button badges, nothing that looks pressable ----------
    private class GRow(val text: String, val keys: List<String> = emptyList(), val touch: Boolean = false)
    private class GSec(val head: String, val rows: List<GRow>)
    private class Guide(val title: String, val secs: List<GSec>)
    private class GuideState(var idx: Int) { var top = 0f; var vel = 0f; var str = 0f; var strV = 0f; var at = 0L }
    private fun gr(t: String, vararg k: String) = GRow(t, k.toList())
    private fun gt(t: String) = GRow(t)
    private fun gtch(t: String) = GRow(t, touch = true)
    private val GUIDES by lazy { listOf(
        Guide("Getting around", listOf(
            GSec("Everywhere", listOf(gr("Move", "D-pad"), gr("Open, choose", "A"), gr("Back", "B"), gr("Home and Library", "L1", "R1"), gr("Settings", "Start"), gr("Back to the start of Home", "Home"))),
            GSec("Home", listOf(gr("A game’s page", "X"), gr("Close a game that’s still running", "Y"))),
            GSec("Library", listOf(gr("Show one console, or all", "Y"), gr("Change the order", "Select"), gr("Jump between consoles (shelf)", "L2", "R2"))),
            GSec("A case pulled off the shelf", listOf(gr("Open the case", "R1"), gr("Look at it in 3D", "X"), gr("Stats (games ArmPlay can read)", "L1"), gr("Change its look", "Y"))),
            GSec("Touch", listOf(gtch("Tap a game to pick it, tap again to play"), gtch("Swipe to scroll"), gtch("Hold a game for its options"))))),
        Guide("Playing games", listOf(
            GSec("The game menu", listOf(gr("Open it", "Select", "Start"), gr("Or the phone’s back gesture", "Back"), gr("Close it", "B"), gr("Delete a save slot", "Y"))),
            GSec("Saving", listOf(gt("Your spot is kept when you leave, and comes back next time"), gt("Save slots are in the game menu"), gt("In-game saves are kept in Game Data, never in ROMs"))),
            GSec("Buttons", listOf(gt("One game: game menu › Controls"), gt("A whole console: Settings › Games › Emulators"))),
            GSec("Another emulator", listOf(gt("A game’s page › Manage › Open with"))),
            GSec("DS and 3DS", listOf(gtch("Tap the small screen to open it, tap outside to put it back"), gt("Game menu › Screens changes the layout"), gt("Plug in a monitor: top screen there, touch screen on the phone"))))),
        Guide("Parties", listOf(
            GSec("Start one", listOf(gt("Settings › Multiplayer › Party"))),
            GSec("Cast", listOf(gt("Your phone plays, friends watch and join with their controllers"), gt("Friends without ArmPlay join from a browser link"))),
            GSec("Link", listOf(gt("Both phones run the game, only buttons travel"), gt("Each phone needs the game, or one marked Free to share"))),
            GSec("If something’s wrong", listOf(gt("Multiplayer › Party log shows what happened"))))),
        Guide("Records and achievements", listOf(
            GSec("Game records", listOf(gt("Finished races are saved by themselves: place, time, laps"), gt("Mario Kart 64, Super Mario Kart, Mario Kart DS, F-Zero X, Wave Race 64"), gr("Stats, on the pulled-out case", "L1"), gt("Turn off or clear: Settings › Games › Game records"))),
            GSec("Achievements", listOf(gt("Profile › RetroAchievements: add your name and Web API key"), gt("A banner shows over the game when you unlock one"))))),
        Guide("Discord and your PC", listOf(
            GSec("Discord", listOf(gt("Shows what you’re playing: Multiplayer › Discord"), gt("Racing games also show the course, lap and place"))),
            GSec("Your PC", listOf(gt("Devices › My PC: play your PC games through WinPlay")))))
    ) }
    private var guide: GuideState? = null
    private fun openGuide(i: Int) { guide = GuideState(i); rumble(Fx.CLICK); kick() }
    private fun guideSwitch(d: Int) { val g = guide ?: return; val n = (g.idx + d + GUIDES.size) % GUIDES.size; guide = GuideState(n); rumble(Fx.TICK); kick() }
    private val gBack = RectF()
    private fun gTop() = edge + 62 * u
    private fun gBottom() = H - (if (padMode) 40 else 16) * u
    private fun gRowH() = 30 * u
    private fun gHeadH() = 30 * u
    /** the two columns: which sections go in each (balanced by height), and the content's height */
    private fun gLayout(g: Guide): Pair<List<List<GSec>>, Float> {
        fun h(sc: GSec) = gHeadH() + sc.rows.size * gRowH() + 6 * u
        val total = g.secs.sumOf { h(it).toDouble() }.toFloat()
        val a = ArrayList<GSec>(); val b = ArrayList<GSec>(); var ha = 0f
        for (sc in g.secs) { if (b.isEmpty() && (a.isEmpty() || ha + h(sc) / 2 <= total / 2)) { a.add(sc); ha += h(sc) } else b.add(sc) }
        return listOf(a, b) to max(ha, b.sumOf { h(it).toDouble() }.toFloat())
    }
    private fun gMax(gs: GuideState): Float { val view = gBottom() - gTop(); return max(0f, gLayout(GUIDES[gs.idx]).second - view) }
    private fun badge(c: Canvas, k: String, right: Float, cy: Float): Float {
        txt.textSize = 11.5f * u; val wide = k.length > 2
        val w = max(22 * u, txt.measureText(k) + 14 * u); val h = 22 * u
        rf.set(right - w, cy - h / 2, right, cy + h / 2)
        if (wide) { stroke.color = 0xB3FFFFFF.toInt(); stroke.strokeWidth = 1.5f * u; c.drawRoundRect(rf, h / 2, h / 2, stroke); txt.color = Color.WHITE }
        else { fill.color = Color.WHITE; c.drawRoundRect(rf, h / 2, h / 2, fill); txt.color = 0xFF101218.toInt() }
        txt.textAlign = Paint.Align.CENTER; c.drawText(k, rf.centerX(), cy + 4 * u, txt); txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
        return w
    }
    private fun drawGuide(c: Canvas, gs: GuideState) {
        val g = GUIDES[gs.idx]
        // scrolling: the same glide and soft spring as Settings
        val now = SystemClock.uptimeMillis(); val dt = if (gs.at == 0L) 0f else ((now - gs.at) / 1000f).coerceIn(0f, 0.034f); gs.at = now
        val mx = gMax(gs)
        if (!dragging) {
            if (gs.vel != 0f) { gs.top += gs.vel * dt; gs.vel *= exp(-dt * 3.4f)
                if (gs.top < 0f || gs.top > mx) { gs.top = gs.top.coerceIn(0f, mx); gs.strV = gs.vel.coerceIn(-5000f * u / 2.6f, 5000f * u / 2.6f); gs.vel = 0f }
                if (abs(gs.vel) < 25f) gs.vel = 0f; postInvalidateOnAnimation() }
            gs.top = gs.top.coerceIn(0f, mx)
            if (gs.str != 0f || gs.strV != 0f) { val k = 170f; val d = 2f * sqrt(k); var left = dt
                while (left > 0f) { val h = min(left, 0.008f); gs.strV += (-k * gs.str - d * gs.strV) * h; gs.str += gs.strV * h; left -= h }
                if (abs(gs.str) < 0.5f && abs(gs.strV) < 20f) { gs.str = 0f; gs.strV = 0f } else postInvalidateOnAnimation() }
        }
        c.drawColor(0xF50B0D12.toInt())
        // header: back, title, which guide
        val hy = edge + 26 * u
        stroke.color = Color.WHITE; stroke.strokeWidth = 2.4f * u; stroke.strokeCap = Paint.Cap.ROUND
        val ax = edge + 10 * u; c.drawLine(ax, hy, ax + 14 * u, hy, stroke); c.drawLine(ax, hy, ax + 7 * u, hy - 7 * u, stroke); c.drawLine(ax, hy, ax + 7 * u, hy + 7 * u, stroke)
        gBack.set(edge - 8 * u, hy - 22 * u, edge + 34 * u, hy + 22 * u)
        bold.textSize = 22 * u; c.drawText(g.title, edge + 40 * u, hy + 8 * u, bold)
        txt.textSize = 12.5f * u; txt.color = 0x80FFFFFF.toInt(); txt.textAlign = Paint.Align.RIGHT
        c.drawText("${gs.idx + 1} of ${GUIDES.size}", W - edge, hy + 5 * u, txt); txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
        // the two columns
        val (cols, _) = gLayout(g)
        val gap = 34 * u; val cw = (W - 2 * edge - gap) / 2
        val top = gTop(); val bot = gBottom()
        c.save(); c.clipRect(0f, top - 6 * u, W, bot)
        val lay = c.saveLayer(0f, top - 6 * u, W, bot, null)
        c.translate(0f, -gs.str)
        for ((ci, col) in cols.withIndex()) {
            val x0 = edge + ci * (cw + gap); var y = top - gs.top
            for (sc in col) {
                // heading: small grey capitals and a hairline
                txt.textSize = 11.5f * u; txt.color = 0x8CFFFFFF.toInt(); txt.letterSpacing = 0.08f
                val hd = sc.head.uppercase(); c.drawText(hd, x0, y + 18 * u, txt)
                val hw = txt.measureText(hd); txt.letterSpacing = 0f
                fill.color = 0x1FFFFFFF; c.drawRect(x0 + hw + 10 * u, y + 13.5f * u, x0 + cw, y + 13.5f * u + 1f * u, fill)
                y += gHeadH()
                for (row in sc.rows) {
                    val cy = y + gRowH() / 2
                    var right = x0 + cw
                    for (k in row.keys.reversed()) { right -= badge(c, k, right, cy) + 5 * u }
                    var tx = x0
                    if (row.touch) { fill.color = 0x99FFFFFF.toInt(); c.drawCircle(x0 + 4 * u, cy, 3 * u, fill); tx += 14 * u }
                    txt.textSize = 14 * u; txt.color = if (row.keys.isEmpty() && !row.touch) 0xD9FFFFFF.toInt() else 0xF0FFFFFF.toInt()
                    c.drawText(ellipsize(row.text, txt, right - tx - 8 * u), tx, cy + 5 * u, txt); txt.color = Color.WHITE
                    y += gRowH()
                }
                y += 6 * u
            }
        }
        // soft edges where the text scrolls under the header, and at the bottom while there's more
        val topA = ((gs.top + min(gs.str, 0f)) / (28 * u)).coerceIn(0f, 1f); val botA = ((mx - gs.top - max(gs.str, 0f)) / (28 * u)).coerceIn(0f, 1f)
        c.translate(0f, gs.str)
        if (topA > 0f) { val h = TOP_FADE * u; fadeP.shader = edgeFade(top - 6 * u, top - 6 * u + h, topA); c.drawRect(0f, top - 6 * u, W, top - 6 * u + h, fadeP) }
        if (botA > 0f) { val h = 14 * u; fadeP.shader = edgeFade(bot, bot - h, botA); c.drawRect(0f, bot - h, W, bot, fadeP) }
        c.restoreToCount(lay); c.restore()
        // controller hints
        if (padMode) {
            txt.textSize = 12 * u; txt.color = 0x99FFFFFF.toInt(); var x = W - edge; val cy = H - 20 * u
            txt.textAlign = Paint.Align.RIGHT; c.drawText("back", x, cy + 4 * u, txt); x -= txt.measureText("back") + 6 * u; x -= badge(c, "B", x, cy) + 18 * u
            txt.textSize = 12 * u; txt.color = 0x99FFFFFF.toInt(); txt.textAlign = Paint.Align.RIGHT; c.drawText("other guides", x, cy + 4 * u, txt); x -= txt.measureText("other guides") + 6 * u
            x -= badge(c, "R1", x, cy) + 4 * u; badge(c, "L1", x, cy); txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE
        }
    }
    private fun guideKey(gs: GuideState, k: Int): Boolean {
        when (k) {
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> { guide = null; rumble(Fx.TICK) }
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_DPAD_LEFT -> guideSwitch(-1)
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_DPAD_RIGHT -> guideSwitch(1)
            KeyEvent.KEYCODE_DPAD_DOWN -> { gs.vel = 900f * u / 2.6f; gs.at = SystemClock.uptimeMillis() }
            KeyEvent.KEYCODE_DPAD_UP -> { gs.vel = -900f * u / 2.6f; gs.at = SystemClock.uptimeMillis() }
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> guide = null
            KeyEvent.KEYCODE_BUTTON_MODE -> { guide = null; homePressed() }
        }
        kick(); return true
    }
    private var gDownX = 0f; private var gDownY = 0f; private var gLastY = 0f; private var gAxis = 0; private var gVt: VelocityTracker? = null
    private fun guideTouch(gs: GuideState, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { if (padMode) { padMode = false; onSizeChangedLite() }
                gDownX = e.x; gDownY = e.y; gLastY = e.y; gAxis = 0; gs.vel = 0f; gs.strV = 0f; gVt?.recycle(); gVt = VelocityTracker.obtain(); gVt?.addMovement(e) }
            MotionEvent.ACTION_MOVE -> {
                gVt?.addMovement(e)
                if (gAxis == 0 && (abs(e.x - gDownX) > 10 * u || abs(e.y - gDownY) > 10 * u)) { gAxis = if (abs(e.x - gDownX) > abs(e.y - gDownY)) 1 else 2; dragging = gAxis == 2 }
                if (gAxis == 2) {
                    val mx = gMax(gs); var move = -(e.y - gLastY)
                    if (gs.str != 0f && sign(move) != sign(gs.str)) { val nv = gs.str + move; if (sign(nv) == sign(gs.str)) { gs.str = nv; move = 0f } else { move = nv; gs.str = 0f } }
                    val nt = gs.top + move
                    if (nt < 0f || nt > mx) { val extra = if (nt < 0f) nt else nt - mx; gs.top = nt.coerceIn(0f, mx); gs.str += extra * 0.5f / (1f + abs(gs.str) / (90 * u)) } else gs.top = nt
                    kick()
                }
                gLastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gVt?.addMovement(e); gVt?.computeCurrentVelocity(1000); val vy = gVt?.yVelocity ?: 0f; gVt?.recycle(); gVt = null
                dragging = false
                if (e.actionMasked == MotionEvent.ACTION_UP) when (gAxis) {
                    0 -> if (gBack.contains(e.x, e.y)) { guide = null; buzz() }
                    1 -> if (abs(e.x - gDownX) > 80 * u) guideSwitch(if (e.x < gDownX) 1 else -1)          // (a sideways swipe: the next or last guide)
                    2 -> { gs.vel = -vy; gs.at = SystemClock.uptimeMillis() }
                }
                kick()
            }
        }
        return true
    }

    private fun searchX(): Float { bold.textSize = 22 * u; return edge + max(bold.measureText("Settings") + 26 * u, spSideW() - 12 * u) }
    /** a person, solid: a round head over rounded shoulders, [r] its half-height */
    private fun person(c: Canvas, cx: Float, cy: Float, r: Float) {
        c.drawCircle(cx, cy - r * 0.42f, r * 0.4f, fill)
        path.reset(); rf.set(cx - r * 0.78f, cy + r * 0.08f, cx + r * 0.78f, cy + r * 1.5f)
        path.moveTo(cx - r * 0.78f, cy + r * 0.95f); path.arcTo(rf, 180f, 180f, false); path.lineTo(cx + r * 0.78f, cy + r * 0.95f); path.close()
        c.drawPath(path, fill)
    }
    /** the main Settings' section icons, solid white shapes (no picture files): a palette, a cartridge, a controller, two people, a screen and phone, a person */
    private fun setIcon(c: Canvas, name: String, cx: Float, cy: Float, s: Float, col: Int) {
        val h = s / 2
        stroke.color = col; stroke.strokeWidth = max(1.6f * u, s * 0.09f); stroke.strokeCap = Paint.Cap.ROUND; stroke.strokeJoin = Paint.Join.ROUND
        fill.color = col
        when (name) {
            "Appearance" -> {          // a painter's palette: a solid disc, its paint wells cut out
                path.reset(); path.fillType = Path.FillType.EVEN_ODD
                path.addCircle(cx, cy, h * 0.95f, Path.Direction.CW)
                path.addCircle(cx - h * 0.4f, cy - h * 0.28f, h * 0.17f, Path.Direction.CW); path.addCircle(cx + h * 0.08f, cy - h * 0.5f, h * 0.17f, Path.Direction.CW)
                path.addCircle(cx + h * 0.5f, cy - h * 0.08f, h * 0.17f, Path.Direction.CW); path.addCircle(cx + h * 0.1f, cy + h * 0.45f, h * 0.22f, Path.Direction.CW)
                c.drawPath(path, fill); path.fillType = Path.FillType.WINDING
            }
            "Games" -> {          // a cartridge: solid, with its label window and contacts cut out
                path.reset(); path.fillType = Path.FillType.EVEN_ODD
                rf.set(cx - h * 0.75f, cy - h * 0.95f, cx + h * 0.75f, cy + h * 0.95f); path.addRoundRect(rf, h * 0.16f, h * 0.16f, Path.Direction.CW)
                rf.set(cx - h * 0.48f, cy - h * 0.62f, cx + h * 0.48f, cy + h * 0.2f); path.addRoundRect(rf, h * 0.06f, h * 0.06f, Path.Direction.CW)
                for (k in -2..2) { rf.set(cx + k * h * 0.24f - h * 0.06f, cy + h * 0.5f, cx + k * h * 0.24f + h * 0.06f, cy + h * 0.8f); path.addRect(rf, Path.Direction.CW) }
                c.drawPath(path, fill); path.fillType = Path.FillType.WINDING
            }
            "Play" -> {          // a controller: solid, with its D-pad and buttons cut out
                path.reset(); path.fillType = Path.FillType.EVEN_ODD
                rf.set(cx - h, cy - h * 0.55f, cx + h, cy + h * 0.6f); path.addRoundRect(rf, h * 0.55f, h * 0.55f, Path.Direction.CW)
                rf.set(cx - h * 0.66f, cy - h * 0.07f, cx - h * 0.22f, cy + h * 0.07f); path.addRect(rf, Path.Direction.CW)
                rf.set(cx - h * 0.51f, cy - h * 0.22f, cx - h * 0.37f, cy - h * 0.07f); path.addRect(rf, Path.Direction.CW)
                rf.set(cx - h * 0.51f, cy + h * 0.07f, cx - h * 0.37f, cy + h * 0.22f); path.addRect(rf, Path.Direction.CW)
                path.addCircle(cx + h * 0.36f, cy - h * 0.12f, h * 0.11f, Path.Direction.CW); path.addCircle(cx + h * 0.6f, cy + h * 0.12f, h * 0.11f, Path.Direction.CW)
                c.drawPath(path, fill); path.fillType = Path.FillType.WINDING
            }
            "Multiplayer" -> {          // two people, solid: one in front, one behind
                person(c, cx + h * 0.38f, cy - h * 0.12f, h * 0.68f)
                person(c, cx - h * 0.3f, cy + h * 0.02f, h * 0.82f)
            }
            "Devices" -> {          // a screen, and a phone in front of it, solid
                path.reset(); path.fillType = Path.FillType.EVEN_ODD
                rf.set(cx - h, cy - h * 0.75f, cx + h * 0.45f, cy + h * 0.3f); path.addRoundRect(rf, h * 0.1f, h * 0.1f, Path.Direction.CW)
                rf.set(cx - h * 0.84f, cy - h * 0.6f, cx + h * 0.29f, cy + h * 0.15f); path.addRect(rf, Path.Direction.CW)
                c.drawPath(path, fill); path.fillType = Path.FillType.WINDING
                rf.set(cx - h * 0.45f, cy + h * 0.3f, cx - h * 0.1f, cy + h * 0.6f); c.drawRect(rf, fill)
                rf.set(cx - h * 0.7f, cy + h * 0.6f, cx + h * 0.15f, cy + h * 0.75f); c.drawRoundRect(rf, h * 0.07f, h * 0.07f, fill)
                rf.set(cx + h * 0.42f, cy - h * 0.38f, cx + h * 1.02f, cy + h * 0.88f)
                val keep = fill.color; fill.color = 0xFF16181F.toInt(); rf.inset(-h * 0.1f, -h * 0.1f); c.drawRoundRect(rf, h * 0.2f, h * 0.2f, fill); rf.inset(h * 0.1f, h * 0.1f)
                fill.color = keep; c.drawRoundRect(rf, h * 0.14f, h * 0.14f, fill)
            }
            "Profile" -> person(c, cx, cy + h * 0.02f, h)          // a person, solid
            "Search" -> {          // a magnifying glass
                c.drawCircle(cx - h * 0.18f, cy - h * 0.18f, h * 0.55f, stroke)
                c.drawLine(cx + h * 0.22f, cy + h * 0.22f, cx + h * 0.8f, cy + h * 0.8f, stroke)
            }
        }
        stroke.strokeCap = Paint.Cap.BUTT; stroke.strokeJoin = Paint.Join.MITER
    }
    private fun spCatPitch(p: SetPage) = if (p.icons) min(64 * u, (H - spTop() - 10 * u) / max(1, p.cats.size)) else min(40 * u, (H - spTop() - 10 * u) / max(1, p.cats.size))

    private fun spMove(p: SetPage, dx: Int, dy: Int) {
        val items = p.cats[p.cat].second; val n = items.size
        if (p.col == 0) {
            if (dy != 0) { p.cat = (p.cat + dy).coerceIn(0, p.cats.size - 1); p.sel = firstTile(p); p.top = 0f; p.topTarget = 0f }
            else if (dx > 0 && n > 0) { p.col = 1; p.sel = firstTile(p) }
        } else {
            p.follow = true
            val lay = spLayout(p).first; val cur = lay.getOrNull(p.sel) ?: return
            val tiles = items.indices.filter { !isHead(items[it]) }
            if (dx != 0) {
                // along the row: the next tile on the same line, or (going left from the first) back to the categories
                val row = tiles.filter { lay[it][1] == cur[1] }.sortedBy { lay[it][0] }
                val k = row.indexOf(p.sel) + dx
                if (k < 0) p.col = 0 else if (k < row.size) p.sel = row[k]
            } else if (dy != 0) {
                // up / down: the nearest line above or below (past any heading), the tile closest across
                val lines = tiles.map { lay[it][1] }.distinct().sorted()
                val li = lines.indexOf(cur[1]) + dy
                if (li in lines.indices) p.sel = tiles.filter { lay[it][1] == lines[li] }.minByOrNull { abs(lay[it][0] - cur[0]) } ?: p.sel
            }
        }
    }
    private fun spActivate(p: SetPage) {
        if (p.col == 0) { if (p.cats[p.cat].second.isNotEmpty()) { p.col = 1; p.sel = firstTile(p) }; kick(); return }
        val it = p.cats[p.cat].second.getOrNull(p.sel) ?: return
        if (isHead(it)) return
        if (it.pick == null && it.right == null) return
        rumble(Fx.CLICK); activate(it); kick()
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
    fun showPicker(g: Game, kind: Int, opts: List<Art.Opt>, rank: Int = 0) {
        menus.clear()
        val p = Picker(g, kind, opts.toMutableList()); picker = p
        for (o in opts) p.rank[o] = rank
        loadThumbs(p, opts)
        rumble(Fx.CLICK); kick()
    }
    /** more pictures for the open picker (a slower place answered): they go where that place's pictures belong, the one you're on stays put */
    fun addPickerOptions(g: Game, kind: Int, rank: Int, opts: List<Art.Opt>) {
        val p = picker ?: return
        if (p.g !== g || p.kind != kind) return
        val fresh = opts.filter { o -> p.opts.none { it.full == o.full } }; if (fresh.isEmpty()) return
        var at = p.opts.indexOfLast { (p.rank[it] ?: 0) <= rank } + 1
        for (o in fresh) { p.opts.add(at, o); p.rank[o] = rank; if (p.sel >= at && p.opts.size > 1) p.sel++; at++ }
        loadThumbs(p, fresh); kick()
    }
    fun pickerOpen(g: Game, kind: Int) = picker?.let { it.g === g && it.kind == kind } == true
    private fun loadThumbs(p: Picker, opts: List<Art.Opt>) {
        val th = (pickerCellH(p) * 1.1f).toInt()
        opts.forEachIndexed { i, o ->
            thumbPool.execute {
                if (picker !== p) return@execute
                val bm = try { Art.thumb(o.thumb, th) } catch (_: Exception) { null }
                // a picture that can't be fetched (gone from the site, or a name that doesn't match its file) is taken out of the list, not left as an empty box
                ui.post {
                    if (picker !== p) return@post
                    if (bm != null) p.thumbs[o] = bm
                    else if (o.full != "generated:") { val at = p.opts.indexOf(o); if (at >= 0) { p.opts.removeAt(at); if (p.sel > at) p.sel--; p.sel = p.sel.coerceIn(0, max(0, p.opts.size - 1)) } }
                    kick()
                }
            }
        }
    }
    private fun closePicker() { picker = null; kick() }
    private fun pickerChoose() {
        val p = picker ?: return
        val o = p.opts.getOrNull(p.sel) ?: return
        if (p.kind == 2) {
            closePicker(); toast("Changing spine\u2026")
            thumbPool.execute { val ok = try { Art.setSpineFrom(p.g, o.full) } catch (_: Exception) { false }; ui.post { toast(if (ok) "Spine changed" else "Couldn\u2019t use that one") } }
            return
        }
        closePicker(); toast(if (p.kind == 0) "Changing cover\u2026" else "Changing background\u2026")
        thumbPool.execute {
            val ok = try { Art.setMine(p.g, p.kind, o.full) } catch (_: Exception) { false }
            ui.post { toast(if (ok) (if (p.kind == 0) "Cover changed" else "Background changed") else "Couldn\u2019t download that one") }
        }
    }
    /** picker: open the highlighted picture in the move / zoom editor instead of using it as is */
    private fun pickerAdjust() {
        val p = picker ?: return
        if (p.kind == 2) { pickerChoose(); return }          // a spine is used as it is
        val o = p.opts.getOrNull(p.sel) ?: return
        closePicker(); act.adjustUrl(p.g, p.kind, o.full)
    }
    private fun pickerCellH(p: Picker) = if (p.kind == 0) (if (sq) 130 * u else 160 * u) else if (p.kind == 2) 110 * u else 70 * u
    private fun pickerCellW(p: Picker) = if (p.kind == 0) (if (sq) 130 * u else 130 * u) else if (p.kind == 2) 180 * u else 216 * u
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
        c.drawText(ellipsize((if (p.kind == 0) "Choose cover \u2022 " else if (p.kind == 2) "Choose spine \u2022 " else "Choose background \u2022 ") + p.g.name, bold, W - 2 * edge - 60 * u), edge, 40 * u, bold)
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
            if (!dragging && scStep(p, pickerMaxTop(p), 0.3f)) postInvalidateOnAnimation()
        }
        c.save(); c.clipRect(0f, pickerTop() - 8 * u, W, H - hintH)
        for (i in p.opts.indices) {
            val x = gx + (i % cols) * (cw + 12 * u); val y = pickerTop() + (i / cols) * (ch + 12 * u) - p.top
            if (y > H || y + ch < 0) continue
            rf.set(x, y, x + cw, y + ch)
            val bm = p.thumbs[p.opts[i]]
            fill.color = 0x22FFFFFF; c.drawRoundRect(rf, 10 * u, 10 * u, fill)
            if (bm != null) {
                // the whole picture at its own shape (a tall cover tall, a wide one wide), centred in the cell: never cropped to a square
                val s = min((cw - 6 * u) / bm.width, (ch - 6 * u) / bm.height)
                val bw = bm.width * s; val bh = bm.height * s
                val r2 = RectF(x + (cw - bw) / 2, y + (ch - bh) / 2, x + (cw + bw) / 2, y + (ch + bh) / 2)
                crop.setScale(s, s); crop.postTranslate(r2.left, r2.top)
                val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); sh.setLocalMatrix(crop)
                art.shader = sh; c.drawRoundRect(r2, 5 * u, 5 * u, art); art.shader = null
                rf.set(x, y, x + cw, y + ch)
            }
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
    private fun cropAspect(k: Crop) = if (k.kind == 0) (if (sq) 1f else 2f / 3f) else W / heroAreaH()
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
        if (!dragging && scStep(v, achMaxTop(v))) postInvalidateOnAnimation()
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
        val present = all.map { shelfSys(it) }.toSet()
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
        // ArmPlay's own emulators: each system's controls (games with a preset, like every Mario Kart, keep theirs unless you change them)
        val ctl = (Systems.LIST).filter { Emus.builtinFor(it.id) != null }.sortedByDescending { it.id in present }.map { s ->
            Item("${s.name} controls", { if (Controls.systemCustom(context, s.id)) "Yours" else "Standard" },
                sub = "ArmPlay\u2019s own ${s.name} emulator: what each button does", pick = { openControls(s.id, null, "") })
        }
        // and each one's own settings, organised (Picture, Speed, Controls, Sound, Changed, Expert), for every game of that system
        val opt = (Systems.LIST).filter { Emus.builtinFor(it.id) != null && builtinCore(it.id) != null }.sortedByDescending { it.id in present }.map { s ->
            Item("${s.name} settings", sub = "ArmPlay\u2019s own ${s.name} emulator: picture, speed and more, for every ${s.name} game", pick = { openEmuSettings(s.id) })
        }
        push(Menu("Emulators", items + ctl + opt))
    }

    // ---------- an emulator's settings, for every game of its system (in a game: Advanced settings, with "Just this game" too) ----------
    private var prevSet: SetPage? = null
    private fun builtinCore(sys: String): Cores.Core? = when (sys) {
        "nes" -> Cores.FCEUMM; "snes" -> Cores.SNES9X; "gb", "gbc" -> Cores.GAMBATTE; "gba" -> Cores.MGBA; "n64" -> Cores.MUPEN; "ds" -> Cores.MELONDSDS
        "psx" -> Cores.PCSX; "psp" -> Cores.PPSSPP; "genesis", "sms", "gg", "segacd" -> Cores.GENESIS; "atari2600" -> Cores.STELLA; "atari7800" -> Cores.PROSYSTEM
        "lynx" -> Cores.HANDY; "pce" -> Cores.PCE; "ngp" -> Cores.NGP; "wswan" -> Cores.WSWAN; "arcade" -> Cores.FBNEO; "3ds" -> Cores.CITRA; else -> null
    }
    private fun openEmuSettings(sys: String) {
        val core = builtinCore(sys) ?: return
        val dir = context.filesDir
        val name = Systems.byId(sys)?.name ?: sys
        val opts = EmuOpts.sorted(core.name, EmuOpts.catalog(dir, core.name))
        if (opts.isEmpty()) { toast("Play any $name game once and its emulator\u2019s settings show up here"); return }
        val sysF = EmuOpts.systemFile(dir, core.name)
        val armDefaults = core.vars.toMap()
        fun base(o: EmuOpts.Opt) = armDefaults[o.key] ?: o.choices.first()
        fun cur(o: EmuOpts.Opt) = EmuOpts.read(sysF)[o.key] ?: base(o)
        fun changed(o: EmuOpts.Opt) = EmuOpts.read(sysF)[o.key]?.let { it != base(o) } == true
        fun item(o: EmuOpts.Opt): Item {
            fun step(d: Int) {
                val c = o.choices; val nv = c[((c.indexOf(cur(o)).coerceAtLeast(0) + d) % c.size + c.size) % c.size]
                EmuOpts.write(sysF, o.key, if (nv == base(o)) null else nv); rumble(Fx.TICK); kick()
            }
            val sub = listOfNotNull(EmuOpts.desc(core.name, o), if (EmuOpts.restart(core.name, o)) "\u21BB if a game is open: from the next time it starts" else null).joinToString(" \u00B7 ").ifEmpty { null }
            return Item(EmuOpts.name(core.name, o), { EmuOpts.show(core.name, o, cur(o)) }, sub = sub, left = { step(-1) }, right = { step(1) }, pick = { step(1) }, dot = { changed(o) })
        }
        val cats = ArrayList<Pair<String, List<Item>>>()
        for (c in EmuOpts.CATS) {
            val l = opts.filter { EmuOpts.section(core.name, it) == c }.map { item(it) }.toMutableList()
            if (c == "Controls") l.add(0, Item("Buttons", { if (Controls.systemCustom(context, sys)) "Yours" else "Standard" }, sub = "What each button does in every $name game", pick = { openControls(sys, null, "") }))
            if (l.isNotEmpty()) cats.add(c to l)
        }
        if (cats.none { it.first == "Controls" }) cats.add("Controls" to listOf(Item("Buttons", { if (Controls.systemCustom(context, sys)) "Yours" else "Standard" }, sub = "What each button does in every $name game", pick = { openControls(sys, null, "") })))
        val ch = opts.filter { changed(it) }.map { item(it) }
        cats.add("Changed \u00B7 ${ch.size}" to ch.ifEmpty { listOf(Item("Nothing changed yet", sub = "Settings you change show up here, to find them again")) })
        val ex = opts.filter { EmuOpts.section(core.name, it) == EmuOpts.EXPERT }.map { item(it) }
        if (ex.isNotEmpty()) cats.add("Expert \u00B7 ${ex.size}" to ex)
        menus.clear(); if (prevSet == null) prevSet = setPage; setPage = SetPage(cats, "$name settings"); rumble(Fx.CLICK); kick()
    }

    // ---------- controls (ArmPlay's own emulators) ----------
    private var capture: ((Int) -> Unit)? = null; private var captureAt = 0L
    private fun sysTitle(sys: String) = Systems.LIST.firstOrNull { it.id == sys }?.name ?: sys.uppercase()
    private fun ctlName(g: Game) = when (Controls.mode(context, g.system, Challenges.keyOf(g), g.name)) {
        0 -> Controls.preset(g.system, g.name)?.name ?: "Preset"
        2 -> "Your own"
        else -> if (Controls.systemCustom(context, g.system)) "Your ${sysTitle(g.system)} controls" else "Standard"
    }
    /** a game's controls (key: its Challenges key) or a whole system's (key null): each of the game's buttons, and which of yours does it.
     *  Choose one, then press the button you want for it (the button that had it swaps over) */
    private fun openControls(sys: String, key: String?, name: String) {
        val pre = if (key != null) Controls.preset(sys, name) else null
        fun lay() = if (key != null) Controls.layout(context, sys, key, name) else Controls.systemLayout(context, sys)
        val items = ArrayList<Item>()
        if (key != null) {
            fun cyc() { if (Controls.mode(context, sys, key, name) == 0 || pre == null) Controls.useSystem(context, key) else Controls.usePreset(context, key); kick() }
            items.add(Item("Layout", { when (Controls.mode(context, sys, key, name)) { 0 -> pre?.name; 2 -> "Your own"; else -> "${sysTitle(sys)} controls" } },
                sub = if (pre != null) "${pre.name}, the ${sysTitle(sys)} controls, or your own (change any button below)" else "The ${sysTitle(sys)} controls, or your own (change any button below)",
                left = { cyc() }, right = { cyc() }, pick = { cyc() }))
        }
        for (t in Controls.targets(sys)) {
            val lb = if (key != null) Controls.label(sys, name, t) else t.label
            items.add(Item(lb, { Controls.whoDoes(lay(), t.key) }, sub = "Choose it, then press the button you want on your controller", pick = {
                capture = { p -> Controls.assign(context, sys, key, name, p, t.key); rumble(Fx.CLICK); toast("${Controls.physName(p)} is now $lb") }
                captureAt = SystemClock.uptimeMillis(); toast("Press the button you want for $lb")
                ui.postDelayed({ if (capture != null && SystemClock.uptimeMillis() - captureAt >= 6000) { capture = null; toast("No button pressed: nothing changed") } }, 6100)
            }))
        }
        items.add(Item("Reset", sub = if (key != null) (if (pre != null) "Back to ${pre.name}" else "Back to the ${sysTitle(sys)} controls") else "Back to the standard ${sysTitle(sys)} controls", pick = {
            confirm("Your button changes ${if (key != null) "for $name" else "for every ${sysTitle(sys)} game"} are undone", "Keeps your controls", "reset the controls") {
                if (key != null) Controls.usePreset(context, key) else Controls.resetSystem(context, sys); toast("Controls reset")
            } }))
        push(Menu(if (key != null) "Controls \u2022 $name" else "Controls \u2022 ${sysTitle(sys)}", items))
    }

    private fun openOptions(g: Game) {
        if (visiting != null && g.id.startsWith("world:")) { viewOnly(); return }
        val play = ArrayList<Item>()
        val playingNow = g.id == Prefs.playing
        play.add(Item(if (playingNow) "Resume" else "Play", sub = detail(g), pick = { gamePage = null; playOrAsk(g) }))
        if (racer(g)) play.add(Item("Stats", sub = "Every race you\u2019ve finished, best times and graphs", pick = { openRaceBoard(g) }))
        else if (hasStats(g)) play.add(Item("Stats", sub = "Time played, where you play, deaths and progress", pick = { openStats(g) }))
        play.add(Item("Challenges", { Challenges.forGame(g).count { it.open }.takeIf { it > 0 }?.toString() }, sub = "Set a score, time or achievement count for a friend to beat", pick = { openChallenges(g) }))
        if (playingNow) play.add(Item("Close game", sub = "It\u2019s open behind ArmPlay", pick = { gamePage = null; act.closeGame(g) }))
        if (Retro.supports(g)) {
            if (Retro.ready()) play.add(Item("Achievements", {
                    val pr = Retro.progress(g)
                    when { pr != null -> "${pr.got} of ${pr.total} unlocked"; Retro.noMatch(g) -> "Not on RetroAchievements"; else -> "Loading\u2026" }
                }, pick = {
                    if (Retro.noMatch(g)) toast("RetroAchievements doesn\u2019t have this game (or this version of it)") else openAch(g)
                }))
            else play.add(Item("Achievements", { "Set up" }, sub = "Sign in to RetroAchievements", pick = {
                gamePage = null; menus.clear(); openSettings(); setPage?.let { sp -> sp.cat = sp.cats.indexOfFirst { it.first == "Profile" }.coerceAtLeast(0); sp.col = 1; sp.sel = firstTile(sp) }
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
        pics.add(Item("Spine from your photos", sub = "A spine picture you saved (from The Spine Archive, say). Or put it in ArmPlay/custom_spines named after the game", pick = { act.pickImage(g, 2) }))
        if (Art.hasMySpine(g)) pics.add(Item("Remove your spine", sub = "Back to the one found for it", pick = { confirm("Your spine picture for ${g.name} is deleted", "Keeps the spine you picked or added", "remove your spine") { Art.clearMySpine(g); toast("Spine removed") } }))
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
        // Free to share: only for games whose makers let them be passed around (homebrew, public domain, free releases). Those can be sent
        // to a friend's phone to Link up; nothing else ever is (sending other games to people who don't own them isn't allowed)
        if (g.path != null && Emus.builtinFor(g.system) != null) manage.add(Item("Free to share", { if (RomId.shareable(context, g.path)) "Yes" else "No" },
            sub = "Only for games that are free to pass around, like homebrew or public-domain games. ArmPlay can then send it to friends at a party so you can Link up. Never turn this on for games you bought or downloaded copies of",
            left = { toggleShare(g) }, right = { toggleShare(g) }, pick = { toggleShare(g) }))
        if (g.path != null && Emus.builtinFor(g.system) != null) manage.add(Item("Controls", { ctlName(g) }, sub = "What each button does in ArmPlay\u2019s own emulator",
            pick = { openControls(g.system, Challenges.keyOf(g), g.name) }))
        manage.add(Item("Hide from ArmPlay", { if (g.hidden) "Hidden" else "Shown" }, left = { hide(g) }, right = { hide(g) }, pick = { hide(g) }))
        if (g.minutes > 0 || g.lastPlayed > 0) manage.add(Item("Reset play time", sub = "Play time and last played", pick = { confirm("${g.name}'s play time (${g.minutes / 60} h ${g.minutes % 60} min) and when you last played it are deleted", "Keeps the play time", "reset play time") { g.minutes = 0; g.lastPlayed = 0; Prefs.saveStats(g); rebuild() } }))
        manage.add(Item("Remove from ArmPlay", sub = "Your files and apps aren\u2019t touched", pick = { confirm("${g.name} is hidden from ArmPlay (you can put it back in Settings > Removed games). Your files and apps aren't touched", "Keeps ${g.name}", "remove it") { removeGame(g) } }))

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

    // ---------- the race board ----------
    /** a game with a race board: one ArmPlay has seen a race finish in, or a Mario Kart (its races are read as you play) */
    private fun racer(g: Game) = g.system != "android" && (Challenges.keyOf(g) in Races.keys(context) || PalPass.norm(g.name).contains("mariokart"))
    /** every race of this game ArmPlay saw finish, laid out like the game's page for a sideways phone: the cover and the totals on
     *  the left; best time per course, time challenges and the latest races as tiles on the right */
    private fun openRaceBoard(g: Game) {
        val list = Races.forGame(context, Challenges.keyOf(g))
        val bests = Races.bests(list)
        val secs = ArrayList<GPSec>()
        val bestItems = bests.map { (course, e) ->
            val n = list.count { it.course == course }
            Item(course, { Races.fmt(e.timeMs ?: 0L) + (e.place?.let { " \u2022 " + Races.place(it) } ?: "") + " \u2022 " + (if (n == 1) "1 race" else "$n races") }, pick = { openCourse(g, course, list) })
        }
        if (bestItems.isNotEmpty()) secs.add(GPSec("Best times", bestItems))
        val chals = Challenges.forGame(g).filter { it.kind == Challenges.TIME }
        if (chals.isNotEmpty()) secs.add(GPSec("Challenges", chals.map { c -> Item(c.note.ifEmpty { "Fastest time" } + ": " + c.line(), { if (c.open) null else "Done" }, sub = chalSub(c), pick = { openChallenge(c, g) }) }))
        val recent = list.sortedByDescending { it.at }.take(15).map { e ->
            Item(listOfNotNull(e.course, e.place?.let { Races.place(it) }, e.timeMs?.let { Races.fmt(it) }).joinToString(" \u2022 "),
                sub = listOfNotNull(e.mode, sessionWhen(e.at), if (e.party) "Party" else null).joinToString(" \u2022 "))
        }
        if (recent.isNotEmpty()) secs.add(GPSec("Recent races", recent, wide = true))
        if (list.isEmpty()) secs.add(GPSec("No races yet", listOf(Item("Finish a race", sub = "Play it here and every race you finish lands on this board"))))
        fun s(n: Int, w: String) = "$n $w" + if (n == 1) "" else "s"
        val stats = arrayListOf("Stats", s(list.size, "race"))
        if (list.any { it.place != null }) stats.add(s(list.count { it.place == 1 }, "win") + " \u2022 " + s(list.count { (it.place ?: 99) <= 3 }, "podium"))
        if (bests.isNotEmpty()) stats.add(s(bests.size, "course") + " with a time")
        menus.clear(); freeView = false; gamePage = GamePage(g, secs, "Stats", true, stats, list); rumble(Fx.CLICK); kick()
    }
    private fun rbGraphH() = 156 * u
    // ---------- one scroll feel for every vertical list (menus, game pages and Stats, achievements, the World Library, the picker) ----------
    // the same as Settings: a fling glides on and slows down; at an end the list carries on past it and a soft spring brings it back;
    // dragged past an end it gives like a rubber band. The overshoot is held in top itself (top < 0 or > max while it springs back)
    private fun scDrag(p: ScrollState, dy: Float, mx: Float) {
        p.sVel = 0f; p.sSprV = 0f
        val over = if (p.top < 0f) -p.top else if (p.top > mx) p.top - mx else 0f
        val outward = (p.top <= 0f && dy > 0) || (p.top >= mx && dy < 0)
        p.top -= dy * (if (outward) 0.5f / (1f + over / (90 * u)) else 1f)
        p.topTarget = p.top
    }
    private fun menuListH() = menuBox.height() - 68 * u
    private fun scRelease(p: ScrollState, vy: Float) { p.sVel = -vy; p.sAt = SystemClock.uptimeMillis(); kick() }
    /** one frame: true while it's still moving */
    private fun scStep(p: ScrollState, mx: Float, ease: Float = 0.35f): Boolean {
        val now = SystemClock.uptimeMillis(); val dt = if (p.sAt == 0L) 0.016f else ((now - p.sAt) / 1000f).coerceIn(0f, 0.034f); p.sAt = now
        if (p.sVel != 0f) {          // gliding: friction; reaching an end, it carries on past it with its speed, and springs back
            p.top += p.sVel * dt; p.sVel *= exp(-dt * 3.4f)
            if (p.top < 0f || p.top > mx) { p.sSprV = p.sVel.coerceIn(-5000f * u / 2.6f, 5000f * u / 2.6f); p.sVel = 0f }
            else if (abs(p.sVel) < 25f) p.sVel = 0f
            p.topTarget = p.top.coerceIn(0f, mx)
            return true
        }
        if (p.top < -0.5f || p.top > mx + 0.5f || p.sSprV != 0f) {          // past an end: the soft spring (no wobble)
            val edge = if (p.top < mx / 2) 0f else mx; var d = p.top - edge
            val k = 170f; val damp = 2f * sqrt(k); var left = dt
            while (left > 0f) { val h = min(left, 0.008f); p.sSprV += (-k * d - damp * p.sSprV) * h; d += p.sSprV * h; left -= h }
            if (abs(d) < 0.5f && abs(p.sSprV) < 20f) { p.top = edge; p.sSprV = 0f; p.topTarget = edge; return false }
            p.top = edge + d; p.topTarget = edge; return true
        }
        p.topTarget = p.topTarget.coerceIn(0f, mx)
        p.top += (p.topTarget - p.top) * ease
        if (abs(p.top - p.topTarget) > 0.5f) return true
        p.top = p.topTarget; return false
    }
    // ---------- Stats: a game's own page (games ArmPlay can read; GameStats keeps them while you play) ----------
    /** a Stats page: for any game ArmPlay can read (even before it's been played: the page then says how it fills in), or one with stats kept */
    private fun hasStats(g: Game) = g.system != "android" && g.system != "pc" && (GameStats.has(context, Challenges.keyOf(g)) || readable(g))
    private val readableCache = HashMap<String, Boolean>()
    private fun readable(g: Game): Boolean = readableCache.getOrPut(g.id) { try { val p = g.path; p != null && GameWatch.forGame(g.system, p) != null } catch (_: Throwable) { false } }
    /** the pulled-out case's L1 / the game page: a racing game's Race board, any other readable game's Stats */
    private fun openBoard(g: Game) { if (racer(g)) openRaceBoard(g) else openStats(g) }
    private fun openStats(g: Game) {
        val o = GameStats.load(context, Challenges.keyOf(g))
        val secs = ArrayList<GPSec>()
        // levels: best clear time each (in the game's order), how often cleared, lives lost there
        val lv = o.optJSONObject("levels"); val dAt = o.optJSONObject("deathsAt")
        val levels = statLevels(o)
        if (levels.isNotEmpty()) secs.add(GPSec("Levels", levels.map { l -> val e = lv!!.optJSONObject(l)!!
            Item(l, { GameStats.secs(e.optDouble("best")) }, sub = "${e.optInt("clears")} ${if (e.optInt("clears") == 1) "clear" else "clears"} \u2022 ${dAt?.optInt(l) ?: 0} lives lost") }))
        o.optJSONObject("splits")?.let { sp -> val ks = sp.keys().asSequence().toList().sortedBy { GameStats.order(it) ?: 0 }
            if (ks.isNotEmpty()) secs.add(GPSec("Best runs from the first level", ks.map { k -> Item("Reach $k", { GameStats.secs(sp.optDouble(k)) }) })) }
        o.optJSONObject("starTimes")?.let { st -> val ks = st.keys().asSequence().toList().sortedBy { st.optJSONObject(it)?.optString("course") ?: "" }
            if (ks.isNotEmpty()) secs.add(GPSec("Star times", ks.map { k -> val e = st.optJSONObject(k)!!
                Item(k, { GameStats.secs(e.optDouble("best")) }, sub = listOfNotNull(e.optString("course").ifEmpty { null }, "${e.optInt("count")}\u00D7").joinToString(" \u2022 ")) })) }
        // progress: per save file where the game says which is loaded (a section each), otherwise one for the game
        for ((title, set) in statSets(o)) {
            val cItems = ArrayList<Item>()
            set.keys().forEach { k -> val e = set.optJSONObject(k) ?: return@forEach
                val h = e.optJSONArray("hist"); val firstAt = h?.optJSONArray(0)?.optLong(0) ?: 0L; val lastAt = h?.optJSONArray(h.length() - 1)?.optLong(0) ?: 0L
                val best = e.optInt("best"); val nowV = e.optInt("now", best); val runs = e.optJSONArray("runs")?.length() ?: 0
                val up = if (h != null && h.length() > 1) "up ${(h.optJSONArray(h.length() - 1)?.optInt(1) ?: 0) - (h.optJSONArray(0)?.optInt(1) ?: 0)} since ${sessionWhen(firstAt)}" else if (lastAt > 0) "seen ${sessionWhen(lastAt)}" else null
                cItems.add(Item(k, { if (k.lowercase().contains("score")) "$best" else "Now $nowV" },
                    sub = if (k.lowercase().contains("score")) "Best ever" else listOfNotNull(if (best != nowV) "Most ever $best" else null, up, if (runs > 0) "${runs + 1} runs" else null).joinToString(" \u2022 ").replaceFirstChar { it.uppercase() }.ifEmpty { null })) }
            if (cItems.isNotEmpty()) secs.add(GPSec(title, cItems))
        }
        fun ranked(key: String) = o.optJSONObject(key)?.let { m -> m.keys().asSequence().map { it to m.optDouble(it) }.sortedByDescending { it.second }.toList() } ?: emptyList()
        val places = ranked("places").take(if (levels.isNotEmpty()) 6 else 12)
        val deaths = ranked("deathsAt").take(8)
        if (deaths.isNotEmpty() && levels.isEmpty()) secs.add(GPSec("Where you lose lives", deaths.map { (pl, n) -> Item(pl, { "${n.toInt()}" }) }))
        if (places.isNotEmpty()) secs.add(GPSec("Where you play", places.map { (pl, t) -> Item(pl, { GameStats.dur(t) }) }))
        if (secs.isEmpty()) secs.add(GPSec("No stats yet", listOf(Item("Play it in ArmPlay\u2019s own emulator", sub = "Time in each level, lives lost and progress fill in as you play (saved when you leave the game)"))))
        val lines = arrayListOf("Stats", "${GameStats.dur(o.optDouble("secs", 0.0))} played")
        if (o.has("deaths")) lines.add("${o.optInt("deaths")} ${if (o.optInt("deaths") == 1) "life" else "lives"} lost")
        o.optString("furthest").ifEmpty { null }?.let { lines.add("Furthest: $it") }
        o.optJSONObject("splits")?.let { sp -> sp.keys().asSequence().maxByOrNull { GameStats.order(it) ?: 0 }?.let { k -> lines.add("Best run to $k: ${GameStats.secs(sp.optDouble(k))}") } }
        lines.add("${o.optInt("sessions")} ${if (o.optInt("sessions") == 1) "session" else "sessions"}")
        menus.clear(); freeView = false; gamePage = GamePage(g, secs, "Stats", true, lines, null, o); rumble(Fx.CLICK); kick()
    }
    /** a level game's graphs: one level's clear times (L1 / R1: the next level), and the toughest levels (lives lost per clear) */
    private fun drawLevelGraphs(c: Canvas, p: GamePage, o: org.json.JSONObject, levels: List<String>, gy: Float, x0: Float, lw: Float, rx: Float, rw: Float, h: Float) {
        val green = 0xFF97C459.toInt(); val blue = 0xFF85B7EB.toInt(); val coral = 0xFFF0997B.toInt(); val dim = 0x8CFFFFFF.toInt()
        val lvObj = o.optJSONObject("levels")!!
        val level = levels[p.gc.mod(levels.size)]; val e = lvObj.optJSONObject(level)!!
        val arr = e.optJSONArray("times")
        val times = (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONArray(it)?.optDouble(1) }
        txt.textAlign = Paint.Align.LEFT; txt.textSize = 13 * u; txt.color = Color.WHITE
        c.drawText(ellipsize("$level clear times", txt, lw - 100 * u), x0 + 13 * u, gy + 22 * u, txt)
        if (levels.size > 1) { txt.color = dim; txt.textAlign = Paint.Align.RIGHT
            c.drawText(if (padMode) "L1  \u2039 ${p.gc.mod(levels.size) + 1}/${levels.size} \u203A  R1" else "\u2039 ${p.gc.mod(levels.size) + 1}/${levels.size} \u203A", x0 + lw - 12 * u, gy + 22 * u, txt); txt.textAlign = Paint.Align.LEFT }
        if (times.isNotEmpty()) {
            val best = times.min(); val worst = times.max(); val first = times.first()
            val gx0 = x0 + 16 * u; val gx1 = x0 + lw - 16 * u; val gt = gy + 36 * u; val gb = gy + h - 32 * u
            fun xOf(i: Int) = if (times.size == 1) (gx0 + gx1) / 2 else gx0 + (gx1 - gx0) * i / (times.size - 1)
            fun yOf(t: Double) = if (worst == best) (gt + gb) / 2 else gb - (gb - gt) * ((t - best) / (worst - best)).toFloat()
            stroke.color = 0x66FFFFFF; stroke.strokeWidth = 1.2f * u; stroke.pathEffect = android.graphics.DashPathEffect(floatArrayOf(4 * u, 4 * u), 0f)
            c.drawLine(gx0, yOf(best), gx1, yOf(best), stroke); stroke.pathEffect = null
            if (times.size > 1) { path.reset(); for ((i, t) in times.withIndex()) if (i == 0) path.moveTo(xOf(i), yOf(t)) else path.lineTo(xOf(i), yOf(t)); stroke.color = blue; stroke.strokeWidth = 2.2f * u; c.drawPath(path, stroke) }
            for ((i, t) in times.withIndex()) { fill.color = if (t == best) green else blue; c.drawCircle(xOf(i), yOf(t), (if (t == best) 4.2f else 2.6f) * u, fill) }
            txt.textSize = 12.5f * u; txt.color = green; val bl = "Best ${GameStats.secs(best)}"; c.drawText(bl, x0 + 13 * u, gy + h - 11 * u, txt)
            val more = if (times.size > 1 && first > best) "  \u2022  ${"%.1f".format(first - best)} s faster than your first" else "  \u2022  " + (if (times.size == 1) "1 clear" else "${times.size} clears")
            txt.color = dim; c.drawText(ellipsize(more, txt, lw - 26 * u - txt.measureText(bl)), x0 + 13 * u + txt.measureText(bl), gy + h - 11 * u, txt)
        }
        // right: the toughest levels, lives lost per clear (a level never cleared: its lives lost)
        txt.textSize = 12.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText("Toughest levels", rx + 12 * u, gy + 19 * u, txt)
        val dAt = o.optJSONObject("deathsAt")
        val tough = dAt?.keys()?.asSequence()?.filter { GameStats.order(it) != null }?.map { l -> val d = dAt.optInt(l); val cl = lvObj.optJSONObject(l)?.optInt("clears") ?: 0
            Triple(l, if (cl > 0) d.toFloat() / cl else d.toFloat() + 100f, if (cl > 0) "${"%.1f".format(d.toFloat() / cl).removeSuffix(".0")} lives / clear" else "not cleared \u2022 $d lives") }
            ?.filter { it.second > 0f }?.sortedByDescending { it.second }?.take(4)?.toList().orEmpty()
        if (tough.isEmpty()) { txt.color = dim; c.drawText(ellipsize("No lives lost in a level yet", txt, rw - 24 * u), rx + 12 * u, gy + 42 * u, txt) }
        for ((i, t) in tough.withIndex()) {
            val y = gy + 32 * u + i * 26 * u
            txt.textSize = 11.5f * u; txt.color = Color.WHITE; c.drawText(ellipsize(t.first, txt, rw * 0.45f), rx + 12 * u, y + 12 * u, txt)
            txt.color = coral; txt.textAlign = Paint.Align.RIGHT; c.drawText(ellipsize(t.third, txt, rw * 0.5f), rx + rw - 12 * u, y + 12 * u, txt); txt.textAlign = Paint.Align.LEFT
        }
    }
    /** the levels with a clear time, in the game's order */
    private fun statLevels(o: org.json.JSONObject): List<String> = o.optJSONObject("levels")?.keys()?.asSequence()?.toList()?.sortedBy { GameStats.order(it) ?: 0 }.orEmpty()
    /** a game's progress counters: ("Progress", counters) or, per save file, ("Progress \u00B7 File A", its counters)... */
    private fun statSets(o: org.json.JSONObject): List<Pair<String, org.json.JSONObject>> {
        val out = ArrayList<Pair<String, org.json.JSONObject>>()
        o.optJSONObject("files")?.let { fs -> fs.keys().asSequence().sorted().forEach { k -> fs.optJSONObject(k)?.let { out.add("Progress \u00B7 $k" to it) } } }
        o.optJSONObject("counts")?.let { if (it.length() > 0) out.add((if (out.isEmpty()) "Progress" else "Progress, no file") to it) }
        return out
    }
    /** the Stats page's graphs: a counter over time (L1 / R1: the next one), and where you lose lives */
    private fun drawStatGraphs(c: Canvas, p: GamePage, gy: Float) {
        val o = p.statObj ?: return
        val x0 = gpX0(); val fullW = W - edge - x0; val h = rbGraphH() - 14 * u
        val lw = fullW * 0.6f; val rx = x0 + lw + 10 * u; val rw = fullW - lw - 10 * u
        val blue = 0xFF85B7EB.toInt(); val green = 0xFF97C459.toInt(); val coral = 0xFFF0997B.toInt(); val dim = 0x8CFFFFFF.toInt()
        fill.color = 0x17FFFFFF
        rf.set(x0, gy, x0 + lw, gy + h); c.drawRoundRect(rf, 14 * u, 14 * u, fill)
        rf.set(rx, gy, rx + rw, gy + h); c.drawRoundRect(rf, 14 * u, 14 * u, fill)
        txt.textAlign = Paint.Align.LEFT; txt.textSize = 13 * u
        // left: a counter over time
        val levels = statLevels(o)
        if (levels.isNotEmpty()) { drawLevelGraphs(c, p, o, levels, gy, x0, lw, rx, rw, h); return }
        // every counter, each save file's own ("Stars \u00B7 File A")
        val all = statSets(o).flatMap { (title, set) -> val f = title.substringAfter(" \u00B7 ", ""); set.keys().asSequence().toList().map { k -> (if (f.isEmpty()) k else "$k \u00B7 $f") to set.optJSONObject(k) } }
        val names = all.map { it.first }
        if (names.isEmpty()) {
            // no counters for this game: time played in its top places, as bars
            val pl = o.optJSONObject("places")?.let { m -> m.keys().asSequence().map { it to m.optDouble(it) }.sortedByDescending { it.second }.take(4).toList() }.orEmpty()
            txt.color = 0x99FFFFFF.toInt(); c.drawText("Most played", x0 + 13 * u, gy + 22 * u, txt)
            val mx = pl.maxOfOrNull { it.second } ?: 0.0
            for ((i, e) in pl.withIndex()) {
                val y = gy + 40 * u + i * 24 * u; val bw = (lw - 160 * u) * (if (mx > 0) (e.second / mx).toFloat() else 0f)
                txt.textSize = 12 * u; txt.color = Color.WHITE; c.drawText(ellipsize(e.first, txt, 120 * u), x0 + 13 * u, y + 12 * u, txt)
                fill.color = blue; rf.set(x0 + 140 * u, y + 3 * u, x0 + 140 * u + max(4 * u, bw), y + 15 * u); c.drawRoundRect(rf, 4 * u, 4 * u, fill)
            }
            if (pl.isEmpty()) { txt.color = dim; c.drawText("Play a while to see it here", x0 + 13 * u, gy + 44 * u, txt) }
        } else {
            val name = names[p.gc.mod(names.size)]
            val e = all[p.gc.mod(names.size)].second
            val hist = e?.optJSONArray("hist")
            val pts = (0 until (hist?.length() ?: 0)).mapNotNull { i -> hist?.optJSONArray(i)?.let { it.optLong(0) to it.optInt(1) } }
            txt.color = Color.WHITE; c.drawText(name, x0 + 13 * u, gy + 22 * u, txt)
            if (names.size > 1) { txt.color = dim; txt.textAlign = Paint.Align.RIGHT
                c.drawText(if (padMode) "L1  ‹ ${p.gc.mod(names.size) + 1}/${names.size} ›  R1" else "‹ ${p.gc.mod(names.size) + 1}/${names.size} ›", x0 + lw - 12 * u, gy + 22 * u, txt); txt.textAlign = Paint.Align.LEFT }
            val gx0 = x0 + 16 * u; val gx1 = x0 + lw - 16 * u; val gt = gy + 36 * u; val gb = gy + h - 32 * u
            if (pts.size >= 2) {
                val t0 = pts.first().first; val t1 = pts.last().first; val v0 = pts.minOf { it.second }; val v1 = pts.maxOf { it.second }
                fun xOf(t: Long) = if (t1 == t0) gx1 else gx0 + (gx1 - gx0) * ((t - t0).toFloat() / (t1 - t0))
                fun yOf(v: Int) = if (v1 == v0) (gt + gb) / 2 else gb - (gb - gt) * (v - v0) / (v1 - v0).toFloat()
                path.reset(); path.moveTo(xOf(pts[0].first), yOf(pts[0].second))
                for (i in 1 until pts.size) { path.lineTo(xOf(pts[i].first), yOf(pts[i - 1].second)); path.lineTo(xOf(pts[i].first), yOf(pts[i].second)) }          // (steps: a counter goes up in jumps)
                stroke.color = blue; stroke.strokeWidth = 2.2f * u; c.drawPath(path, stroke)
                fill.color = green; c.drawCircle(xOf(pts.last().first), yOf(pts.last().second), 4.2f * u, fill)
                val nowV = e?.optInt("now", pts.last().second) ?: pts.last().second; val best = e?.optInt("best") ?: nowV
                txt.textSize = 12.5f * u; txt.color = green; val bl = "Now $nowV"; c.drawText(bl, x0 + 13 * u, gy + h - 11 * u, txt)
                txt.color = dim; c.drawText(ellipsize((if (best > nowV) "  \u2022  most ever $best" else "") + "  \u2022  this run up ${pts.last().second - pts.first().second} since ${sessionWhen(t0)}", txt, lw - 26 * u - txt.measureText(bl)), x0 + 13 * u + txt.measureText(bl), gy + h - 11 * u, txt)
            } else {
                txt.textSize = 30 * u; txt.color = Color.WHITE; c.drawText("${e?.let { it.optInt("now", it.optInt("best")) } ?: 0}", gx0, (gt + gb) / 2 + 10 * u, txt)
                txt.textSize = 12.5f * u; txt.color = dim; c.drawText("The graph fills in as it goes up", x0 + 13 * u, gy + h - 11 * u, txt)
            }
        }
        // right: where you lose lives
        txt.textSize = 12.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText("Lives lost", rx + 12 * u, gy + 19 * u, txt)
        val d = o.optJSONObject("deathsAt")?.let { m -> m.keys().asSequence().map { it to m.optInt(it) }.sortedByDescending { it.second }.take(4).toList() }.orEmpty()
        if (d.isEmpty()) { txt.color = dim; c.drawText(ellipsize(if (o.has("deaths")) "None yet" else "This game doesn’t show lives", txt, rw - 24 * u), rx + 12 * u, gy + 42 * u, txt) }
        else {
            val mx = d.maxOf { it.second }
            for ((i, e) in d.withIndex()) {
                val y = gy + 32 * u + i * 26 * u
                txt.textSize = 11.5f * u; txt.color = Color.WHITE; c.drawText(ellipsize(e.first, txt, rw - 60 * u), rx + 12 * u, y + 10 * u, txt)
                txt.textAlign = Paint.Align.RIGHT; c.drawText("${e.second}", rx + rw - 12 * u, y + 10 * u, txt); txt.textAlign = Paint.Align.LEFT
                fill.color = coral; rf.set(rx + 12 * u, y + 14 * u, rx + 12 * u + max(3 * u, (rw - 24 * u) * e.second / mx), y + 18 * u); c.drawRoundRect(rf, 2 * u, 2 * u, fill)
            }
        }
    }
    /** the courses with a time, most raced first (the graph starts on the one you race most) */
    private fun rbCourses(p: GamePage) = p.races.orEmpty().filter { it.timeMs != null }.groupingBy { it.course }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
    /** the race board's graphs: one course's times over time (lower is faster; the best is green), the places you finish in, and the
     *  laps of your best race on that course */
    private fun drawRaceGraphs(c: Canvas, p: GamePage, gy: Float) {
        val list = p.races ?: return
        val x0 = gpX0(); val fullW = W - edge - x0; val h = rbGraphH() - 14 * u
        val lw = fullW * 0.6f; val rx = x0 + lw + 10 * u; val rw = fullW - lw - 10 * u
        val ph = (h - 10 * u) * 0.55f
        val green = 0xFF97C459.toInt(); val blue = 0xFF85B7EB.toInt(); val dim = 0x8CFFFFFF.toInt()
        fill.color = 0x17FFFFFF
        rf.set(x0, gy, x0 + lw, gy + h); c.drawRoundRect(rf, 14 * u, 14 * u, fill)
        rf.set(rx, gy, rx + rw, gy + ph); c.drawRoundRect(rf, 14 * u, 14 * u, fill)
        rf.set(rx, gy + ph + 10 * u, rx + rw, gy + h); c.drawRoundRect(rf, 14 * u, 14 * u, fill)
        txt.textAlign = Paint.Align.LEFT
        val courses = rbCourses(p)
        val course = if (courses.isEmpty()) null else courses[p.gc.mod(courses.size)]
        // left: that course's times, oldest to newest
        txt.textSize = 13 * u
        if (course == null) { txt.color = dim; c.drawText(ellipsize("Finish a race to see your times here", txt, lw - 26 * u), x0 + 13 * u, gy + 24 * u, txt) }
        else {
            txt.color = Color.WHITE; c.drawText(ellipsize(course, txt, lw - 100 * u), x0 + 13 * u, gy + 22 * u, txt)
            if (courses.size > 1) {
                txt.color = dim; txt.textAlign = Paint.Align.RIGHT
                c.drawText(if (padMode) "L1  \u2039 ${p.gc.mod(courses.size) + 1}/${courses.size} \u203A  R1" else "\u2039 ${p.gc.mod(courses.size) + 1}/${courses.size} \u203A", x0 + lw - 12 * u, gy + 22 * u, txt)
                txt.textAlign = Paint.Align.LEFT
            }
            val ts = list.filter { it.course == course && it.timeMs != null }.sortedBy { it.at }.takeLast(60)
            val times = ts.map { it.timeMs ?: 0L }
            val best = times.min(); val worst = times.max(); val first = times.first()
            val gx0 = x0 + 16 * u; val gx1 = x0 + lw - 16 * u; val gt = gy + 36 * u; val gb = gy + h - 32 * u
            fun xOf(i: Int) = if (times.size == 1) (gx0 + gx1) / 2 else gx0 + (gx1 - gx0) * i / (times.size - 1)
            fun yOf(t: Long) = if (worst == best) (gt + gb) / 2 else gb - (gb - gt) * (t - best) / (worst - best).toFloat()
            stroke.color = 0x66FFFFFF; stroke.strokeWidth = 1.2f * u; stroke.pathEffect = android.graphics.DashPathEffect(floatArrayOf(4 * u, 4 * u), 0f)
            c.drawLine(gx0, yOf(best), gx1, yOf(best), stroke); stroke.pathEffect = null
            if (times.size > 1) {
                path.reset(); for ((i, t) in times.withIndex()) if (i == 0) path.moveTo(xOf(i), yOf(t)) else path.lineTo(xOf(i), yOf(t))
                stroke.color = blue; stroke.strokeWidth = 2.2f * u; c.drawPath(path, stroke)
            }
            for ((i, t) in times.withIndex()) { fill.color = if (t == best) green else blue; c.drawCircle(xOf(i), yOf(t), (if (t == best) 4.2f else 2.6f) * u, fill) }
            txt.textSize = 12.5f * u; txt.color = green
            val bl = "Best ${Races.fmt(best)}"; c.drawText(bl, x0 + 13 * u, gy + h - 11 * u, txt)
            val more = if (times.size > 1 && first > best) "  \u2022  ${"%.1f".format((first - best) / 1000.0)} s faster than your first" else "  \u2022  " + (if (times.size == 1) "1 race" else "${times.size} races")
            txt.color = dim; c.drawText(ellipsize(more, txt, lw - 26 * u - txt.measureText(bl)), x0 + 13 * u + txt.measureText(bl), gy + h - 11 * u, txt)
        }
        // right, top: places
        val pl = IntArray(8); for (e in list) e.place?.let { if (it in 1..8) pl[it - 1]++ }
        txt.textSize = 12.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText("Places", rx + 12 * u, gy + 19 * u, txt)
        val pm = pl.max()
        if (pm == 0) { txt.color = dim; c.drawText(ellipsize("No places yet", txt, rw - 24 * u), rx + 12 * u, gy + 40 * u, txt) }
        else {
            val bx0 = rx + 12 * u; val bw = (rw - 24 * u) / 8; val bt = gy + 26 * u; val bb = gy + ph - 18 * u
            for (k in 0 until 8) {
                val bh = max((bb - bt) * pl[k] / pm, 1.5f * u)
                fill.color = if (k == 0) green else 0x59FFFFFF
                rf.set(bx0 + k * bw + 1.5f * u, bb - bh, bx0 + (k + 1) * bw - 1.5f * u, bb); c.drawRoundRect(rf, 2 * u, 2 * u, fill)
            }
            txt.textSize = 11 * u; txt.color = dim; c.drawText("1st", bx0, gy + ph - 5 * u, txt)
            txt.textAlign = Paint.Align.RIGHT; c.drawText("8th", bx0 + 8 * bw, gy + ph - 5 * u, txt); txt.textAlign = Paint.Align.LEFT
        }
        // right, bottom: the laps of the best race on that course (the fastest lap in green)
        val ly = gy + ph + 10 * u
        txt.textSize = 12.5f * u; txt.color = 0x99FFFFFF.toInt(); c.drawText("Laps, best race", rx + 12 * u, ly + 19 * u, txt)
        val be = if (course == null) null else list.filter { it.course == course && it.timeMs != null }.minByOrNull { it.timeMs ?: 0L }
        val laps = be?.laps
        txt.textSize = 13 * u
        if (laps.isNullOrEmpty()) { txt.color = dim; c.drawText(ellipsize(if (be == null) "\u2014" else "Not recorded for this game yet", txt, rw - 24 * u), rx + 12 * u, ly + 40 * u, txt) }
        else {
            val fl = laps.min(); var lx = rx + 12 * u
            for ((k, l) in laps.withIndex()) {
                val s = Races.fmt(l) + if (k < laps.size - 1) "  " else ""
                txt.color = if (l == fl) green else Color.WHITE
                if (lx + txt.measureText(s) > rx + rw - 8 * u) break
                c.drawText(s, lx, ly + 40 * u, txt); lx += txt.measureText(s)
            }
        }
        txt.color = Color.WHITE
    }
    /** one course: your times on it, fastest first, and a challenge from the best one */
    private fun openCourse(g: Game, course: String, list: List<Races.Entry>) {
        val mine = list.filter { it.course == course && it.timeMs != null }.sortedBy { it.timeMs }
        val items = ArrayList<Item>()
        val best = mine.firstOrNull()?.timeMs
        if (best != null) items.add(Item("Challenge someone to beat ${Races.fmt(best)}", sub = "Their races on $course count by themselves", pick = { chalCourse(g, course, best) }))
        for (e in mine.take(20)) items.add(Item(Races.fmt(e.timeMs ?: 0L) + (e.place?.let { " \u2022 " + Races.place(it) } ?: ""), { sessionWhen(e.at) }, sub = e.mode))
        push(Menu(course, items))
    }
    private fun chalCourse(g: Game, course: String, ms: Long) {
        fun send(to: String, toN: String) {
            Challenges.create(g, Challenges.TIME, ms, course, to, toN); menus.clear(); rumble(Fx.HEAVY)
            toast("Challenge set: $course, ${Races.fmt(ms)}" + if (toN.isNotEmpty()) " for $toN" else ""); openRaceBoard(g)
        }
        val who = ArrayList<Item>()
        who.add(Item("Anyone", sub = "Your party and everyone who sees your shared shelf", pick = { send("", "") }))
        for (m in Party.members.values.distinctBy { it.id }) who.add(Item(m.name, { "In the party" }, pick = { send(m.id, m.name) }))
        for (e in PalPass.encounters().sortedByDescending { it.last }.take(12)) if (Party.members.values.none { it.id == e.id }) who.add(Item("${PalPass.ICONS[e.icon]} ${e.name}", { palAgo(e.last) }, pick = { send(e.id, e.name) }))
        push(Menu("Who for?", who))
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
        var y = if (p.graphs) rbGraphH() else 0f; var row = 0; var i = 0          // (the race board: its graphs above the tiles)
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
        if (p.stats != null) { lines.clear(); lines.addAll(p.stats) }          // (the race board: race counts in place of play time)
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
        c.drawText(p.title, gpX0(), 40 * u, bold)
        // right: sections of tiles
        val th = gpTileH(); val view = gpView()
        if (p.follow && p.items.isNotEmpty()) {
            val sy = p.ys[p.sel]
            val head = if (p.colOf[p.sel] == 0 && p.heads.any { abs(it.second + gpHeadH() - sy) < 1f }) gpHeadH() else 0f   // show the section's name with its first row
            if (sy - head < p.topTarget) p.topTarget = sy - head
            if (sy + th > p.topTarget + view) p.topTarget = sy + th - view
        }
        if (p.graphs && p.follow && p.items.isNotEmpty() && p.rowOf[p.sel] == 0) p.topTarget = 0f          // (the first row: the graphs above it stay in view)
        if (!dragging && scStep(p, gpMaxTop(p))) postInvalidateOnAnimation()
        val top = gpTop()
        c.save(); c.clipRect(gpX0() - 6 * u, top - 4 * u, W, H - hintH)
        semi.textSize = 12.5f * u; semi.color = 0x99FFFFFF.toInt(); semi.textAlign = Paint.Align.LEFT
        for ((t, hy) in p.heads) c.drawText(t.uppercase(), gpX0() + 2 * u, top + hy - p.top + 18 * u, semi)
        semi.color = Color.WHITE
        if (p.races != null) drawRaceGraphs(c, p, top - p.top)
        if (p.statObj != null) drawStatGraphs(c, p, top - p.top)
        for ((i, it) in p.items.withIndex()) {
            val x = p.xs[i]; val y = top + p.ys[i] - p.top; val tw = p.ws[i]
            if (y > H || y + th < top - 4 * u) continue
            val on = i == p.sel
            val primary = i == 0 && !p.race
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
        if (it.pick == null && it.right == null) return
        rumble(Fx.CLICK); activate(it); kick()
    }
    private fun gpTap(p: GamePage, x: Float, y: Float) {
        if (x > W - edge - 44 * u && y < 60 * u) { gamePage = null; buzz(); kick(); return }
        if (x < gpX0() - 6 * u) {   // the cover: play
            if (y < 24 * u + 160 * u) { gamePage = null; buzz(); playOrAsk(p.g) }
            return
        }
        gpLayout(p)
        val cy = y - gpTop() + p.top
        if (p.graphs && cy in 0f..rbGraphH()) {          // the race board's graph: tap its left half for the course before, its right half for the next
            val lw = (W - edge - gpX0()) * 0.6f
            if (x < gpX0() + lw) { p.gc += if (x < gpX0() + lw / 2) -1 else 1; buzz(); kick() }
            return
        }
        val th = gpTileH()
        val i = p.items.indices.firstOrNull { x >= p.xs[it] && x <= p.xs[it] + p.ws[it] && cy >= p.ys[it] && cy <= p.ys[it] + th } ?: return
        p.sel = i; p.follow = false; gpActivate(p)
    }

    /** like a Switch: one game at a time. Starting another while one is open asks first, then closes the open one */
    private fun playOrAsk(g: Game) {
        if (visiting != null && g.id.startsWith("world:")) { viewOnly(); return }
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
            KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_MODE)
        capture?.let { cb -> if (k in Controls.PHYS) { if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) { capture = null; cb(k); kick() }; return true } }          // (Controls: the button you pressed)
        if (!handled) return false
        if (e.action == KeyEvent.ACTION_UP) fvKeyUp(k)
        if (e.action != KeyEvent.ACTION_DOWN) return true
        if (launchOn) return true
        if (isPad(e)) { lastPadId = e.deviceId; if (!padMode) { padMode = true; onSizeChangedLite() } }
        if (party != null) return partyKey(k)
        guide?.let { return guideKey(it, k) }
        // an open case: X the 3D view, R1 open / close it; in the 3D view the D-pad turns it
        if (spineOn && menus.isEmpty() && picker == null && spinePlayAt == 0L && spineCloseAt == 0L) {
            when (k) {
                KeyEvent.KEYCODE_BUTTON_X -> { if (e.repeatCount == 0) toggleFree(); return true }
                KeyEvent.KEYCODE_BUTTON_L1 -> { val o = spineOpen; if (!freeView && visiting == null && o != null && (racer(o) || hasStats(o))) { if (e.repeatCount == 0) openBoard(o); return true } }
                KeyEvent.KEYCODE_BUTTON_R1 -> if (!freeView) { if (e.repeatCount == 0) toggleOpen(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (freeView) { fvKey(-1f, 0f); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (freeView) { fvKey(1f, 0f); return true }
                KeyEvent.KEYCODE_DPAD_UP -> if (freeView) { fvKey(0f, -1f); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (freeView) { fvKey(0f, 1f); return true }
                KeyEvent.KEYCODE_BUTTON_A -> if (freeView) return true
            }
        }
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
        worldView?.let { w ->
            if (menus.isEmpty()) {
                when (k) {
                    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> worldInfo(w)
                    KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> { worldView = null; rumble(Fx.TICK) }
                    KeyEvent.KEYCODE_BUTTON_MODE -> homePressed()
                }
                kick(); return
            }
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
                KeyEvent.KEYCODE_BUTTON_L1 -> gamePage?.let { if (it.graphs) { it.gc--; rumble(Fx.TICK) } }
                KeyEvent.KEYCODE_BUTTON_R1 -> gamePage?.let { if (it.graphs) { it.gc++; rumble(Fx.TICK) } }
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
                KeyEvent.KEYCODE_BUTTON_Y -> { if (setPage?.icons == true) { rumble(Fx.CLICK); searchSettings() }; return }
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_SELECT -> return
            }
        }
        if (picker != null && k == KeyEvent.KEYCODE_BUTTON_X) { rumble(Fx.CLICK); pickerAdjust(); return }   // X: move / zoom it first
        if (picker != null && k != KeyEvent.KEYCODE_BUTTON_A && k != KeyEvent.KEYCODE_BUTTON_B && k != KeyEvent.KEYCODE_ENTER &&
            k != KeyEvent.KEYCODE_DPAD_CENTER && k != KeyEvent.KEYCODE_ESCAPE && k != KeyEvent.KEYCODE_BUTTON_MODE) return
        when (k) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (picker != null) { rumble(Fx.CLICK); pickerChoose() }
                else if (menus.isNotEmpty()) { val m = menus.last(); m.items.getOrNull(m.sel)?.let { if (it.pick != null || it.right != null) { rumble(Fx.CLICK); activate(it) } }; kick() }
                else if (setPage != null) spActivate(setPage!!)
                else { if (zone == 0 || (tab == 0 && (homeSel >= home.size || homeBtn == 1)) || setup || (scanned && all.isEmpty())) rumble(Fx.CLICK); activate() }
            }
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> if (back()) rumble(Fx.TICK)
            KeyEvent.KEYCODE_BUTTON_X -> if (menus.isEmpty() && zone == 1) current()?.let { openOptions(it) }
            KeyEvent.KEYCODE_BUTTON_Y -> if (menus.isEmpty() && tab == 1) { val o = spineOpen; if (spineOn && o != null && spinePlayAt == 0L && spineCloseAt == 0L) { if (visiting != null) openChallenges(o) else openCustomize(o) } else openFilter() }
                else if (menus.isEmpty() && tab == 0 && zone == 1) home.getOrNull(homeSel)?.let { if (it.id == Prefs.playing) { rumble(Fx.CLICK); act.closeGame(it) } }
            KeyEvent.KEYCODE_BUTTON_SELECT -> if (menus.isEmpty() && tab == 1) cycleSort()
            KeyEvent.KEYCODE_BUTTON_L2 -> if (menus.isEmpty() && tab == 1 && Prefs.libShelf) shelfStep(-1)
            KeyEvent.KEYCODE_BUTTON_R2 -> if (menus.isEmpty() && tab == 1 && Prefs.libShelf) shelfStep(1)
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

    /** a D-pad press in the 3D view (D-pads that send key presses): turns it while held; the key's release stops it (see onPadKeyUp) */
    private fun fvKey(x: Float, y: Float) { if (x != 0f) fvKeyX = x; if (y != 0f) fvKeyY = y; fvPX = fvKeyX; fvPY = fvKeyY; kick() }
    private var fvKeyX = 0f; private var fvKeyY = 0f
    fun fvKeyUp(k: Int): Boolean {
        if (!freeView) return false
        when (k) { KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> fvKeyX = 0f; KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> fvKeyY = 0f; else -> return false }
        fvPX = fvKeyX; fvPY = fvKeyY; kick(); return true
    }
    fun onPadMotion(e: MotionEvent): Boolean {
        if ((e.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK || e.action != MotionEvent.ACTION_MOVE) return false
        capture?.let { cb ->          // (Controls: triggers that are axes, not buttons, on many controllers)
            val l = max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)); val r = max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))
            if (l > 0.5f || r > 0.5f) { capture = null; cb(if (l > 0.5f) KeyEvent.KEYCODE_BUTTON_L2 else KeyEvent.KEYCODE_BUTTON_R2); kick() }
            return true
        }
        lastPadId = e.deviceId
        if (!padMode) { padMode = true; onSizeChangedLite() }
        // the 3D view: right stick turns the case, left stick zooms, D-pad moves the view when zoomed in; nothing else moves
        if (freeView && spineOn && menus.isEmpty() && picker == null) {
            fun dz(v: Float) = if (abs(v) < 0.15f) 0f else v
            val dev = e.device; val zr = dev?.getMotionRange(MotionEvent.AXIS_RZ, e.source); val useZ = zr != null && zr.min < -0.5f
            val rx = dz(e.getAxisValue(if (useZ) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX)); val ry = dz(e.getAxisValue(if (useZ) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY))
            val lx = dz(e.getAxisValue(MotionEvent.AXIS_X)); val ly = dz(e.getAxisValue(MotionEvent.AXIS_Y))
            val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X); val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
            fvSX = rx; fvSY = ry          // right stick: look around
            fvZV = ly                     // left stick up / down: zoom in / out
            fvPX = if (abs(hx) > 0.5f) sign(hx) else fvKeyX; fvPY = if (abs(hy) > 0.5f) sign(hy) else fvKeyY          // D-pad: move the view (only does anything zoomed in)
            stickX = 0; stickY = 0; ui.removeCallbacks(stickRepeat)
            kick(); return true          // (the frame clock isn't restarted here: that made every stick update a zero-length step, so turning stuttered)
        }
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
        if (spineOn) { wheelOn = false; wheelAcc = 0f; return }          // (a case is out, or still going back: the shelf doesn't move under it, with either stick)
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
        if (party != null) { if (e.actionMasked == MotionEvent.ACTION_UP) party?.let { _ -> partyTap(e.x, e.y) }; return true }
        cropper?.let { return cropTouch(it, e) }
        guide?.let { return guideTouch(it, e) }
        if (freeView && spineOn && menus.isEmpty() && picker == null) { freeTouch(e); return true }
        if (visiting != null && menus.isEmpty() && picker == null && spineOpen == null && e.actionMasked == MotionEvent.ACTION_UP && leaveRect.contains(e.x, e.y)) { endVisit(); buzz(); return true }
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
                        picker == null && achView == null && story == null && gallery == null && worldView == null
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
        if (worldView != null && menus.isEmpty()) {
            if (dragAxis == 2) { val w = worldView!!; w.follow = false; scDrag(w, dy, worldMaxTop(w)) }
        } else if (achView != null) {
            if (dragAxis == 2) { val v = achView!!; v.follow = false; scDrag(v, dy, achMaxTop(v)) }
        } else if (picker != null) {
            if (dragAxis == 2) { val p = picker!!; scDrag(p, dy, pickerMaxTop(p)) }
        } else if (menus.isEmpty() && gamePage != null) {
            if (dragAxis == 2) { val p = gamePage!!; p.follow = false; scDrag(p, dy, gpMaxTop(p)) }
        } else if (story != null || gallery != null) {
        } else if (menus.isEmpty() && trophy != null) {
            val t = trophy!!
            if (dragAxis == 2) { t.follow = false; t.top -= dy; t.topT = t.top }
            else trAt(t, downX, downY)?.let { (r, _) -> val row = t.rows[r]; row.sx -= dx; row.sxT = row.sx }
        } else if (menus.isEmpty() && setPage != null) {
            if (dragAxis == 2) { val p = setPage!!; p.follow = false; p.vel = 0f; p.strV = 0f
                // past either end the list keeps moving, more and more stiffly (a rubber band); it springs back when you let go
                val mx = spMaxTop(p); var move = -dy
                if (p.str != 0f && sign(move) != sign(p.str)) {          // pulling back: undo the stretch first
                    val nv = p.str + move; if (sign(nv) == sign(p.str)) { p.str = nv; move = 0f } else { move = nv; p.str = 0f }
                }
                val nt = p.top + move
                if (nt < 0f || nt > mx) {
                    val extra = if (nt < 0f) nt else nt - mx; p.top = nt.coerceIn(0f, mx)
                    p.str += extra * 0.5f / (1f + abs(p.str) / (90 * u))
                } else p.top = nt
                p.topTarget = p.top }
        } else if (menus.isNotEmpty()) {
            if (dragAxis == 2) { val m = menus.last(); m.follow = false; scDrag(m, dy, max(0f, m.items.size * menuRowH() - menuListH())) }
        } else if (tab == 0 && dragAxis == 1 && !setup) {
            val sp = if (Prefs.layout == 0) cardW() * 1.06f else cardW() * 0.92f
            if (!homeDragging) { homeDragging = true; dragFrom = homeSel; tickAt = scroll.roundToInt(); flinging = false }
            scroll = (scroll - dx / sp).coerceIn(-0.4f, homeLast() + 0.4f)
            tickHome()
        } else if (tab == 1 && spineOpen == null && dragAxis == (if (Prefs.libShelf && Prefs.libSpines) 1 else 2)) {          // (not while a case is out or going back: it has to return to its own place, as with a controller)
            if (Prefs.libShelf && Prefs.libSpines) { libY -= dx; spineFollow() } else {
                // past either end the grid keeps moving, more and more stiffly (a rubber band), and springs back when you let go
                libStrV = 0f; val mx = maxLibY(); var move = -dy
                if (libStr != 0f && sign(move) != sign(libStr)) { val nv = libStr + move; if (sign(nv) == sign(libStr)) { libStr = nv; move = 0f } else { move = nv; libStr = 0f } }
                val nt = libY + move
                if (nt < 0f || nt > mx) { val extra = if (nt < 0f) nt else nt - mx; libY = nt.coerceIn(0f, mx); libStr += extra * 0.5f / (1f + abs(libStr) / (90 * u)) } else libY = nt
            }
            libYTarget = libY
        }
        invalidate()
    }

    private fun release(vx: Float, vy: Float) {
        worldView?.let { w -> if (menus.isEmpty()) { scRelease(w, vy); return } }
        achView?.let { v -> scRelease(v, vy); return }
        picker?.let { p -> scRelease(p, vy); return }
        if (menus.isEmpty()) gamePage?.let { p -> scRelease(p, vy); return }
        if (story != null || gallery != null) return
        if (menus.isEmpty()) trophy?.let { t ->
            if (dragAxis == 2) t.topT = (t.top - vy * 0.3f).coerceIn(0f, trMaxTop(t))
            else trAt(t, downX, downY)?.let { (r, _) -> val row = t.rows[r]; row.sxT = row.sx - vx * 0.3f }
            return
        }
        if (menus.isEmpty()) setPage?.let { p -> p.vel = -vy; p.velAt = SystemClock.uptimeMillis(); kick(); return }          // (a fling: it glides on and slows down by itself)
        if (menus.isNotEmpty()) {
            val m = menus.last()
            val view = menuBox.height() - 68 * u
            scRelease(m, vy)   // a flick keeps it gliding
            return
        }
        if (tab == 0) {
            val sp = if (Prefs.layout == 0) cardW() * 1.06f else cardW() * 0.92f
            // Touch: work out where the flick will come to rest, pick that game, and glide there, slowing down so it stops
            // exactly on it (no running past and springing back). Even a short drag moves at least one game.
            val v = -vx / sp                     // cards per second
            var target = (scroll + v / 1.5f).roundToInt()          // a hard flick carries a long way (and a soft one a little)
            if (target == dragFrom && abs(scroll - dragFrom) > 0.12f) target = dragFrom + sign(scroll - dragFrom).toInt()
            target = target.coerceIn(0, homeLast())
            glideTo(target, v)
        } else {
            if (spineOpen != null) return          // (a case is out: the shelf stays where it is)
            flingV = -(if (Prefs.libShelf && Prefs.libSpines) vx else vy) * 1.25f; flinging = abs(flingV) > 300
            if (!flinging) { libYTarget = libY; if (Prefs.libShelf && Prefs.libSpines) { libYTarget = libY.coerceIn(0f, maxLibY()); spineFollow() } else clampLibScroll() }
        }
    }

    /** decelerate a fling; returns true while still moving */
    /** the shelf under your finger: the case nearest the middle of the screen is the one you're on, with a little tick as each one passes (like Home) */
    /** Settings > Discord: connect once (Discord asks you), then what shows on your profile */
    private fun openDiscord() {
        val rows = ArrayList<Item>()
        if (!DiscordPresence.linked) rows.add(Item("Connect Discord", sub = "Discord opens to ask \u201CAllow ArmPlay to show your activity?\u201D. Only the game, how long, and game details are shared",
            pick = { DiscordPresence.connect(); closeTopMenu(); toast("Approve it in Discord, then come back") }))
        else {
            rows.add(Item(if (DiscordPresence.userName.isNotEmpty()) "Connected as ${DiscordPresence.userName}" else "Connected",
                { if (DiscordPresence.status == 3) "Online" else "Connecting\u2026" }, sub = "Disconnect anytime here, or in Discord\u2019s Authorized Apps"))
            rows.add(Item("Disconnect", pick = { confirm("ArmPlay stops showing your games on Discord", "Stays connected", "disconnect") { DiscordPresence.disconnect(); closeTopMenu() } }))
        }
        rows.add(Item("Show what I\u2019m playing", { if (DiscordPresence.enabled) "On" else "Off" }, sub = "Your Discord friends see the game and how long you\u2019ve played",
            left = { DiscordPresence.enabled = !DiscordPresence.enabled; kick() }, right = { DiscordPresence.enabled = !DiscordPresence.enabled; kick() }, pick = { DiscordPresence.enabled = !DiscordPresence.enabled; kick() }))
        rows.add(Item("Show game details", { if (DiscordPresence.details) "On" else "Off" }, sub = "Track, lap and place, in games ArmPlay can read",
            left = { DiscordPresence.details = !DiscordPresence.details; kick() }, right = { DiscordPresence.details = !DiscordPresence.details; kick() }, pick = { DiscordPresence.details = !DiscordPresence.details; kick() }))
        DiscordPresence.lastError?.let { e -> rows.add(Item("Last problem", { null }, sub = e.take(120))) }
        rows.add(Item("Connection log", sub = "What ArmPlay sent Discord, and when the connection changed (newest first)", pick = {
            val n = CrashLog.notes(act).filter { it.contains("Discord:") }.map { it.replace("Discord: ", "") }
            push(Menu("Connection log", if (n.isEmpty()) listOf(Item("Nothing yet")) else n.take(30).flatMap { l -> l.chunked(44).map { Item(it) } }))
        }))
        push(Menu("Discord", rows))
    }
    private fun spineFollow() {
        if (spineXs.size != lib.size || lib.isEmpty()) return
        val mid = libY + W / 2; var best = libSel; var bd = Float.MAX_VALUE
        for (k in spineXs.indices) { val d = abs(spineXs[k] + spineWs[k] / 2 - mid); if (d < bd) { bd = d; best = k } }
        if (best != libSel) { libSel = best; rumble(Fx.DETENT); kick() }
    }
    private fun stepFling(dt: Float): Boolean {
        if (tab == 0) {
            // an ease-out curve that starts at the finger's speed and settles softly onto the chosen game
            glideT += dt
            val k = (glideT / glideDur).coerceIn(0f, 1f); val inv = 1f - k
            scroll = glideFrom + glideDist * (1f - inv * inv * inv)
            tickHome()
            if (k >= 1f) { scroll = glideTarget.toFloat(); homeSel = glideTarget; flingV = 0f; flinging = false; return false }
        } else {
            libY += flingV * dt; flingV *= exp(-dt * (if (Prefs.libShelf && Prefs.libSpines) 1.7f else 2.1f)); libYTarget = libY          // (the shelf: a slightly longer, softer coast)
            val max = maxLibY()
            val spines = Prefs.libShelf && Prefs.libSpines
            if (libY < 0 || libY > max) {
                if (spines) flingV *= 0.4f
                else { libY = libY.coerceIn(0f, max); libYTarget = libY; libStrV = flingV.coerceIn(-5000f * u / 2.6f, 5000f * u / 2.6f); flingV = 0f }          // the grid hits an end: it carries on past it with the speed it had, then springs back
            }
            if (spines) spineFollow()
            // the shelf just glides to a stop wherever it gets to (no snapping); the case nearest the middle is the one you're on
            if (abs(flingV) < 25f) { flinging = false; if (spines) { libYTarget = libY.coerceIn(0f, maxLibY()); spineFollow() } else clampLibScroll() }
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
        glideDur = if (d < 0.002f) 0f else if (sign(v) == sign(glideDist) && abs(v) > 0.1f) (3f * d / abs(v)).coerceIn(0.4f, 2.8f) else 0.45f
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

    private fun maxLibY(): Float = if (Prefs.libShelf && Prefs.libSpines) max(0f, libTotalH - W) else max(0f, libTotalH - (contentBottom() - contentTop() - libHeaderH()) + 52 * u)   // room to scroll the last row above the floating buttons
    private fun clampLibScroll() {
        libYTarget = libYTarget.coerceIn(0f, maxLibY())
        if (Prefs.libShelf && Prefs.libSpines) {
            // after a swipe: if the selected spine slid off screen, select the one nearest the middle
            if (libSel in spineXs.indices && (spineXs[libSel] - libYTarget < 0f || spineXs[libSel] + spineWs[libSel] - libYTarget > W)) {
                val mid = libYTarget + W / 2; var best = libSel; var bd = Float.MAX_VALUE
                for (k in spineXs.indices) { val d = abs(spineXs[k] + spineWs[k] / 2 - mid); if (d < bd) { bd = d; best = k } }
                libSel = best
            }
            return
        }
        // the grid: scrolling by finger never changes which game is selected (the controller's first press picks a game you can see)
        libFree = true
    }
    /** after a finger scroll: if the selected game is off screen, select the nearest one you can see (true if it changed) */
    private fun libPickVisible(): Boolean {
        val view = contentBottom() - contentTop() - libHeaderH()
        val r = rowIndexOf(libSel); if (r < 0) return false
        val row = lrows[r]
        if (row.y >= libYTarget - 1 && row.y + rh(row) <= libYTarget + view + 1) return false
        val vis = lrows.filter { it.header == null && it.y >= libYTarget - 1 && it.y + rh(it) <= libYTarget + view + 1 }
        val to = (if (row.y < libYTarget) vis.firstOrNull() else vis.lastOrNull()) ?: return false
        libSel = to.start + min(libSel - row.start, to.count - 1); rumble(Fx.DETENT)
        return true
    }

    private fun tap(x: Float, y: Float) {
        if (spineOn && menus.isEmpty() && picker == null) {
            if (spinePlayAt == 0L && spineCloseAt == 0L) spineOpen?.let { g ->
                if (customRect.contains(x, y)) { buzz(); if (visiting != null) openChallenges(g) else openCustomize(g) }
                else if (raceRect.contains(x, y)) { buzz(); openBoard(g) }
                else if (viewRect.contains(x, y)) { buzz(); toggleFree() }
                else if (openRect.contains(x, y)) { buzz(); toggleOpen() }
                else if (spineCover.contains(x, y)) { buzz(); shelfPlay(g) } else closeSpine()
            }
            return
        }
        worldView?.let { w ->
            if (menus.isEmpty()) {
                if (x > W - edge - 44 * u && y < 60 * u) { worldView = null; kick(); return }
                val cols = worldCols(); val cw = worldCw(); val rh = worldRowH()
                if (y >= worldTop() - 4 * u && y < H - worldFootH()) {
                    val col = ((x - edge) / (cw + 8 * u)).toInt(); val row = ((y - worldTop() + w.top) / rh).toInt()
                    val i = row * cols + col
                    if (x >= edge && col in 0 until cols && i in w.items.indices) { w.sel = i; w.follow = false; rumble(Fx.CLICK); worldInfo(w); kick() }
                }
                return
            }
        }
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
            if (p.icons && y < spTop() && abs(x - searchX()) < 26 * u) { buzz(); searchSettings(); return }
            if (x < spX0() - 6 * u) {
                val i = ((y - spTop()) / spCatPitch(p)).toInt()
                if (y >= spTop() && i in p.cats.indices) { p.cat = i; p.col = 0; p.sel = firstTile(p); p.top = 0f; p.topTarget = 0f; rumble(Fx.TICK); kick() }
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
            activate(it)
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
            if (Prefs.libShelf) shelfNav.firstOrNull { it.first.contains(x, y) }?.let { shelfStep(it.second); buzz(); return }
            if (Prefs.libShelf && Prefs.libSpines) spinePills.firstOrNull { it.first.contains(x, y) }?.let { libSel = it.second; clampLib(); buzz(); kick(); return }
            val i = libIndexAt(x, y) ?: return
            if (i == libSel) { buzz(); shelfPlay(lib[i]) } else { libSel = i; if (Prefs.libShelf && Prefs.libSpines) clampLib(); buzz(); kick() }
        }
    }

    private fun onLongPress(x: Float, y: Float) {
        picker?.let { p -> pickerIndexAt(p, x, y)?.let { i -> p.sel = i; rumble(Fx.CLICK); pickerAdjust() }; return }   // long-press a picture: adjust it
        if (menus.isNotEmpty() || setup || y < topH || achView != null || worldView != null || setPage != null || gamePage != null || trophy != null || story != null || gallery != null) return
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
        if (Prefs.libShelf && Prefs.libSpines) {
            // the spine whose middle is nearest your finger (they are thin)
            var best = -1; var bd = Float.MAX_VALUE
            for ((r, i) in spineRects) { if (y < r.top - 4 * u || y > r.bottom + 6 * u) continue; val d = abs(r.centerX() - x); if (d < bd && d <= r.width() / 2 + 2.5f * u) { bd = d; best = i } }
            return if (best >= 0) best else null
        }
        val cols = libCols(); val cw = libCardW(); val gap = libGap(); val x0 = libX0()
        if (x < x0) return null
        val col = ((x - x0) / (cw + gap)).toInt()
        if (col !in 0 until cols || x - x0 - col * (cw + gap) > cw) return null
        val cy = y - gy - 6 * u + libY + libStr
        val row = lrows.firstOrNull { it.header == null && cy >= it.y && cy < it.y + rh(it) } ?: return null
        return if (col < row.count) row.start + col else null
    }
}
