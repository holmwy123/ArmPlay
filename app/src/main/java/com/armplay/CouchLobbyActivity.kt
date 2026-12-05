package com.armplay

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The party screen: start or end the party, see who is in it, and show the two codes new players scan
 * (1: join the private Wi-Fi, 2: open the party). The party itself lives in [CouchService], so you can leave this
 * screen and open any game: everyone stays connected.
 */
class CouchLobbyActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private var d = 1f
    private lateinit var status: TextView
    private lateinit var intro: TextView
    private lateinit var toggle: Button
    private lateinit var mode: Button
    private var padOpened = false
    /** a real controller on this phone (Bluetooth or USB, not the party's own virtual ones): that's Player 1, so no on-screen one is needed */
    private fun realPad() = android.view.InputDevice.getDeviceIds().any { id -> android.view.InputDevice.getDevice(id)?.let { d ->
        !d.isVirtual && (d.sources and android.view.InputDevice.SOURCE_GAMEPAD) == android.view.InputDevice.SOURCE_GAMEPAD && !d.name.startsWith("ArmPlay Player") && (android.os.Build.VERSION.SDK_INT < 29 || d.isExternal) } == true }
    private fun tvScreen() = try { getSystemService(android.hardware.display.DisplayManager::class.java).displays.any { Screens.usable(it) } } catch (_: Exception) { false }
    private lateinit var share: Button
    private lateinit var invite: Button
    private lateinit var playersBox: LinearLayout
    private lateinit var codes: LinearLayout
    private lateinit var wifiCard: LinearLayout
    private lateinit var qr1: ImageView
    private lateinit var qr2: ImageView
    private lateinit var cap1: TextView
    private lateinit var cap2: TextView
    private lateinit var details: TextView
    private lateinit var joinCard: LinearLayout
    private lateinit var stepRow: LinearLayout
    private lateinit var prev: Button
    private lateinit var next: Button
    private var step = 0                    // 0: the Wi-Fi code, 1: the party code (one at a time, so each is easy to scan)
    private var shown = ""
    private var shownNames = ""

    private fun dp(v: Float) = (v * d).toInt()
    private fun bg(color: Int, r: Float = 16f, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = r * d; if (stroke != 0) setStroke(dp(1.5f), stroke)
    }
    private val heavy = Typeface.create(Typeface.SANS_SERIF, 800, false)
    private val semi = Typeface.create(Typeface.SANS_SERIF, 600, false)
    private fun label(size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color); typeface = if (bold) heavy else semi
    }
    /** ArmPlay's look: rounded, and a white ring around the one the controller is on */
    private fun btnBg(fill: Int, stroke: Int = 0): android.graphics.drawable.Drawable = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(fill); cornerRadius = 14f * d; setStroke(dp(3f), Color.WHITE) })
        addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply { setColor(if (fill == 0) 0x33FFFFFF else fill and 0x00FFFFFF or 0xAA000000.toInt()); cornerRadius = 14f * d })
        addState(intArrayOf(), GradientDrawable().apply { setColor(fill); cornerRadius = 14f * d; if (stroke != 0) setStroke(dp(1.5f), stroke) })
    }
    private fun button(primary: Boolean) = Button(this).apply {
        isAllCaps = false; textSize = 16f; setTextColor(Color.WHITE); typeface = heavy
        background = if (primary) btnBg(0xFF3D7BFF.toInt()) else btnBg(0x00000000, 0x66FFFFFF)
        isFocusable = true; setPadding(dp(16f), dp(14f), dp(16f), dp(14f)); stateListAnimator = null
    }
    private fun lp(top: Float = 0f, w: Int = -1) = LinearLayout.LayoutParams(w, -2).apply { topMargin = dp(top) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        CrashLog.install(this)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)       // a locked screen makes Android stop the screen share
        d = resources.displayMetrics.density
        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(8f), dp(6f), dp(10f), dp(16f))
        val right = LinearLayout(this); right.orientation = LinearLayout.VERTICAL; right.setPadding(dp(10f), dp(6f), dp(8f), dp(16f))
        col.addView(label(16f, 0xFF9FD8FF.toInt(), true).apply {
            text = "\u2039 Back"; setPadding(dp(12f), dp(8f), dp(20f), dp(8f)); isFocusable = true; isClickable = true; setOnClickListener { finish() }
            background = btnBg(0x00000000)
        })
        col.addView(label(30f, bold = true).apply { text = "Party"; setPadding(dp(4f), dp(4f), 0, 0) })
        intro = label(14f, 0xB3FFFFFF.toInt()).apply { text = "Up to 8 players. Start it once, then open any game: everyone stays connected, sees your screen and plays as Player 2 to 8. No internet needed." }
        col.addView(intro, lp(6f))
        status = label(15f, 0xFF9FD8FF.toInt()).apply { setPadding(dp(14f), dp(10f), dp(14f), dp(10f)); background = bg(0x223D7BFF, 12f) }
        col.addView(status, lp(16f))
        toggle = button(true); col.addView(toggle, lp(14f))
        share = button(false); col.addView(share, lp(8f))
        mode = button(false); col.addView(mode, lp(8f))
        mode.setOnClickListener {
            if (CouchService.instance != null) {
                // TV mode: this phone joins its own party as a controller (needs the game on the TV as a separate screen, or the controls would cover it)
                startActivity(Intent(this, CouchGuestActivity::class.java).setData(android.net.Uri.parse("armplay://join?h=127.0.0.1&session=${Couch.info.token}")))
            } else { Couch.padsOnly = !Couch.padsOnly; refresh() }
        }

        playersBox = LinearLayout(this); playersBox.orientation = LinearLayout.VERTICAL
        col.addView(playersBox, lp(14f))

        codes = LinearLayout(this); codes.orientation = LinearLayout.HORIZONTAL; codes.weightSum = 2f
        val side = minOf(minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 0.44f, resources.displayMetrics.widthPixels * 0.36f).toInt()
        fun card(): Triple<LinearLayout, ImageView, TextView> {
            val l = LinearLayout(this); l.orientation = LinearLayout.VERTICAL; l.gravity = Gravity.CENTER_HORIZONTAL
            l.background = bg(0xFF161A22.toInt(), 16f); l.setPadding(dp(10f), dp(12f), dp(10f), dp(12f))
            val i = ImageView(this); i.background = bg(Color.WHITE, 8f); i.setPadding(dp(6f), dp(6f), dp(6f), dp(6f)); l.addView(i, LinearLayout.LayoutParams(side, side))
            val t = label(13f, 0xCCFFFFFF.toInt()); t.gravity = Gravity.CENTER; l.addView(t, LinearLayout.LayoutParams(side, -2).apply { topMargin = dp(8f) })
            return Triple(l, i, t)
        }
        val c1 = card(); val c2 = card()
        wifiCard = c1.first; qr1 = c1.second; cap1 = c1.third; qr2 = c2.second; cap2 = c2.third
        joinCard = c2.first
        codes.addView(c1.first, LinearLayout.LayoutParams(-1, -2)); codes.addView(c2.first, LinearLayout.LayoutParams(-1, -2))
        stepRow = LinearLayout(this); stepRow.orientation = LinearLayout.HORIZONTAL
        prev = button(false).apply { text = "\u2039 Wi-Fi code"; setOnClickListener { step = 0; refresh() } }
        next = button(true).apply { text = "Next: party code \u203A"; setOnClickListener { step = 1; refresh() } }
        stepRow.addView(prev, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6f) }); stepRow.addView(next, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6f) })
        right.addView(codes, lp(0f))
        right.addView(stepRow, lp(10f))
        invite = button(false).apply { text = "Share invite (text the code)"; setOnClickListener {
            try { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "Join my ArmPlay party").putExtra(Intent.EXTRA_TEXT, Couch.inviteText()), "Share the party invite")) } catch (_: Exception) {} } }
        right.addView(invite, lp(8f))

        details = label(12f, 0x99FFFFFF.toInt()); right.addView(details, lp(14f))
        val lsv = ScrollView(this); lsv.addView(col); val rsv = ScrollView(this); rsv.addView(right)
        val root = LinearLayout(this); root.orientation = LinearLayout.HORIZONTAL; root.setBackgroundColor(0xFF0B0D12.toInt())
        root.addView(lsv, LinearLayout.LayoutParams(0, -1, 1f)); root.addView(rsv, LinearLayout.LayoutParams(0, -1, 1f)); setContentView(root)
        // keep clear of the camera cut-out and the system bars, with a good margin at the sides (like the rest of ArmPlay)
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        root.setOnApplyWindowInsetsListener { v, ins ->
            val i = ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val m = maxOf(i.left, i.right) + dp(28f)             // the same on both sides (the camera cut-out is on one of them)
            v.setPadding(m, i.top + dp(12f), m, i.bottom + dp(8f)); android.view.WindowInsets.CONSUMED
        }
        root.requestApplyInsets()
        h.post { toggle.requestFocus() }         // the controller starts on the main button

        toggle.setOnClickListener { if (Couch.info.running || CouchService.instance != null) CouchService.stop(this) else begin() }
        share.setOnClickListener { Couch.shareScreen = !Couch.shareScreen; refresh() }
        refresh()
    }

    override fun onKeyDown(k: Int, e: android.view.KeyEvent): Boolean {
        if (k == android.view.KeyEvent.KEYCODE_BUTTON_B || k == android.view.KeyEvent.KEYCODE_ESCAPE) { finish(); return true }
        if (k == android.view.KeyEvent.KEYCODE_BUTTON_A) { currentFocus?.performClick(); return true }               // A presses the one you are on
        if (k == android.view.KeyEvent.KEYCODE_BUTTON_L1) { step = 0; refresh(); return true }                       // L1 / R1: the two codes
        if (k == android.view.KeyEvent.KEYCODE_BUTTON_R1) { step = 1; refresh(); return true }
        return super.onKeyDown(k, e)
    }

    override fun onResume() {
        super.onResume(); Couch.lobbyOpen = true
        try { NfcAdapter.getDefaultAdapter(this)?.let { CardEmulation.getInstance(it).setPreferredService(this, ComponentName(this, CouchNfcService::class.java)) } } catch (_: Throwable) {}
        // swallow “NFC device found” pop-ups: while the lobby is open this screen takes any tag the phone notices (it does not turn card emulation off, unlike reader mode)
        try { NfcAdapter.getDefaultAdapter(this)?.let { n ->
            val pi = android.app.PendingIntent.getActivity(this, 0, Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), android.app.PendingIntent.FLAG_MUTABLE)
            n.enableForegroundDispatch(this, pi, null, null) } } catch (_: Throwable) {}
        h.post(tick)
    }
    override fun onPause() {
        super.onPause(); Couch.lobbyOpen = false; h.removeCallbacks(tick)
        try { NfcAdapter.getDefaultAdapter(this)?.let { CardEmulation.getInstance(it).unsetPreferredService(this) } } catch (_: Throwable) {}
        try { NfcAdapter.getDefaultAdapter(this)?.disableForegroundDispatch(this) } catch (_: Throwable) {}
    }
    private val tick = object : Runnable { override fun run() { refresh(); h.postDelayed(this, 1000) } }

    private fun refresh() {
        val i = Couch.info; val on = CouchService.instance != null
        status.text = i.status + (if (on && i.running && i.guests.isNotEmpty()) "\nSending ${Couch.castFps()} fps to ${i.guests.size} player(s)" else "")
        if (on) Party.mc?.let { m -> status.text = status.text.toString() + "\nMinecraft: \u201C${m.world}\u201D is open (${m.players}/${m.max}). Guests with ArmPlay join it on their own phones automatically" }
        if (on && Party.members.isNotEmpty()) status.text = status.text.toString() + "\nGame Night: open the Library and pick Show \u2192 Game Night for what everyone can play"
        toggle.text = if (on) "End the party" else "Start a party"
        toggle.background = if (on) btnBg(0xFFD23B3B.toInt()) else btnBg(0xFF3D7BFF.toInt())
        intro.visibility = if (on) View.GONE else View.VISIBLE
        share.text = if (Couch.shareScreen) "Sharing your screen: on  (tap to pause)" else "Sharing your screen: paused  (tap to resume)"
        share.visibility = if (on && !Couch.padsOnly) View.VISIBLE else View.GONE
        mode.text = if (on) "Use this phone as a controller too" else if (Couch.padsOnly) "TV mode: phones are controllers only, everyone watches this screen  (tap for screen sharing)" else "Screen sharing: everyone sees the game on their phone  (tap for TV mode)"
        mode.visibility = if (!on || Couch.padsOnly) View.VISIBLE else View.GONE
        // TV mode with the game on a second screen (a TV as its own display, DeX-style): games open there and this phone becomes Player 1's controller by itself
        if (on && i.running && Couch.padsOnly && !padOpened && tvScreen()) {
            padOpened = true
            if (realPad()) { Prefs.gamesOnOther = true; android.widget.Toast.makeText(this, "Your controller is Player 1: games open on the TV", android.widget.Toast.LENGTH_LONG).show() } else {
            padOpened = true; Prefs.gamesOnOther = true
            startActivity(Intent(this, CouchGuestActivity::class.java).setData(android.net.Uri.parse("armplay://join?h=127.0.0.1&session=${i.token}")))
        } }
        if (!on) padOpened = false

        val names = i.guests.values.sorted()
        val key = if (on) names.joinToString("|") else ""
        if (key != shownNames) {
            shownNames = key; playersBox.removeAllViews()
            if (on) {
                fun row(n: String, who: String, you: Boolean) {
                    val r = LinearLayout(this); r.orientation = LinearLayout.HORIZONTAL; r.gravity = Gravity.CENTER_VERTICAL
                    r.background = bg(if (you) 0xFF1D2A44.toInt() else 0xFF161A22.toInt(), 12f); r.setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
                    r.addView(label(15f, 0xFF9FD8FF.toInt(), true).apply { text = "P$n"; minWidth = dp(34f) })
                    r.addView(label(15f).apply { text = who })
                    playersBox.addView(r, lp(6f))
                }
                row("1", "${(PalPass.name.ifEmpty { android.os.Build.MODEL }).take(24)} (host)", true)
                for (g in names) { val p = g.substringBefore(":").removePrefix("Player "); row(p, g.substringAfter(": "), false) }
                if (names.isEmpty()) playersBox.addView(label(13f, 0x99FFFFFF.toInt()).apply { text = "Waiting for players to scan the codes below…" }, lp(8f))
            }
        }

        codes.visibility = if (on && i.running && i.ip != null) View.VISIBLE else View.GONE
        invite.visibility = codes.visibility
        if (codes.visibility == View.VISIBLE) {
            val k = (i.ssid ?: "") + i.ip + i.token
            if (k != shown) {
                shown = k
                val px = qr1.layoutParams.width
                val w = Couch.wifiQr()
                val a = if (w != null) PalFriends.qr(w, px) else null
                if (a != null) { qr1.setImageBitmap(a); cap1.text = "Step 1 of 2: scan this to join the party Wi-Fi" }
                qr2.setImageBitmap(PalFriends.qr(Couch.joinUrl(), px)); cap2.text = if (a != null) "Step 2 of 2: scan this to open the party" else "Scan this to join (be on the same Wi-Fi)"
            }
            val hasWifi = Couch.wifiQr() != null
            if (!hasWifi) step = 1
            wifiCard.visibility = if (hasWifi && step == 0) View.VISIBLE else View.GONE
            joinCard.visibility = if (step == 1) View.VISIBLE else View.GONE
            stepRow.visibility = if (hasWifi) View.VISIBLE else View.GONE
            prev.visibility = if (step == 1) View.VISIBLE else View.GONE
            next.visibility = if (step == 0) View.VISIBLE else View.GONE
            details.text = "Easiest on Android: on the other phone open ArmPlay > Settings > Party > Join a party and tap the two phones together (NFC). Otherwise the page the code opens has an Open in ArmPlay button; iPhones and computers watch in the browser.\n\n" +
                "${i.audio}\nPicture ${i.w}×${i.h}, ${i.kbps / 1000f} Mbps (goes lower with more players), ${Couch.castFps()} fps sent\nControllers: ${CouchPads.status}\nControllers Android sees: ${seenPads()}\nTest: press a button on a guest\u2019s screen \u2192 ${padTest}\nLink: ${Couch.joinUrl()}\nCode to type: ${Couch.typedCode()}"
        } else { stepRow.visibility = View.GONE; details.text = if (on) "" else "To start, ArmPlay needs: Nearby devices (for the private Wi-Fi), permission to record your screen and the game’s sound (so guests see and hear it), and the Wireless debugging helper (Settings > Phone) so guests get their own controllers."; shown = "" }
    }

    @Volatile private var padTest = "nothing yet"
    private fun seenPads(): String = try {
        val n = android.view.InputDevice.getDeviceIds().toList().mapNotNull { android.view.InputDevice.getDevice(it)?.name }.filter { it.startsWith("ArmPlay Player") }
        if (n.isEmpty()) "none" else n.joinToString(", ")
    } catch (_: Throwable) { "?" }
    override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
        val n = e.device?.name
        if (n != null && n.startsWith("ArmPlay Player")) { if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) padTest = "$n: ${android.view.KeyEvent.keyCodeToString(e.keyCode)}"; return true }
        return super.dispatchKeyEvent(e)
    }
    override fun dispatchGenericMotionEvent(e: android.view.MotionEvent): Boolean {
        val n = e.device?.name
        if (n != null && n.startsWith("ArmPlay Player")) { val x = e.getAxisValue(android.view.MotionEvent.AXIS_X); val y = e.getAxisValue(android.view.MotionEvent.AXIS_Y); val hx = e.getAxisValue(android.view.MotionEvent.AXIS_HAT_X); val hy = e.getAxisValue(android.view.MotionEvent.AXIS_HAT_Y); if (Math.abs(x) > 0.3f || Math.abs(y) > 0.3f || hx != 0f || hy != 0f) padTest = "$n: stick/d-pad moved"; return true }
        return super.dispatchGenericMotionEvent(e)
    }

    private fun begin() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) { need.add(android.Manifest.permission.NEARBY_WIFI_DEVICES); need.add(android.Manifest.permission.POST_NOTIFICATIONS) }
        else if (Couch.netMode == 0) need.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        need.add(android.Manifest.permission.RECORD_AUDIO)
        val miss = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (miss.isNotEmpty()) requestPermissions(miss.toTypedArray(), 51) else capture()
    }
    /** TV mode needs no screen share: the party starts straight away */
    private fun startPadsOnly() {
        startForegroundService(Intent(this, CouchService::class.java).putExtra("code", 0))
        Couch.info.status = "Starting\u2026"; refresh()
    }
    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) { super.onRequestPermissionsResult(rc, p, r); if (rc == 51) capture() }
    private fun capture() {
        if (Couch.padsOnly) { startPadsOnly(); return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val it = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()) else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION") startActivityForResult(it, 52)
    }
    @Suppress("DEPRECATION")
    override fun onActivityResult(rc: Int, res: Int, data: Intent?) {
        super.onActivityResult(rc, res, data)
        if (rc == 52) {
            if (res != RESULT_OK || data == null) { Couch.info.status = "Screen sharing wasn’t allowed, so the party didn’t start"; refresh(); return }
            startForegroundService(Intent(this, CouchService::class.java).putExtra("code", res).putExtra("data", data))
            Couch.info.status = "Starting…"; refresh()
        }
    }
}
