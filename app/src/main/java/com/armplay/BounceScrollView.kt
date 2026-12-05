package com.armplay

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * A ScrollView that bounces at its ends like ArmPlay's own Settings page: dragged past an end the list keeps moving, more and more
 * stiffly (a rubber band); a fling that reaches an end carries on past it with the speed it had; either way a soft, critically damped
 * spring brings it back (no wobble). Everything else (scrolling, flinging, the controller keeping a row in view) is the ScrollView's own.
 */
class BounceScrollView(c: Context) : ScrollView(c) {
    private val dp = resources.displayMetrics.density
    private var over = 0f; private var overV = 0f          // how far the list is past an end (+ = pulled down past the top), and how fast it's going
    private var lastY = 0f; private var dragging = false
    private var flungAt = 0L; private var lastScrollY = 0; private var lastScrollAt = 0L; private var scrollV = 0f

    init { overScrollMode = OVER_SCROLL_NEVER }

    private fun maxScroll(): Int = getChildAt(0)?.let { maxOf(0, it.height - (height - paddingTop - paddingBottom)) } ?: 0
    private fun apply() { getChildAt(0)?.translationY = over }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { lastY = e.y; overV = 0f; if (over != 0f) return true }          // (caught while springing back: it's yours again)
        return super.onInterceptTouchEvent(e)
    }

    private var vt: android.view.VelocityTracker? = null
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { vt?.recycle(); vt = android.view.VelocityTracker.obtain() }
        vt?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastY = e.y; overV = 0f; dragging = false }
            MotionEvent.ACTION_MOVE -> {
                val dy = e.y - lastY
                val atTop = scrollY <= 0; val atEnd = scrollY >= maxScroll()
                // once the list is pulled past an end, this drag is ours to the end (the ScrollView would lose track of the finger)
                if (dragging || over != 0f || (atTop && dy > 0) || (atEnd && dy < 0)) {
                    lastY = e.y; dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    var move = dy
                    if (over != 0f && sign(move) != sign(over)) {          // pushing back: undo the pull first, the rest scrolls the list
                        val nv = over + move
                        if (sign(nv) == sign(over)) { over = nv; move = 0f } else { move = nv; over = 0f }
                    }
                    if (move != 0f) {
                        val want = scrollY - move; val mx = maxScroll()
                        if (want < 0 || want > mx) {
                            val extra = if (want < 0) -want else mx - want          // (+ past the top, - past the end)
                            scrollTo(0, want.coerceIn(0f, mx.toFloat()).toInt())
                            over += extra * 0.5f / (1f + abs(over) / (90 * dp))
                        } else scrollTo(0, want.toInt())
                    }
                    apply()
                    return true
                }
                lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    val v = vt?.let { it.computeCurrentVelocity(1000); it.yVelocity } ?: 0f
                    vt?.recycle(); vt = null
                    if (over != 0f) kick()
                    else if (e.actionMasked == MotionEvent.ACTION_UP && abs(v) > 300f) fling((-v).toInt())
                    return true
                }
                vt?.recycle(); vt = null
                if (over != 0f) kick()
            }
        }
        return super.onTouchEvent(e)
    }

    override fun fling(velocityY: Int) { flungAt = SystemClock.uptimeMillis(); super.fling(velocityY) }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        val now = SystemClock.uptimeMillis()
        if (lastScrollAt != 0L && now > lastScrollAt) scrollV = (t - lastScrollY) * 1000f / (now - lastScrollAt)
        lastScrollY = t; lastScrollAt = now
        // a fling that reaches an end: the list carries on past it with the speed it had, then springs back
        if (!dragging && now - flungAt < 3000 && abs(scrollV) > 300f && ((t <= 0 && scrollV < 0) || (t >= maxScroll() && scrollV > 0))) {
            flungAt = 0L; overV = (-scrollV).coerceIn(-5000f * dp / 2.6f, 5000f * dp / 2.6f); kick()
        }
    }

    private var stepAt = 0L
    private fun kick() { stepAt = SystemClock.uptimeMillis(); postOnAnimation(step) }
    private val step = object : Runnable { override fun run() {
        if (dragging) return
        val now = SystemClock.uptimeMillis(); val dt = ((now - stepAt) / 1000f).coerceIn(0f, 0.034f); stepAt = now
        val k = 170f; val d = 2f * sqrt(k)          // the same spring as Settings: soft, critically damped
        var left = dt
        while (left > 0f) { val h = min(left, 0.008f); overV += (-k * over - d * overV) * h; over += overV * h; left -= h }
        if (abs(over) < 0.5f && abs(overV) < 20f) { over = 0f; overV = 0f; apply(); return }
        apply(); postOnAnimation(this)
    } }

}
