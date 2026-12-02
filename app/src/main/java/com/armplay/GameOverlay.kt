package com.armplay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The loading screen: when a game starts, ArmPlay's own "Starting…" screen stays over everything (drawn by the
 * Home-button helper, which may draw over other apps) while the emulator opens, shows its menus and loads. It lifts once
 * the game's window has appeared and gone quiet (no more menus or loading text changing), which is when the game itself
 * is drawing. It never waits more than 15 seconds, and it steps aside at once if the phone asks you something.
 */
class LoadingCover(private val svc: AccessibilityService) {
    private val ui = Handler(Looper.getMainLooper())
    private var view: CoverView? = null
    private var wm: WindowManager? = null
    private var pkg: String? = null
    private var shownAt = 0L; private var seenAt = 0L; private var lastBusy = 0L

    fun showing() = view != null

    fun show(title: String, sub: String, art: Bitmap?, gamePkg: String?, displayId: Int) {
        hide(false)
        val dctx: Context = if (displayId == Display.DEFAULT_DISPLAY) svc else try {
            val d = (svc.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).getDisplay(displayId)
            if (d != null) svc.createWindowContext(d, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null) else svc
        } catch (_: Exception) { svc }
        val w = dctx.getSystemService(WindowManager::class.java) ?: return
        val v = CoverView(dctx, title, sub, art)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        try { w.addView(v, lp) } catch (_: Exception) { return }
        view = v; wm = w; pkg = gamePkg
        shownAt = SystemClock.uptimeMillis(); seenAt = 0L; lastBusy = shownAt
        watchContent(true)
        ui.removeCallbacks(check); ui.postDelayed(check, 150)
    }

    /** from the helper: windows opening and changing on screen */
    fun onEvent(e: AccessibilityEvent) {
        if (view == null) return
        val p = e.packageName?.toString() ?: return
        val now = SystemClock.uptimeMillis()
        if (p == pkg) { if (seenAt == 0L) seenAt = now; lastBusy = now; return }
        // ArmPlay in front again for a moment (the emulator hopping between its own screens): not ready yet, keep waiting
        if (p == svc.packageName && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) { seenAt = 0L; lastBusy = now; return }
        // the phone asks something ("Open Dolphin?", a permission): get out of the way so you can answer
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && p != svc.packageName && p != "com.android.systemui" &&
            now - shownAt > 400 && (p.contains("securitycenter") || p.contains("permissioncontroller") || p.contains("packageinstaller"))) hide(true)
    }

    private val check = object : Runnable {
        override fun run() {
            if (view == null) return
            val now = SystemClock.uptimeMillis()
            val done = when {
                now - shownAt > 15_000 -> true                                       // never longer than this
                pkg == null -> now - shownAt > 2500
                seenAt == 0L -> false                                               // the game's window isn't up yet
                else -> now - seenAt > 1500 && now - lastBusy > 1400                // up for a bit, and its screen has gone quiet
            }
            if (done) hide(true) else ui.postDelayed(this, 150)
        }
    }

    fun hide(fade: Boolean) {
        val v = view ?: return
        val w = wm
        view = null; wm = null; pkg = null
        ui.removeCallbacks(check); watchContent(false)
        if (!fade) { try { w?.removeView(v) } catch (_: Exception) {}; return }
        v.animate().alpha(0f).setDuration(280).withEndAction { try { w?.removeView(v) } catch (_: Exception) {} }.start()
    }

    /** only while loading: also hear about screens changing inside the game's window (otherwise just window switches) */
    private fun watchContent(on: Boolean) {
        try {
            val info = svc.serviceInfo ?: return
            val t = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            val want = if (on) info.eventTypes or t else info.eventTypes and t.inv()
            if (want != info.eventTypes) { info.eventTypes = want; svc.serviceInfo = info }
        } catch (_: Exception) {}
    }

    private class CoverView(c: Context, val title: String, val sub: String, val art: Bitmap?) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val r = RectF()
        private val t0 = SystemClock.uptimeMillis()
        private val heavyTf = Typeface.create(Typeface.SANS_SERIF, 800, false)
        override fun onDraw(cv: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            cv.drawColor(Color.BLACK)
            if (art != null) {   // the game's art, filling the screen, dimmed
                val s = max(w / art.width, h / art.height)
                r.set((w - art.width * s) / 2, (h - art.height * s) / 2, (w + art.width * s) / 2, (h + art.height * s) / 2)
                p.alpha = 110; cv.drawBitmap(art, null, r, p); p.alpha = 255
                p.shader = LinearGradient(0f, h * 0.35f, 0f, h, 0x00000000, 0xF2000000.toInt(), Shader.TileMode.CLAMP)
                cv.drawRect(0f, 0f, w, h, p); p.shader = null
            }
            val u = min(w, h) / 360f
            p.color = Color.WHITE; p.typeface = heavyTf; p.textAlign = Paint.Align.CENTER; p.textSize = 30 * u
            var t = title; while (t.length > 4 && p.measureText(t) > w - 80 * u) t = t.dropLast(2)
            if (t != title) t = t.trimEnd() + "…"
            cv.drawText(t, w / 2, h / 2, p)
            p.typeface = Typeface.DEFAULT; p.textSize = 15 * u; p.color = 0xBFFFFFFF.toInt()
            cv.drawText(sub, w / 2, h / 2 + 30 * u, p)
            // three dots breathing in turn
            val time = (SystemClock.uptimeMillis() - t0) / 1000f
            for (i in 0..2) {
                val a = 0.35f + 0.65f * ((sin((time * 4f - i * 0.7f).toDouble()) + 1) / 2).toFloat()
                p.color = Color.WHITE; p.alpha = (a * 255).toInt()
                cv.drawCircle(w / 2 + (i - 1) * 14 * u, h / 2 + 58 * u, 3.6f * u, p)
            }
            p.alpha = 255; p.textAlign = Paint.Align.LEFT
            postInvalidateOnAnimation()
        }
    }
}
