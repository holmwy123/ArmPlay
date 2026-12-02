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
    /** what's selected in ArmPlay now */
    fun set(g: Game?, t: String, s: String) {
        if (g === game && t == title && s == sub) return
        game = g; title = t; sub = s
        for (f in listeners.toList()) f()
    }

    /** the screen ArmPlay isn't on: a TV / monitor or a second built-in screen (null if there's only one) */
    fun other(ctx: Context, mine: Int): Display? {
        val dm = ctx.getSystemService(DisplayManager::class.java) ?: return null
        val pres = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).filter { it.displayId != mine && it.state != Display.STATE_OFF }
        if (pres.isNotEmpty()) return pres.first()
        // ArmPlay moved to the second screen: the other one is the main screen
        return if (mine != Display.DEFAULT_DISPLAY) dm.getDisplay(Display.DEFAULT_DISPLAY) else null
    }
    fun name(d: Display?): String = d?.name?.takeIf { it.isNotBlank() } ?: "Second screen"
}

/** the big picture of the selected game, for the other screen */
class BannerView(c: Context) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val r = RectF()
    private val heavy = Typeface.create(Typeface.SANS_SERIF, 800, false)
    private val semi = Typeface.create(Typeface.SANS_SERIF, 600, false)
    private val changed: () -> Unit = { invalidate() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); Screens.listen(changed) }
    override fun onDetachedFromWindow() { Screens.unlisten(changed); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val u = min(w, h) / 360f
        c.drawColor(0xFF0B0D12.toInt())
        val g = Screens.game
        if (g == null) {
            p.color = Color.WHITE; p.typeface = heavy; p.textAlign = Paint.Align.CENTER; p.textSize = 34 * u
            c.drawText(Screens.title.ifEmpty { "ArmPlay" }, w / 2, h / 2, p)
            if (Screens.sub.isNotEmpty()) { p.typeface = Typeface.DEFAULT; p.textSize = 15 * u; p.color = 0xB3FFFFFF.toInt(); c.drawText(Screens.sub, w / 2, h / 2 + 30 * u, p) }
            p.textAlign = Paint.Align.LEFT
            return
        }
        // the game's wide art (already faded at the bottom and left, like WinPlay), else its cover's colours
        val hero = Art.hero(g, (w * 0.6f).toInt(), (h * 0.86f * 0.6f).toInt(), prefetch = true)
        if (hero != null) { r.set(0f, 0f, w, h * 0.86f); c.drawBitmap(hero, null, r, p) }
        else {
            val t = Art.tiny(g)
            if (t != null) { p.alpha = 150; r.set(-w * 0.1f, -h * 0.1f, w * 1.1f, h * 1.1f); c.drawBitmap(t, null, r, p); p.alpha = 255 }
            postInvalidateDelayed(600)     // the art may still be loading
        }
        p.shader = LinearGradient(0f, h * 0.45f, 0f, h, 0x00000000, 0xF2000000.toInt(), Shader.TileMode.CLAMP); c.drawRect(0f, 0f, w, h, p); p.shader = null
        // cover, name, details: bottom left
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
        var t = Screens.title; while (t.length > 4 && p.measureText(t) > w - tx - pad) t = t.dropLast(2)
        if (t != Screens.title) t = t.trimEnd() + "…"
        c.drawText(t, tx, h - pad - 30 * u, p)
        p.typeface = semi; p.textSize = 16 * u; p.color = 0xD9FFFFFF.toInt()
        c.drawText(Screens.sub, tx, h - pad - 4 * u, p)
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
