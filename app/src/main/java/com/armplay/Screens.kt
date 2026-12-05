package com.armplay

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import kotlin.math.max
import kotlin.math.min

/**
 * Two screens: a phone plugged into a TV or monitor, or a handheld with two built-in screens.
 * ArmPlay stays on one screen; the other shows the game you're on, big (its art, name and details), and games
 * can open on the other screen (Settings > Screens).
 */
object Screens {
    var game: Game? = null; var title = ""; var sub = ""
    private val listeners = ArrayList<() -> Unit>()
    fun listen(f: () -> Unit) { listeners.add(f) }
    fun unlisten(f: () -> Unit) { listeners.remove(f) }
    @Volatile var tab = 0                    // 0 Home, 1 Library: shown in the other screen's top bar
    fun showTab(t: Int) { if (t != tab) { tab = t; poke() } }
    /** a picture finished loading: the other screen repaints at once */
    fun poke() { for (f in listeners.toList()) f() }
    /** what's selected in ArmPlay now */
    fun set(g: Game?, t: String, s: String) {
        if (g === game && t == title && s == sub) return
        game = g; title = t; sub = s
        for (f in listeners.toList()) f()
    }

    /** a screen ArmPlay may use besides the phone's own: a TV, a monitor, or a handheld's full-size second screen. Not ArmPlay's own
     *  party screen, private ones, ones that are off, and not a small built-in screen like a phone's rear or cover display
     *  (a Xiaomi 17 Pro Max's rear screen is about 900x570: games and banners went there, where no one could see them) */
    fun usable(d: Display): Boolean {
        if (d.displayId == Display.DEFAULT_DISPLAY || d.name == Couch.VD_NAME) return false
        if ((d.flags and Display.FLAG_PRIVATE) != 0 || d.state == Display.STATE_OFF) return false
        val s = android.graphics.Point(); @Suppress("DEPRECATION") d.getRealSize(s)
        return min(s.x, s.y) >= 720          // (a 720p TV is the smallest real one)
    }
    /** the screen ArmPlay isn't on: a TV / monitor or a second built-in screen (null if there's only one) */
    fun other(ctx: Context, mine: Int): Display? {
        val dm = ctx.getSystemService(DisplayManager::class.java) ?: return null
        val pres = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).filter { it.displayId != mine && usable(it) }
        if (pres.isNotEmpty()) return pres.first()
        // ArmPlay moved to the second screen: the other one is the main screen
        return if (mine != Display.DEFAULT_DISPLAY) dm.getDisplay(Display.DEFAULT_DISPLAY) else null
    }
    fun name(d: Display?): String = d?.name?.takeIf { it.isNotBlank() } ?: "Second screen"
}

/** the big picture of the selected game, for the other screen: the same background, fade and top bar as ArmPlay's Home */
class BannerView(c: Context) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val r = RectF()
    private val src = android.graphics.Rect()
    private val heavy = Typeface.create(Typeface.SANS_SERIF, 800, false)
    private val semi = Typeface.create(Typeface.SANS_SERIF, 600, false)
    private val changed: () -> Unit = { invalidate() }
    private val st = StatusIcons.Status()
    private var clock = ""
    private var batRx: android.content.BroadcastReceiver? = null
    private val tick = object : Runnable {
        override fun run() {
            val keep = st.battery; val keepC = st.charging
            val n = StatusIcons.read(context); st.battery = n.battery; st.charging = n.charging; st.wifi = n.wifi; st.cell = n.cell
            st.cellType = n.cellType; st.airplane = n.airplane; st.pad = n.pad; st.padCharging = n.padCharging
            if (st.battery < 0) { st.battery = keep; st.charging = keepC }
            clock = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date())
            invalidate(); postDelayed(this, 30_000)
        }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow(); Screens.listen(changed); post(tick)
        try {
            val rx = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: android.content.Intent) { StatusIcons.fromBroadcast(i, st); invalidate() }
            }
            StatusIcons.fromBroadcast(context.registerReceiver(rx, StatusIcons.BATTERY_ACTIONS), st); batRx = rx
        } catch (_: Exception) {}
    }
    override fun onDetachedFromWindow() {
        Screens.unlisten(changed); removeCallbacks(tick)
        try { batRx?.let { context.unregisterReceiver(it) } } catch (_: Exception) {}
        batRx = null; super.onDetachedFromWindow()
    }

    // the same movement as ArmPlay's Home: backgrounds fade into each other, the tab pill slides between Home and Library
    private var curG: Game? = null; private var prevG: Game? = null; private var fade = 1f
    private var tabPos = 0f; private var lastT = 0L
    private fun ease(v: Float, to: Float, rate: Float, dt: Float): Float {
        val n = v + (to - v) * (1f - Math.exp((-rate * dt).toDouble()).toFloat())
        return if (Math.abs(to - n) < 0.004f) to else n
    }
    private fun bgOf(c: Canvas, g: Game?, a: Float, w: Float, h: Float) {
        if (g == null || a <= 0.01f) return
        val t = Art.tiny(g)
        if (t != null) { p.alpha = (a * 255).toInt(); r.set(-w * 0.1f, -h * 0.1f, w * 1.1f, h * 1.1f); c.drawBitmap(t, null, r, p); p.alpha = 255 }
    }
    private fun heroOf(c: Canvas, g: Game?, a: Float, w: Float, h: Float, main: Boolean) {
        if (g == null || a <= 0.01f) return
        val hero = Art.hero(g, (w * 0.6f).toInt(), (h * 0.86f * 0.6f).toInt(), prefetch = !main)
        if (hero != null) {
            // keeps its own shape on any screen: cropped to fit, never stretched
            r.set(0f, 0f, w, h * 0.86f)
            val want = r.width() / r.height(); val have = hero.width.toFloat() / hero.height
            if (have > want) src.set(0, 0, (hero.height * want).toInt().coerceAtMost(hero.width), hero.height)
            else src.set(0, 0, hero.width, (hero.width / want).toInt().coerceAtMost(hero.height))
            p.alpha = (a * 235).toInt(); c.drawBitmap(hero, src, r, p); p.alpha = 255
        } else if (main) postInvalidateDelayed(600)     // the art may still be loading
    }
    private var fadeKey = ""; private var fadeBottom: LinearGradient? = null; private var fadeLeft: LinearGradient? = null; private var shade: LinearGradient? = null
    private fun fades(w: Float, h: Float) {
        val key = "$w $h"; if (key == fadeKey) return
        fadeKey = key
        fadeBottom = LinearGradient(0f, h * 0.50f, 0f, h * 0.97f, intArrayOf(0x00000000, 0x1A000000, 0x73000000, 0xE6000000.toInt()), floatArrayOf(0f, 0.3f, 0.65f, 1f), Shader.TileMode.CLAMP)
        fadeLeft = LinearGradient(0f, 0f, w * 0.70f, 0f, intArrayOf(0x40000000, 0x1A000000, 0x00000000), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
        shade = LinearGradient(0f, 0f, 0f, h, intArrayOf(0x55000000, 0x22000000, 0xEE000000.toInt()), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val u = min(h / 360f, w / 640f)
        c.drawColor(0xFF0B0D12.toInt())
        val g = Screens.game
        if (g == null) {
            topBar(c, w, u)
            p.color = Color.WHITE; p.typeface = heavy; p.textAlign = Paint.Align.CENTER; p.textSize = 34 * u
            c.drawText(Screens.title.ifEmpty { "ArmPlay" }, w / 2, h / 2, p)
            if (Screens.sub.isNotEmpty()) { p.typeface = Typeface.DEFAULT; p.textSize = 15 * u; p.color = 0xB3FFFFFF.toInt(); c.drawText(Screens.sub, w / 2, h / 2 + 30 * u, p) }
            p.textAlign = Paint.Align.LEFT
            return
        }
        fades(w, h)
        val now = android.os.SystemClock.uptimeMillis(); val dt = if (lastT == 0L) 0.016f else ((now - lastT) / 1000f).coerceIn(0.001f, 0.05f); lastT = now
        if (g !== curG) { prevG = curG; curG = g; fade = 0f }
        fade = ease(fade, 1f, 9f, dt)
        // like Home: almost black, a hint of the game's colours, its wide art across the top fading into it
        bgOf(c, prevG, 1f, w, h); bgOf(c, g, fade, w, h)
        p.color = 0xE0000000.toInt(); c.drawRect(0f, 0f, w, h, p)
        heroOf(c, prevG, 1f - fade, w, h, false); heroOf(c, g, fade, w, h, true)
        p.shader = fadeBottom; c.drawRect(0f, 0f, w, h, p)
        p.shader = fadeLeft; c.drawRect(0f, 0f, w, h, p)
        p.shader = shade; c.drawRect(0f, 0f, w, h, p); p.shader = null
        tabPos = ease(tabPos, Screens.tab.coerceIn(0, 1).toFloat(), 14f, dt)
        topBar(c, w, u)
        // cover, name, details: bottom left (they fade in with the background)
        val layer = c.saveLayerAlpha(0f, h * 0.45f, w, h, (fade * 255).toInt())
        val pad = 28 * u
        var tx = pad
        val cover = Art.cover(g)
        if (cover != null) {
            val ch = h * 0.34f; val cw = ch * cover.width / max(1, cover.height)
            r.set(pad, h - pad - ch, pad + cw, h - pad)
            val save = c.save(); val path = android.graphics.Path().apply { addRoundRect(r, 10 * u, 10 * u, android.graphics.Path.Direction.CW) }
            c.clipPath(path); c.drawBitmap(cover, null, r, p); c.restoreToCount(save)
            tx = pad + cw + 22 * u
        }
        p.color = Color.WHITE; p.typeface = heavy; p.textSize = 38 * u
        var tt = Screens.title; while (tt.length > 4 && p.measureText(tt) > w - tx - pad) tt = tt.dropLast(2)
        if (tt != Screens.title) tt = tt.trimEnd() + "\u2026"
        c.drawText(tt, tx, h - pad - 30 * u, p)
        p.typeface = semi; p.textSize = 16 * u; p.color = 0xD9FFFFFF.toInt()
        c.drawText(Screens.sub, tx, h - pad - 4 * u, p)
        c.restoreToCount(layer)
        if (fade < 1f || Math.abs(tabPos - Screens.tab) > 0.004f) postInvalidateOnAnimation() else lastT = 0L
    }

    /** ArmPlay's top bar: logo and name, the Home / Library tabs, and the clock and status icons on the right */
    private fun topBar(c: Canvas, w: Float, u: Float) {
        val cy = 25 * u + 2 * u; val edge = 16 * u
        // logo
        val s = 13 * u; val cx = edge + s
        p.shader = null; p.color = Color.WHITE
        r.set(cx - s, cy - s * 0.58f, cx + s, cy + s * 0.58f); c.drawRoundRect(r, s * 0.3f, s * 0.3f, p)
        p.color = 0xFF0B0D12.toInt()
        val t = s * 0.13f; val l = s * 0.36f; val px = cx - s * 0.46f
        c.drawRect(px - l, cy - t, px + l, cy + t, p); c.drawRect(px - t, cy - l, px + t, cy + l, p)
        c.drawCircle(cx + s * 0.38f, cy - s * 0.16f, s * 0.13f, p); c.drawCircle(cx + s * 0.64f, cy + s * 0.12f, s * 0.13f, p)
        p.color = Color.WHITE; p.typeface = heavy; p.textSize = 21 * u; p.textAlign = Paint.Align.LEFT
        c.drawText("ArmPlay", edge + 31 * u, cy + 7.5f * u, p)
        // right: status icons, then the clock
        val rx = StatusIcons.drawRow(c, w - edge, cy, u, st)
        p.typeface = semi; p.textSize = 14.5f * u; p.textAlign = Paint.Align.RIGHT; p.color = Color.WHITE
        c.drawText(clock, rx, cy + 5 * u, p)
        // tabs, centred
        p.textSize = 16 * u; p.textAlign = Paint.Align.CENTER
        val a = "Home"; val b = "Library"
        val tw0 = p.measureText(a) + 32 * u; val tw1 = p.measureText(b) + 32 * u; val tabsW = tw0 + tw1 + 8 * u
        val x = w / 2 - tabsW / 2
        r.set(x - 5 * u, cy - 22 * u, x + tabsW + 5 * u, cy + 22 * u); p.color = 0x47000000; c.drawRoundRect(r, r.height() / 2, r.height() / 2, p)
        val l0 = x; val r0 = x + tw0; val l1 = x + tw0 + 8 * u; val r1 = x + tabsW
        r.set(l0 + (l1 - l0) * tabPos, cy - 17 * u, r0 + (r1 - r0) * tabPos, cy + 17 * u)
        p.color = 0x29FFFFFF; c.drawRoundRect(r, 17 * u, 17 * u, p)
        p.color = if (tabPos < 0.5f) Color.WHITE else 0xB3FFFFFF.toInt(); c.drawText(a, x + tw0 / 2, cy + 5.5f * u, p)
        p.color = if (tabPos >= 0.5f) Color.WHITE else 0xB3FFFFFF.toInt(); c.drawText(b, x + tw0 + 8 * u + tw1 / 2, cy + 5.5f * u, p)
        p.textAlign = Paint.Align.LEFT; p.color = Color.WHITE
    }
}

/** the other screen when it's a TV / monitor or a second built-in screen */
class SecondScreen(ctx: Context, d: Display) : Presentation(ctx, d) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(BannerView(context))
    }
}

/** the other screen when ArmPlay itself was moved to the second screen (then the main screen shows the banner) */
class BannerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this); Art.init(this)
        setContentView(BannerView(this))
        window.setDecorFitsSystemWindows(false)
        window.insetsController?.let { it.hide(WindowInsets.Type.systemBars()); it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
    }
}
