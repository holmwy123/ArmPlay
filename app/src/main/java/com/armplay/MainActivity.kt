package com.armplay

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object {
        const val EXTRA_FROM_HOME_BUTTON = "fromHomeButton"
        @Volatile var instance: MainActivity? = null          // the phone-as-remote screen talks to this one
        @Volatile var resumedAt = 0L          // the Home button checks this to tell whether the phone let ArmPlay open
        private const val REQ_FOLDER = 7
        private const val REQ_IMAGE = 8
        private const val REQ_PHONE = 9
        private const val REQ_NOTIFY = 10
        private const val REQ_PLACE = 11
        private const val REQ_BT = 12
        private const val REQ_DD = 13
        private const val REQ_DD_PICK = 14
        private const val REQ_BACKUP_OUT = 15
        private const val REQ_BACKUP_IN = 16
        private const val REQ_PAL = 17
    }

    lateinit var view: LauncherView
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private var lastScan = 0L
    private var cameByHome = false
    private var launchAt = 0L                   // when a game was last started (uptime)      // back via the Home button (the game is still open behind ArmPlay) or because the game closed

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        super.onCreate(savedInstanceState)
        Prefs.init(this); PalPass.dir = filesDir
        Art.init(this)
        if (Prefs.p.getInt("artFix", 0) < 6) { Art.retryMissing(); Art.redoConsoleCovers(); Prefs.p.edit().putInt("artFix", 6).apply() }   // console covers fetched again in the current style
        if (Prefs.p.getInt("artFix2", 0) < 1) { Art.redoAppSquares(); Prefs.p.edit().putInt("artFix2", 1).apply() }
        view = LauncherView(this)
        setContentView(view)
        showBoot()
        instance = this
        hideSystemBars()
        Art.onArt = { view.kick() }
        Races.listen(this) { msg -> main.post { android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show(); view.kick() } }          // (a race finished in the game: a challenge on that course gets the time)
        DiscordPresence.init(this)          // (Discord: connects again by itself if you linked it; does nothing otherwise)
        Retro.init(this); Retro.onChange = { view.kick() }
        Adb.init(this); Adb.onChange = { view.kick() }
        PalPass.onChange = { main.post { view.kick() } }; PalPass.sync(this)
        main.post { handlePalLink(intent) }
        Updates.init(this); Updates.onChange = { view.kick() }; Updates.say = { view.toast(it) }; Updates.checkIfDue(this, 3600_000L)
        // the controller's battery over Bluetooth (as the phone's settings show it) needs "Nearby devices": asked once
        if (!Bt.allowed(this) && !Prefs.p.getBoolean("askedBt", false)) {
            Prefs.p.edit().putBoolean("askedBt", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
        }
        // the network type (5G / 4G) next to the signal bars needs this; asked once, everything else works without it
        if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !Prefs.p.getBoolean("askedPhone", false)) {
            Prefs.p.edit().putBoolean("askedPhone", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.READ_PHONE_STATE), REQ_PHONE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PHONE || requestCode == REQ_BT) view.statusRestart()
        if (requestCode == REQ_PLACE) {
            val ok = grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
            Prefs.wherePlay = ok; view.toast(if (ok) "Where you play: on. It shows up in your recaps" else "Where you play stays off"); view.kick()
        }
        if (requestCode == REQ_PAL) {
            if (PalPass.allowed(this)) { PalPass.on = true; PalPass.sync(this); view.toast("PalPass is on") }
            else view.toast("PalPass needs the Nearby devices permission to find other players")
            view.kick()
        }
        if (requestCode == REQ_NOTIFY) { if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) setUpHelper()
            else view.toast("ArmPlay needs notifications for pairing: the code is typed into one") }
    }

    private fun hideSystemBars() {
        window.setDecorFitsSystemWindows(false)
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemBars() }

    override fun onResume() {
        super.onResume()
        resumedAt = android.os.SystemClock.uptimeMillis()
        main.postDelayed({ detectOpenGame() }, 1500); applyModes()
        PalPass.fast = true; PalPassService.instance?.restartScan()          // on screen: look for people more often
        Updates.checkIfDue(this)
        Cores.updateIfDue(this)          // ArmPlay's own emulators: a newer tested release, about once a day, in the background
        // back from a game: save the session (time played, battery, temperature, achievements).
        // Only one game is "playing": if you came back with the Home button it's still open behind ArmPlay;
        // if ArmPlay simply came back on its own, the game was closed.
        // (A game on the other screen keeps going while ArmPlay is open here: that one is checked separately.)
        // ArmPlay passing through the front while a game is still starting (some emulators open a screen, close it, then open
        // the game): that's not "back from the game", so the loading screen stays and nothing is ended
        val starting = !cameByHome && HomeButtonService.instance?.loading?.showing() == true && android.os.SystemClock.uptimeMillis() - launchAt < 20_000
        if (starting) { cameByHome = false; return }
        if (gameDisplay < 0) endSession(cameByHome) else main.postDelayed(tvCheck, 15_000)
        HomeButtonService.instance?.loading?.hide(true)
        cameByHome = false
        view.launchingDone()
        view.refresh()
        updateScreens()
        // the phone switched the Home-button helper off (app update, force-stop or memory cleaner): say so right away
        Adb.keepHelperOn(this)          // switched back on by itself if the phone turned it off (once the helper is set up)
        Adb.ensure { ok -> if (ok) Thread { CouchPads.clearIfIdle() }.start() }          // a virtual controller left behind makes games think one is plugged in
        if (homeButtonOn()) Prefs.p.edit().putBoolean("homeWanted", true).apply()
        else if (Prefs.p.getBoolean("homeWanted", false)) view.toast("Your phone turned the Home button off again. Settings > Controller > Home button setup")
        if (!hasStorage()) { view.showSetup(); return }
        if (System.currentTimeMillis() - lastScan > 15_000) rescan()
    }

    // ---------------------------------------------------------------- a second screen (TV / monitor / dual-screen handheld)
    private var present: SecondScreen? = null
    private var gameDisplay = -1                       // the game is open on the other screen (this id)
    private var bannerUp = false                       // the banner page is open on the main screen (ArmPlay on the second one)
    private val dl = object : android.hardware.display.DisplayManager.DisplayListener {
        // (a monitor often isn't fully set up when it's first announced: its size or state comes a moment later, so look again then too)
        override fun onDisplayAdded(id: Int) { main.post { updateScreens() }; main.postDelayed({ updateScreens() }, 800); main.postDelayed({ updateScreens() }, 2000) }
        override fun onDisplayRemoved(id: Int) { main.post { if (id == gameDisplay) gameDisplay = -1; updateScreens() } }
        override fun onDisplayChanged(id: Int) { main.post { updateScreens() } }
    }
    private fun myDisplay() = try { display?.displayId ?: 0 } catch (_: Exception) { 0 }
    fun otherScreen() = Screens.other(this, myDisplay())
    /** ArmPlay is on the big screen and the phone is its remote */
    fun remoteOn() = Prefs.remote && myDisplay() != android.view.Display.DEFAULT_DISPLAY
    fun remoteClosed() { bannerUp = false }
    fun myDisplayId() = myDisplay()
    /** Settings > Screens > Phone as remote */
    fun toggleRemote() {
        Prefs.remote = !Prefs.remote
        if (Prefs.remote) {
            if (myDisplay() == android.view.Display.DEFAULT_DISPLAY) { if (otherScreen() == null) view.toast("Connect a TV or second screen first") else moveToOtherScreen() }
            else { bannerUp = false; updateScreens() }
        } else {
            RemoteActivity.instance?.finish()
            bannerUp = false
            if (myDisplay() != android.view.Display.DEFAULT_DISPLAY) {          // bring ArmPlay back to the phone
                try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    android.app.ActivityOptions.makeBasic().setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY).toBundle()) } catch (_: Exception) {}
            } else updateScreens()
        }
        view.kick()
    }
    /** the banner of the selected game on the other screen (unless a game is on it) */
    fun updateScreens() {
        val d = otherScreen()
        val want = d != null && (Prefs.bannerScreen || Prefs.remote) && gameDisplay != d.displayId && !isFinishing
        if (!want || d == null) { present?.let { try { it.dismiss() } catch (_: Exception) {} }; present = null; return }
        if (d.displayId == android.view.Display.DEFAULT_DISPLAY) {
            // ArmPlay is on the second screen: the main screen gets the banner as its own page
            present?.let { try { it.dismiss() } catch (_: Exception) {} }; present = null
            if (bannerUp) return
            bannerUp = true
            try { startActivity(Intent(this, if (Prefs.remote) RemoteActivity::class.java else BannerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.ActivityOptions.makeBasic().setLaunchDisplayId(d.displayId).toBundle()) } catch (_: Exception) {}
            // opening it moved the controller's focus there: bring it back to ArmPlay
            val mine = myDisplay()
            main.postDelayed({
                try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    android.app.ActivityOptions.makeBasic().setLaunchDisplayId(mine).toBundle()) } catch (_: Exception) {}
            }, 400)
            return
        }
        if (present?.display?.displayId == d.displayId) return
        present?.let { try { it.dismiss() } catch (_: Exception) {} }
        present = try { SecondScreen(this, d).also { it.show() } } catch (_: Exception) { null }
        applyModes()
    }
    /** Settings > Screens: ArmPlay moves to the other screen (dual-screen handhelds: ArmPlay below, games above) */
    fun moveToOtherScreen() {
        val d = otherScreen() ?: run { view.toast("No second screen connected"); return }
        try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.ActivityOptions.makeBasic().setLaunchDisplayId(d.displayId).toBundle())
        } catch (_: Exception) { view.toast("Your phone won\u2019t let ArmPlay move to that screen") }
    }
    // a game on the other screen leaves ArmPlay open here, so ArmPlay checks now and then whether it has closed
    private val tvCheck = object : Runnable {
        override fun run() {
            val id = Sessions.liveId()
            if (gameDisplay < 0 || id == null) return
            val pkg = Prefs.p.getString("live:pkg", "") ?: ""
            val open = if (pkg.isEmpty()) null else if (pkg == PlayActivity.PKG) PlayActivity.alive(this@MainActivity) else Usage.stillOpen(this@MainActivity, pkg, Prefs.p.getLong("live:start", 0))
            if (open == false) { endSession(false); gameDisplay = -1; updateScreens(); view.refresh(); return }
            main.postDelayed(this, 15_000)
        }
    }
    private fun endSession(byHome: Boolean) {
        val id = Sessions.liveId() ?: return
        val g = view.gameById(id)
        val mins = Sessions.end(this, g, byHome) { view.kick() }
        if (g != null && mins > 0) { g.minutes += mins; Prefs.saveStats(g) }
        if (!byHome && Prefs.playing == id) Prefs.playing = ""
    }

    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    override fun onStart() {
        super.onStart()
        Art.resumed()          // art that couldn't be fetched while offline gets another go; what's on disk loads straight back
        try { getSystemService(android.hardware.display.DisplayManager::class.java)?.registerDisplayListener(dl, main) } catch (_: Exception) {}
    }

    override fun onStop() {
        super.onStop()
        try { getSystemService(android.hardware.display.DisplayManager::class.java)?.unregisterDisplayListener(dl) } catch (_: Exception) {}
        present?.let { try { it.dismiss() } catch (_: Exception) {} }; present = null
        // a game starting (or one already running): ArmPlay lets go of almost everything, so the game has the memory.
        // Just switching to another app keeps the art (Android asks for it back below if it's needed)
        if (Prefs.playing.isNotEmpty() || android.os.SystemClock.uptimeMillis() - launchAt < 20000) { Art.trim(); Retro.trim(); view.releaseCaches() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // only when Android is actually short of memory (not every time ArmPlay goes to the background: then all the art had to load again on return)
        // Android says memory is getting short (in the background, or even while on screen): everything ArmPlay can reload goes, at once
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            Art.trim(); Retro.trim(); view.releaseCaches()
        }
    }

    override fun onPause() {
        super.onPause()
        PalPass.fast = false; PalPassService.instance?.restartScan()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePalLink(intent)
        if (intent.getBooleanExtra(EXTRA_FROM_HOME_BUTTON, false) || intent.hasCategory(Intent.CATEGORY_HOME)) { cameByHome = true; view.homePressed() }
    }

    fun hasStorage() = Environment.isExternalStorageManager()

    fun askStorage() {
        try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
        catch (_: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }

    /** A game that was opened outside ArmPlay (or before it) and is still open behind it: with the helper, ArmPlay sees which Android game that is
        and shows "Playing" on it like any game it started. If several are open, the most recent one is shown. (Emulator games can't be told apart.) */
    private fun detectOpenGame() {
        if (!Adb.ready() || isFinishing) return
        val detected = Prefs.p.getBoolean("playingDetected", false)
        if (Prefs.playing.isNotEmpty() && !detected) {
            // ArmPlay started it itself, so it knows it's playing: but the emulator may have been closed since without ArmPlay seeing
            // (swiped away from Recents, crashed, closed from its own menu). If that app isn't open any more, it isn't "playing".
            val pk = Prefs.p.getString("playingPkg", "") ?: ""
            if (pk.isEmpty() || android.os.SystemClock.uptimeMillis() - launchAt < 40_000) return
            if (pk == PlayActivity.PKG) {          // ArmPlay's own game: it says when it's open
                if (!PlayActivity.alive(this)) { if (Sessions.liveId() == Prefs.playing) endSession(false); DiscordPresence.closed(); Prefs.playing = ""; Prefs.p.edit().putString("playingPkg", "").apply(); view.refresh() }
                return
            }
            Thread {
                if (displayOfPkg(pk) == -2) main.post {
                    if (Sessions.liveId() == Prefs.playing) endSession(false)
                    DiscordPresence.closed()
                    Prefs.playing = ""; Prefs.p.edit().putString("playingPkg", "").apply(); view.refresh()
                }
            }.start()
            return
        }
        Thread {
            val dump = Adb.exec("dumpsys activity activities", 6000) ?: return@Thread
            val re = Regex("ActivityRecord\\{\\S+ u\\d+ ([\\w.]+)/")
            val order = LinkedHashSet<String>()                           // top-most (most recent) first
            for (l in dump.lineSequence()) if (l.contains("ActivityRecord{")) re.find(l)?.let { order.add(it.groupValues[1]) }
            order.remove(packageName)
            val games = view.remoteGames().filter { it.system == "android" && it.pkg != null }
            val found = order.firstNotNullOfOrNull { pk -> games.firstOrNull { it.pkg == pk } }
            main.post {
                if (found != null && Prefs.playing != found.id && (Prefs.playing.isEmpty() || detected)) {
                    Prefs.playing = found.id; Prefs.p.edit().putString("playingPkg", found.pkg ?: "").putBoolean("playingDetected", true).apply(); view.refresh()
                } else if (found == null && detected && Prefs.playing.isNotEmpty()) {
                    Prefs.playing = ""; Prefs.p.edit().putString("playingPkg", "").putBoolean("playingDetected", false).apply(); view.refresh()
                }
            }
        }.start()
    }

    // the start-up screen: ArmPlay's logo drawing itself in (an animated vector, which Android plays on its own drawing thread, so it's
    // smooth even while the first screen is being got ready) and the name rising in under it. Faded away when Home is ready (bootDone)
    private var bootOverlay: android.view.View? = null
    private fun showBoot() {
        val d = resources.displayMetrics.density
        val o = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK); isClickable = true }
        val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL }
        val iv = android.widget.ImageView(this).apply { setImageResource(R.drawable.boot_anim) }
        // big: the logo itself is about 45% of this square, so it's ~140 dp wide on a phone (smaller screens get a little less)
        val dm = resources.displayMetrics; val shortSide = kotlin.math.min(dm.widthPixels, dm.heightPixels) / d
        val v = kotlin.math.min(310f, shortSide * 0.85f)
        col.addView(iv, android.widget.LinearLayout.LayoutParams((v * d).toInt(), (v * d).toInt()))
        val logoW = v * 0.82f * 60f / 108f; val logoH = v * 0.82f * 34.8f / 108f
        val tv = android.widget.TextView(this).apply {
            // the same lettering as the name next to the logo at the top left of Home: plain bold sans-serif, white, no extra spacing
            text = "ArmPlay"; setTextColor(android.graphics.Color.WHITE)
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, logoW * 0.34f); includeFontPadding = false
            alpha = 0f; translationY = 10 * d
        }
        col.addView(tv, android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = (-((v - logoH) / 2 - logoW * 0.16f) * d).toInt() })
        o.addView(col, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
        addContentView(o, android.view.ViewGroup.LayoutParams(-1, -1))
        bootOverlay = o
        (iv.drawable as? android.graphics.drawable.Animatable)?.start()
        tv.animate().alpha(1f).translationY(0f).setStartDelay(90).setDuration(380).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }
    /** Home is ready: the start-up screen fades away */
    fun bootDone() {
        val o = bootOverlay ?: return; bootOverlay = null
        o.animate().alpha(0f).setDuration(260).withEndAction { (o.parent as? android.view.ViewGroup)?.removeView(o) }.start()
    }

    fun rescan() {
        lastScan = System.currentTimeMillis()
        bg.execute {
            val list = Scanner.scan(this)
            Usage.applyToApps(this, list)           // Android games: play time from the phone's own records (if allowed)
            PalPass.updateLibrary(list)
            Thread { RomId.refresh(this, list) }.start()          // which ROMs these really are (for the party's Link row), in the background
            main.post { view.setGames(list) }
        }
    }

    fun play(g: Game) {
        // the game that's still open behind ArmPlay: bring it back as it was (not started again)
        val openPkg = Prefs.p.getString("playingPkg", "") ?: ""
        val resume = g.id == Prefs.playing && openPkg.isNotEmpty()
        val i = if (resume && openPkg == PlayActivity.PKG) Intent(this, PlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)          // ArmPlay's own game: back to it
                else if (resume) packageManager.getLaunchIntentForPackage(openPkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                else Launch.intentFor(this, g)
        if (i == null) {
            val sys = Systems.byId(g.system)
            val want = sys?.emulators?.firstOrNull()?.name ?: "an emulator"
            view.toast("Install $want to play ${sys?.name ?: ""} games".replace("  ", " "))
            return
        }
        val emu = if (g.system == "android") null else Launch.emulatorFor(this, g)
        if (emu != null && !emu.perGame) view.toast("${emu.name} can't be told which game to open, so it opens to its own game list")
        g.lastPlayed = System.currentTimeMillis(); Prefs.saveStats(g)
        if (g.system == "pc") Prefs.p.edit().putLong("pcLaunchAt", System.currentTimeMillis()).apply()   // the Home-button helper shows the rumble reminder
        // a second screen: the game opens there (ArmPlay stays here, its banner steps aside)
        if (gameDisplay >= 0) { endSession(false); gameDisplay = -1 }
        val builtin = Emus.isBuiltin(emu) || (resume && openPkg == PlayActivity.PKG)
        // a DS / 3DS game in ArmPlay's own emulator with two screens: it opens on the PHONE (the touch screen stays in your hands) and puts
        // the top screen on the TV itself. Opened on the TV instead, it tried to put its top screen on the screen it was already on, so nothing showed
        val dsPair = builtin && (g.system == "ds" || g.system == "3ds") && Prefs.p.getBoolean("dualScreen", true)
        val other = if (Prefs.gamesOnOther && !remoteOn() && !dsPair) otherScreen() else null          // (phone as remote: ArmPlay is on the big screen already, so games open here)
        val pkg = if (builtin) PlayActivity.PKG else i.component?.packageName ?: i.`package` ?: g.pkg
        Sessions.begin(this, g, pkg, other?.displayId ?: myDisplay())
        // starting a different game in the same app (DroidDeck, GameNative...): close the one that's open first, so the app
        // isn't "busy" with it. Needs the wireless-debugging helper; otherwise the app is told to start fresh.
        val busy = !resume && Prefs.playing.isNotEmpty() && Prefs.playing != g.id && openPkg == pkg && pkg != null
        if (busy) {
            if (Adb.ready()) Adb.closeApp(this, pkg)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        Prefs.playing = g.id                    // the one game playing now (any other one stops being "playing")
        Prefs.p.edit().putString("playingPkg", pkg ?: "").putBoolean("playingDetected", false).apply()
        view.launching(g, if (resume) null else emu?.name)
        launchAt = android.os.SystemClock.uptimeMillis()
        val launchNow = Runnable {
            try {
                // ArmPlay's loading screen covers the emulator starting up (needs the Home button helper)
                if (builtin) i.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)          // ArmPlay's own game: no window-opening animation, the loading screen covers the start
                HomeButtonService.instance?.loading?.show(g.name, if (builtin) "Starting\u2026" else if (emu != null) "Starting in ${emu.name}\u2026" else "Starting\u2026",
                    Art.heroCached(g) ?: Art.cover(g), pkg, other?.displayId ?: myDisplay(),
                    if (emu?.id == Emus.DROIDDECK.id && !resume) Prefs.ddLoadSecs * 1000L else 0L)
                if (other != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val opts = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(other.displayId)
                    var placed = true
                    try { startActivity(i, opts.toBundle()) }
                    catch (_: SecurityException) {
                        // this phone refuses apps on that screen: the wireless-debugging helper is allowed to put them there
                        placed = Adb.ready() && startOnDisplay(i, other.displayId)
                        if (!placed) { startActivity(i); view.toast("This phone won\u2019t open games on the other screen (Settings > Screens > Allow games on it)") }
                    }
                    if (placed) {
                        gameDisplay = other.displayId; updateScreens(); main.postDelayed(tvCheck, 20_000)
                        main.postDelayed({ view.launchingDone() }, 1200)       // ArmPlay stays open here
                        if (pkg != null && !builtin) checkOnDisplay(pkg, i, other.displayId)
                    }
                } else startActivity(i)
            }
            catch (e: Exception) {
                HomeButtonService.instance?.loading?.hide(false)
                Prefs.p.edit().remove("live:id").apply(); if (Prefs.playing == g.id) Prefs.playing = ""
                view.launchingDone()
                view.toast("Couldn't open ${emu?.name ?: g.name}. Is it set up with your ROMs folder?")
            }
        }
        val wait = if (busy && Adb.ready()) 900L else 260L
        // Eden only applies DLC and updates from its "external content" folders when it was already open (a known Eden issue with front ends),
        // so Eden is opened first, given a moment, and then the game is started in it
        val warm = emu?.id == Emus.EDEN.id && !resume && pkg != null && Prefs.p.getBoolean("edenWarm", false)
        if (warm) {
            main.postDelayed({
                try {
                    HomeButtonService.instance?.loading?.show(g.name, "Starting in ${emu?.name}\u2026", Art.heroCached(g) ?: Art.cover(g), pkg, other?.displayId ?: myDisplay(), 0L)
                    packageManager.getLaunchIntentForPackage(pkg!!)?.let { pi ->
                        pi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (other != null) try { startActivity(pi, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(other.displayId).toBundle()) } catch (_: Exception) { startActivity(pi) }
                        else startActivity(pi)
                    }
                } catch (_: Exception) {}
            }, wait)
            main.postDelayed(launchNow, wait + 2600)
        } else main.postDelayed(launchNow, wait)
    }

    /** opens the game on a screen with the helper (`am start --display`), which phones allow even where an app\u2019s own request is refused */
    private fun startOnDisplay(i: Intent, display: Int): Boolean {
        if (!Adb.ready()) return false
        val uri = i.toUri(Intent.URI_INTENT_SCHEME).replace("'", "'\\''")
        Thread { Adb.exec("am start --display $display -f 0x10000000 '$uri'", 5000) }.start()
        return true
    }

    /** which screen the package's top screen is on (-2: not open at all, -1: couldn't tell) */
    private fun displayOfPkg(pkg: String): Int {
        val dump = Adb.exec("dumpsys activity activities", 6000) ?: return -1
        var disp = -1
        val head = Regex("^\\s*Display #(\\d+)")
        for (line in dump.lineSequence()) {
            val m = head.find(line)
            if (m != null) { disp = m.groupValues[1].toInt(); continue }
            if (line.contains("ActivityRecord{") && line.contains(" $pkg/")) return disp
        }
        return -2
    }

    // ---------------------------------------------------------------- Settings > Screens > Display
    /** the phone's own screen and any real external screen */
    fun displayList(): List<android.view.Display> = try {
        (getSystemService(android.hardware.display.DisplayManager::class.java)?.displays ?: emptyArray()).filter {
            it.displayId == android.view.Display.DEFAULT_DISPLAY || Screens.usable(it)
        }
    } catch (_: Exception) { emptyList() }
    fun modeLabel(m: android.view.Display.Mode) = "${m.physicalWidth}\u00D7${m.physicalHeight} \u00B7 ${Math.round(m.refreshRate)} Hz"
    fun nowMode(d: android.view.Display): String = modeLabel(d.mode)
    fun chosenMode(d: android.view.Display): Int = Prefs.p.getInt("dispMode:${d.displayId}", 0)
    /** the mode ArmPlay asks for on that screen (0 = automatic). Android may still hold a screen lower while it is sending video out. */
    fun chooseMode(d: android.view.Display, modeId: Int) {
        Prefs.p.edit().putInt("dispMode:${d.displayId}", modeId).apply(); applyModes()
    }
    fun applyModes() {
        fun set(w: android.view.Window?, id: Int) { if (w == null) return; try { w.attributes = w.attributes.apply { preferredDisplayModeId = id } } catch (_: Exception) {} }
        set(window, Prefs.p.getInt("dispMode:${myDisplay()}", 0))
        present?.let { pr -> pr.display?.let { set(pr.window, Prefs.p.getInt("dispMode:${it.displayId}", 0)) } }
    }
    /** keep the phone's screen at its top refresh rate everywhere (not only inside ArmPlay): needs the helper once, which allows ArmPlay to write the setting */
    fun holdTopRefresh(on: Boolean) {
        val top = displayList().firstOrNull { it.displayId == android.view.Display.DEFAULT_DISPLAY }?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 60f
        try {
            if (Settings.System.canWrite(this)) {
                Settings.System.putFloat(contentResolver, "min_refresh_rate", if (on) top else 0f)
                Settings.System.putFloat(contentResolver, "peak_refresh_rate", if (on) top else 0f)
                Prefs.p.edit().putBoolean("holdRefresh", on).apply()
                view.toast(if (on) "Phone screen held at ${Math.round(top)} Hz" else "Refresh rate back to automatic")
            } else { Adb.ensure { view.toast("Connect the helper (Settings > Phone), then try again") } }
        } catch (_: Exception) { view.toast("This phone won\u2019t let ArmPlay change that") }
    }

    /** a moment after the game opens on the other screen: if the phone quietly put it on this screen instead, the helper moves it;
        if it never opened there at all, the banner comes back (instead of the screen being left empty and mirroring) */
    private fun checkOnDisplay(pkg: String, i: Intent, display: Int) {
        if (!Adb.ready()) return
        main.postDelayed({
            Thread {
                var at = displayOfPkg(pkg)
                if (at == -1) return@Thread
                if (at != display) {
                    main.post { view.toast(if (at >= 0) "The phone put the game on this screen: moving it" else "Trying again on the other screen\u2026") }
                    startOnDisplay(i, display)
                    Thread.sleep(3500)
                    at = displayOfPkg(pkg)
                }
                if (at != display && at != -1) main.post {
                    // it will not open there: ArmPlay shows the banner again and says so
                    if (gameDisplay == display) { gameDisplay = -1; updateScreens() }
                    view.toast("This screen won\u2019t run games (Settings > Screens > Allow games on it, then replug it)")
                }
            }.start()
        }, 2500)
    }

    /** Settings > Screens > Allow games on it: tells Android that apps may open on external screens (the usual "desktop mode" switches). Replug the screen after. */
    fun allowGamesOnOther() {
        if (!Adb.ready()) { view.toast("Needs the wireless-debugging helper connected (Settings > Phone)"); return }
        Thread {
            Adb.exec("settings put global force_resizable_activities 1; settings put global enable_freeform_support 1; settings put global force_desktop_mode_on_external_displays 1", 5000)
            main.post { view.toast("Done. Unplug the screen and plug it back in, then try a game") }
        }.start()
    }

    /** one game at a time: close the open one, then start the new one */
    fun switchTo(open: Game, g: Game) {
        val pkg = Prefs.p.getString("playingPkg", "") ?: ""
        if ((Adb.ready() || pkg == PlayActivity.PKG) && pkg.isNotEmpty()) {
            view.toast("Closing ${open.name}\u2026")
            Adb.closeApp(this, pkg) { Prefs.playing = ""; Prefs.p.edit().putString("playingPkg", "").apply(); view.refresh(); main.postDelayed({ play(g) }, 400) }
        } else { closeGame(open) }
    }

    /** close the game that's open behind ArmPlay: with the helper it's closed for you; otherwise its App info opens (Force stop) */
    fun closeGame(g: Game) {
        val pkg = Prefs.p.getString("playingPkg", "") ?: ""
        if (g.id != Prefs.playing || pkg.isEmpty()) return
        if (Adb.ready() || pkg == PlayActivity.PKG) Adb.closeApp(this, pkg) { Prefs.playing = ""; view.refresh(); view.toast("Closed ${g.name}") }
        else {
            Prefs.playing = ""; view.refresh()
            view.toast("Tap Force stop to close it (the wireless-debugging helper closes games for you)")
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))) } catch (_: Exception) {}
        }
    }

    // ---------- PalPass friends ----------
    /** someone\u2019s PalPass code, scanned with a camera app, opened ArmPlay */
    private fun handlePalLink(i: Intent?) {
        val d = i?.data ?: return
        if (d.scheme != "armplay" || d.host != "pal") return
        i?.data = null                                               // (only once)
        val f = PalFriends.parse(d)
        if (f == null) { view.toast("That isn\u2019t a PalPass code that works here"); return }
        val (key, name) = f
        if (PalFriends.has(PalFriends.kidOf(key))) { view.toast("$name is already your PalPass friend"); return }
        AlertDialog.Builder(this).setTitle("Add $name on PalPass?")
            .setMessage("You will see when they are nearby. Next, let them scan YOUR code too: it only works once you have both added each other." +
                if (PalPass.on) "" else "\n\nPalPass is off right now: turn it on in Settings to see friends nearby.")
            .setPositiveButton("Add") { _, _ ->
                if (PalFriends.add(key, name)) { view.toast("Added $name"); showMyCode() } else view.toast("That code can\u2019t be used")
            }.setNegativeButton("Cancel", null).show()
    }

    /** my QR code: a friend scans it with their camera app */
    fun showMyCode() {
        val px = (minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 0.62f).toInt().coerceAtLeast(300)
        val bm = PalFriends.qr(PalFriends.link(), px) ?: run { view.toast("Couldn\u2019t make the code"); return }
        val img = android.widget.ImageView(this); img.setImageBitmap(bm); img.setBackgroundColor(android.graphics.Color.WHITE)
        val box = FrameLayout(this); val pad = (12 * resources.displayMetrics.density).toInt(); box.setPadding(pad, pad, pad, 0); box.addView(img)
        AlertDialog.Builder(this).setTitle("Your PalPass code")
            .setMessage("Your friend scans this with their phone\u2019s camera and opens it in ArmPlay. Then you scan theirs.")
            .setView(box).setPositiveButton("Done", null).show()
    }

    // ---------- PalPass ----------
    fun togglePalPass() {
        if (PalPass.on) { PalPass.on = false; PalPass.sync(this); view.toast("PalPass is off"); view.kick(); return }
        if (android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.isEnabled != true) { view.toast("Turn Bluetooth on first"); return }
        val need = PalPass.needed().toMutableList()
        if (PalPass.allowed(this)) { PalPass.on = true; PalPass.sync(this); view.toast("PalPass is on"); view.kick() }
        else requestPermissions(need.toTypedArray(), REQ_PAL)
    }

    // ---------- small helpers the screen asks for ----------
    fun askText(title: String, hint: String, initial: String, password: Boolean = false, done: (String) -> Unit) {
        val e = EditText(this)
        e.hint = hint; e.setText(initial); e.setSingleLine()
        if (password) e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this); box.setPadding(pad, pad / 2, pad, 0); box.addView(e)
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> done(e.text.toString()) }
            .setNegativeButton("Cancel", null).show()
        e.requestFocus()
    }

    private var pickingData = false
    fun pickDataFolder() { pickingData = true; val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE); try { startActivityForResult(i, REQ_FOLDER) } catch (_: Exception) { pickingData = false; view.toast("No folder picker on this phone") } }
    fun pickFolder() {
        pickingData = false
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        try { startActivityForResult(i, REQ_FOLDER) } catch (_: Exception) { view.toast("No folder picker on this phone") }
    }

    /** Options > "Cover / Background from your photos": pick a picture, then crop it in ArmPlay */
    private var pickFor: Pair<Game, Int>? = null
    fun pickImage(g: Game, kind: Int) {
        pickFor = g to kind
        val i = if (android.os.Build.VERSION.SDK_INT >= 33) Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
                else Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        try { startActivityForResult(i, REQ_IMAGE) }
        catch (_: Exception) {
            try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), REQ_IMAGE) }
            catch (_: Exception) { view.toast("No photo picker on this phone") }
        }
    }
    /** the current cover / background, into the move / zoom editor. If you cropped it before, the whole original
        picture opens again with the frame where you left it, so you can move further or zoom back out */
    fun adjustArt(g: Game, kind: Int) {
        bg.execute {
            val orig = Art.origFile(g, kind)
            val f = orig ?: Art.currentFile(g, kind)
            val bm = try { f?.readBytes()?.let { decodeBounded(it) } } catch (_: Throwable) { null }
            val params = if (orig != null) Art.cropParams(g, kind) else null
            main.post {
                if (bm != null) view.showCrop(g, kind, bm, params, orig != null)
                else view.toast(if (kind == 0) "No cover to adjust yet" else "No background to adjust yet")
            }
        }
    }
    /** a picture from the picker (online), into the move / zoom editor before it's used */
    fun adjustUrl(g: Game, kind: Int, url: String) {
        view.toast("Getting that picture\u2026")
        bg.execute {
            val bm = try { Art.download(url)?.let { decodeBounded(it) } } catch (_: Throwable) { null }
            main.post { if (bm != null) view.showCrop(g, kind, bm) else view.toast("Couldn\u2019t download that one") }
        }
    }
    private fun decodeBounded(b: ByteArray): android.graphics.Bitmap? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size, o)
        if (o.outWidth <= 0) return null
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 2048) s *= 2
        return android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = s })
    }

    /** a picture from the phone, at most 2048 px on its long side, the right way up */
    private fun loadPicked(uri: Uri): android.graphics.Bitmap? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 2048) s *= 2
        val bm = contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = s })
        } ?: return null
        val rot = try {
            contentResolver.openInputStream(uri)?.use {
                when (android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Exception) { 0f }
        if (rot == 0f) return bm
        val m = android.graphics.Matrix().apply { postRotate(rot) }
        return android.graphics.Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, m, true).also { if (it !== bm) bm.recycle() }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_IMAGE) {
            val pf = pickFor; pickFor = null
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null || pf == null) return
            bg.execute {
                val bm = try { loadPicked(uri) } catch (_: Throwable) { null }
                main.post {
                    if (bm == null) view.toast("Couldn\u2019t open that picture")
                    else if (pf.second == 2) { if (Art.setMySpine(pf.first, bm)) view.toast("Spine set") else view.toast("Couldn\u2019t save that spine") }      // a spine: used as it is, no cropping
                    else view.showCrop(pf.first, pf.second, bm)
                }
            }
            return
        }
        if (requestCode == REQ_BACKUP_OUT || requestCode == REQ_BACKUP_IN) {
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) return
            val out = requestCode == REQ_BACKUP_OUT
            view.toast(if (out) "Saving your backup\u2026" else "Restoring\u2026")
            bg.execute {
                var msg: String; var restart = false
                try {
                    if (out) {
                        val n = contentResolver.openOutputStream(uri)!!.use { Backup.export(this, it) }
                        msg = "Backup saved: your settings and $n pictures"
                    } else {
                        val n = contentResolver.openInputStream(uri)!!.use { Backup.import(this, it) }
                        if (n < 0) msg = "That isn\u2019t an ArmPlay backup" else { msg = "Restored $n settings. ArmPlay closes now: open it again"; restart = true }
                    }
                } catch (e: Exception) { msg = "Couldn\u2019t " + (if (out) "save" else "restore") + " the backup: " + (e.message ?: "try again") }
                main.post {
                    view.toast(msg)
                    if (restart) main.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 1800)   // starts fresh, reading everything restored
                }
            }
            return
        }
        if (requestCode == REQ_DD_PICK) {
            if (resultCode != RESULT_OK || data == null) return
            @Suppress("DEPRECATION") val sc = data.getParcelableExtra<Intent>(Intent.EXTRA_SHORTCUT_INTENT)
            val link = sc?.data ?: data.data
            val id = link?.pathSegments?.lastOrNull() ?: link?.lastPathSegment
            val name = data.getStringExtra(Intent.EXTRA_SHORTCUT_NAME) ?: sc?.getStringExtra(Intent.EXTRA_SHORTCUT_NAME)
            if (id.isNullOrBlank()) { view.toast("DroidDeck didn\u2019t say which game that was"); return }
            if (!DroidDeck.addPicked(id, name ?: "DroidDeck game $id")) { view.toast("${name ?: "That"} is a tool DroidDeck runs games with, not a game"); return }
            view.toast("Added ${name ?: "the game"}"); rescan(); return
        }
        if (requestCode == REQ_DD) {
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) return
            if (uri.authority != DroidDeck.AUTHORITY) { view.toast("That wasn\u2019t DroidDeck: pick DroidDeck in the side menu"); return }
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            Prefs.p.edit().putString("ddTree", uri.toString()).apply()
            view.toast("Reading DroidDeck\u2019s games\u2026"); rescan(); return
        }
        if (requestCode != REQ_FOLDER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val doc = DocumentsContract.getTreeDocumentId(uri)          // "primary:ROMs" / "1234-5678:Games/ROMs"
        val vol = doc.substringBefore(':'); val rel = doc.substringAfter(':', "")
        val base = if (vol == "primary") Environment.getExternalStorageDirectory().absolutePath else "/storage/$vol"
        val chosen = if (rel.isEmpty()) base else "$base/$rel"
        if (pickingData) { pickingData = false; Prefs.dataDir = chosen; view.toast("Game data folder: $chosen"); view.kick(); return }
        Prefs.romDir = chosen
        view.toast("Games folder: ${Prefs.romDir}")
        rescan()
    }

    fun searchSteam(term: String) {
        bg.execute {
            val found = ArrayList<Pair<Int, String>>()
            try {
                val url = "https://store.steampowered.com/api/storesearch/?cc=us&l=english&term=" + java.net.URLEncoder.encode(term, "UTF-8")
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 10000
                val js = JSONObject(c.inputStream.use { String(it.readBytes()) })
                val items = js.optJSONArray("items")
                if (items != null) for (k in 0 until items.length()) { val o = items.getJSONObject(k); found.add(o.getInt("id") to o.getString("name")) }
            } catch (_: Exception) { }
            main.post {
                if (found.isEmpty()) { view.toast("Nothing found for \"$term\""); return@post }
                view.showList("Add Steam Game", found.map { it.second to "Steam • opens in GameNative" }) { k ->
                    val (id, name) = found[k]
                    Prefs.addEntry(JSONObject().put("type", "steam").put("appid", id).put("name", name).put("id", "steam:$id"))
                    view.toast("Added $name"); rescan()
                }
            }
        }
    }

    fun openPicker(g: Game, kind: Int) {
        view.toast("Finding pictures\u2026")
        if (kind != 2) {
            // covers and backgrounds: the picker opens as soon as the first place answers, and the rest slot in as they come
            var shown = false
            Art.optionsLive(g, kind, { rank, opts -> main.post {
                if (!shown) { shown = true; view.showPicker(g, kind, opts, rank) } else view.addPickerOptions(g, kind, rank, opts)
            } }) { main.post { if (!shown) view.toast(if (Prefs.sgdbKey.isEmpty()) "Nothing found. A SteamGridDB key in Settings finds many more" else "No pictures found for ${g.name}") } }
            return
        }
        bg.execute {
            val opts = try { Art.spineOptions(g) } catch (_: Exception) { emptyList() }
            main.post {
                if (opts.isEmpty()) view.toast(if (Prefs.sgdbKey.isEmpty()) "Nothing found. A SteamGridDB key in Settings finds many more" else "No pictures found for ${g.name}")
                else view.showPicker(g, kind, opts)
            }
        }
    }

    fun findArt(g: Game, term: String) {
        bg.execute {
            val found = try { Art.search(g, term) } catch (_: Exception) { emptyList() }
            main.post {
                if (found.isEmpty()) {
                    view.toast(if (Prefs.sgdbKey.isEmpty()) "Nothing found. Adding a SteamGridDB key in Settings finds far more" else "Nothing found for \"$term\"")
                    return@post
                }
                view.showList("Pick the right game", found.map { it.label to it.sub }) { k ->
                    Art.choose(g, found[k]); view.toast("Getting art for ${found[k].label}…"); view.kick()
                }
            }
        }
    }

    fun pickApp() {
        bg.execute {
            val pm = packageManager
            val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .filter { it.first != packageName }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
            main.post {
                view.showList("Add an Android App", apps.map { it.second to it.first }) { k ->
                    val (pkg, name) = apps[k]
                    Prefs.addEntry(JSONObject().put("type", "app").put("pkg", pkg).put("name", name).put("id", "app:$pkg"))
                    Prefs.setRemoved("app:$pkg", null)
                    view.toast("Added $name"); rescan()
                }
            }
        }
    }

    fun homeButtonOn(): Boolean {
        val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return on.contains("$packageName/") && on.contains("HomeButtonService")
    }
    /** Xiaomi/HyperOS asks every time one app opens another unless ArmPlay is allowed to; this jumps to that page */
    fun openAppPermissions() {
        val tries = listOf(
            Intent("miui.intent.action.APP_PERM_EDITOR").setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity").putExtra("extra_pkgname", packageName),
            Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", packageName),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (i in tries) try { startActivity(i); return } catch (_: Exception) {}
    }
    /** Xiaomi / HyperOS: let ArmPlay keep running in the background (otherwise it closes the Home-button helper) */
    fun openAutostart() {
        val tries = listOf(
            Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (i in tries) try { startActivity(i); return } catch (_: Exception) {}
    }
    fun openBattery() {
        try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) {} }
    }
    /** Settings > Phone > Wireless debugging helper: pair once (the code goes into a notification), then it connects by itself */
    fun setUpHelper() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY); return
        }
        val devOn = try { Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1 } catch (_: Exception) { false }
        if (!devOn) {
            view.toast("First turn on Developer options: tap the build / OS version number 7 times in About phone")
            try { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) } catch (_: Exception) {}
            return
        }
        Adb.startPairing(this)
        view.toast("Wireless debugging: turn it on, tap \u201CPair device with pairing code\u201D, type the code in ArmPlay\u2019s notification")
        val i = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") })
        try { startActivity(i) } catch (_: Exception) {}
    }
    /** Settings > Where you play: on asks for rough location (approximate is enough); off just stops noting it */
    fun toggleWherePlay() {
        if (Prefs.wherePlay) { Prefs.wherePlay = false; view.kick(); return }
        if (Places.allowed(this)) { Prefs.wherePlay = true; view.kick(); return }
        requestPermissions(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION), REQ_PLACE)
    }
    fun notesAllowed(): Boolean = (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains("$packageName/")
    /** Settings > Mini notifications: needs Notification access the first time; after that it's an on / off */
    fun toggleMiniNotes() {
        if (!notesAllowed()) { Prefs.miniNotes = true; view.toast("Allow ArmPlay here, then come back"); try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Exception) {}; return }
        Prefs.miniNotes = !Prefs.miniNotes; view.kick()
    }
    /** ArmPlay's own memory use right now (MB) */
    fun memoryMb(): Int? = try {
        val am = getSystemService(android.app.ActivityManager::class.java)
        am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid())).firstOrNull()?.totalPss?.div(1024)
    } catch (_: Exception) { null }
    /** Settings > Library > DroidDeck games: the file picker opens on DroidDeck's folder; "Use this folder" lets ArmPlay read its library */
    fun connectDroidDeck() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildRootUri(DroidDeck.AUTHORITY, "app"))
        view.toast("Pick DroidDeck, then tap \u201CUse this folder\u201D")
        try { startActivityForResult(i, REQ_DD) } catch (_: Exception) { view.toast("No folder picker on this phone") }
    }
    /** Settings > Library > Add a DroidDeck game: DroidDeck\u2019s own game list opens; tap a game and it comes into ArmPlay */
    /** Settings > Phone > Back up / Restore: one zip with your settings, history and art */
    fun exportBackup() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
            .putExtra(Intent.EXTRA_TITLE, "ArmPlay-backup.zip")
        try { startActivityForResult(i, REQ_BACKUP_OUT) } catch (_: Exception) { view.toast("No file picker on this phone") }
    }
    fun importBackup() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try { startActivityForResult(i, REQ_BACKUP_IN) } catch (_: Exception) { view.toast("No file picker on this phone") }
    }
    /** Settings > Phone > Support: opens the Ko-fi page in the browser, only when tapped (nothing in ArmPlay ever asks for it) */
    fun openKofi() {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://ko-fi.com/holmwy")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { view.toast("ko-fi.com/holmwy") }
    }
    fun pickDroidDeckGame() {
        val i = Intent(Intent.ACTION_CREATE_SHORTCUT).setPackage("com.droiddeck.launcher")
        view.toast("Tap a game in DroidDeck")
        try { startActivityForResult(i, REQ_DD_PICK) } catch (_: Exception) { view.toast("This version of DroidDeck can\u2019t pick games") }
    }
    fun openUsageAccess() {
        try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName"))) }
        catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (_: Exception) {} }
    }
    fun openAccessibility() = try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
    fun openHomeSettings() = try { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) } catch (_: Exception) { view.toast("Set it in Settings > Apps > Default apps") }
    fun isDefaultHome(): Boolean {
        val r = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        return r?.activityInfo?.packageName == packageName
    }

    // ---------- input: controller keys + sticks go to the screen ----------
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (view.onPadKey(event)) return true
        return super.dispatchKeyEvent(event)
    }
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (view.onPadMotion(ev)) return true
        return super.dispatchGenericMotionEvent(ev)
    }
    @Deprecated("Activity API")
    override fun onBackPressed() { if (!view.back() && !isDefaultHome()) @Suppress("DEPRECATION") super.onBackPressed() }
}
