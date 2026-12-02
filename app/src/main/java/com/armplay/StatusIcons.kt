package com.armplay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.BatteryManager
import android.provider.Settings
import android.view.InputDevice

/**
 * The status icons, like the phone's own (right to left): battery | Wi-Fi | signal + 5G/4G (or a plane in airplane
 * mode) | the controller and its battery. Drawn the same on Home and in the quick menu over a game.
 */
object StatusIcons {
    class Status {
        var battery = -1; var charging = false
        var wifi = -1                     // 0..3, -1 = not on Wi-Fi
        var cell = -1                     // 0..4, -1 = no SIM / no signal
        var cellType = ""                 // "5G", "4G"...
        var airplane = false
        var pad = -1; var padCharging = false
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.SANS_SERIF, 700, false) }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.SANS_SERIF, 600, false) }
    private val path = Path(); private val rf = RectF()
    private const val DIM = 0x59FFFFFF

    /** draws the row ending at `right`, centred on cy; u = 1/360 of the screen's short side. Returns where it starts (left x) */
    fun drawRow(c: Canvas, right: Float, cy: Float, u: Float, s: Status, alpha: Int = 255): Float {
        var rx = right
        val by = cy + 5.5f * u
        if (s.battery >= 0) { rx -= batW(u); battery(c, rx, cy, u, s.battery, s.charging, alpha); rx -= 7 * u }
        if (s.wifi >= 0) { val r = 10.5f * u; val hw = r * 0.71f; wifi(c, rx - hw, by, u, s.wifi, r, alpha); rx -= 2 * hw + 7 * u }
        if (s.airplane) { plane(c, rx - 7 * u, cy, 7 * u, alpha); rx -= 14 * u + 8 * u }
        else if (s.cell >= 0) {
            rx -= barsW(u); bars(c, rx, by, u, s.cell, alpha)
            if (s.cellType.isNotEmpty()) {          // small and raised, partly over the short bars (like the phone's "LTE")
                small.textSize = 8.5f * u; small.textAlign = Paint.Align.RIGHT; small.color = Color.WHITE; small.alpha = alpha
                c.drawText(s.cellType, rx + 5 * u, cy - 1.8f * u, small); rx -= maxOf(0f, small.measureText(s.cellType) - 5 * u)
                small.textAlign = Paint.Align.LEFT
            }
            rx -= 8 * u
        }
        if (s.pad >= 0) {
            rx -= batW(u); battery(c, rx, cy, u, s.pad, s.padCharging, alpha); rx -= 3.5f * u
            rx -= 16 * u; pad(c, rx + 8 * u, cy, u, alpha); rx -= 9 * u
        }
        return rx
    }

    fun batW(u: Float) = 27.4f * u
    /** grey body, the level filled in, the number inside; red when low, green while charging */
    fun battery(c: Canvas, x: Float, cy: Float, u: Float, pct: Int, chg: Boolean, alpha: Int = 255) {
        val w = 25 * u; val h = 12.5f * u; val r = 4 * u; val top = cy - h / 2; val bot = cy + h / 2
        rf.set(x, top, x + w, bot)
        fill.color = DIM; fill.alpha = 0x59 * alpha / 255; c.drawRoundRect(rf, r, r, fill)
        c.drawRoundRect(x + w + 0.9f * u, cy - h * 0.2f, x + w + 2.4f * u, cy + h * 0.2f, 0.8f * u, 0.8f * u, fill)
        val col = if (pct <= 20 && !chg) 0xFFFF453A.toInt() else if (chg) 0xFF34C759.toInt() else Color.WHITE
        val fw = w * pct.coerceIn(0, 100) / 100f
        c.save(); c.clipRect(x, top, x + fw, bot); fill.color = col; fill.alpha = alpha; c.drawRoundRect(rf, r, r, fill); c.restore()
        text.textSize = 9.5f * u; text.textAlign = Paint.Align.CENTER
        val s = pct.toString(); val ty = cy + 3.4f * u
        if (col == Color.WHITE) {   // dark on the white part, white on the grey part
            text.color = 0xFF101218.toInt(); text.alpha = alpha; c.save(); c.clipRect(x, top, x + fw, bot); c.drawText(s, x + w / 2, ty, text); c.restore()
            text.color = Color.WHITE; text.alpha = alpha; c.save(); c.clipRect(x + fw, top, x + w, bot); c.drawText(s, x + w / 2, ty, text); c.restore()
        } else { text.color = Color.WHITE; text.alpha = alpha; c.drawText(s, x + w / 2, ty, text) }
        text.textAlign = Paint.Align.LEFT
    }

    /** Wi-Fi: a fan in three parts. Every corner is rounded the same (a thin round-joined outline), and the gaps
        between the parts are the same as between the signal bars. (cx, by) = the bottom point, r = radius */
    fun wifi(c: Canvas, cx: Float, by: Float, u: Float, level: Int, r: Float, alpha: Int = 255) {
        val gap = barGap(u); val t = (r - 2 * gap) / 3f
        val round = 0.9f * u; val inset = round / 2            // shrink each part by half the outline, so the outline adds it back
        val start = 225f; val sweep = 90f
        edge.strokeWidth = round
        for (k in 0..2) {
            val r0 = k * (t + gap); val outer = r0 + t
            val ro = outer - inset; val ri = if (k == 0) 0f else r0 + inset
            // the angles shrink a touch too, so the straight sides also sit inside by half the outline
            val da = Math.toDegrees((inset / maxOf(ro, 0.1f)).toDouble()).toFloat()
            path.reset()
            rf.set(cx - ro, by - ro, cx + ro, by + ro); path.arcTo(rf, start + da, sweep - 2 * da, true)
            if (ri <= 0f) path.lineTo(cx, by - inset * 1.41f)
            else {
                val dai = Math.toDegrees((inset / ri).toDouble()).toFloat()
                rf.set(cx - ri, by - ri, cx + ri, by + ri); path.arcTo(rf, start + sweep - dai, -(sweep - 2 * dai), false)
            }
            path.close()
            val col = if (level >= k + 1) Color.WHITE else DIM
            fill.color = col; edge.color = col
            if (col == Color.WHITE) { fill.alpha = alpha; edge.alpha = alpha } else { fill.alpha = 0x59 * alpha / 255; edge.alpha = 0x59 * alpha / 255 }
            c.drawPath(path, fill); c.drawPath(path, edge)
        }
    }

    fun barGap(u: Float) = 1.4f * u
    fun barsW(u: Float) = 4 * 2.6f * u + 3 * barGap(u)
    /** mobile signal: four bars, lit up to the level (0..4); (x, by) = bottom-left */
    fun bars(c: Canvas, x: Float, by: Float, u: Float, level: Int, alpha: Int = 255) {
        val bw = 2.6f * u; val gap = barGap(u)
        for (i in 0 until 4) {
            val h = (3.6f + i * 2.4f) * u
            if (i < level) { fill.color = Color.WHITE; fill.alpha = alpha } else { fill.color = DIM; fill.alpha = 0x59 * alpha / 255 }
            rf.set(x + i * (bw + gap), by - h, x + i * (bw + gap) + bw, by); c.drawRoundRect(rf, 0.8f * u, 0.8f * u, fill)
        }
    }

    /** airplane mode: a small plane pointing up, in place of the signal */
    fun plane(c: Canvas, cx: Float, cy: Float, s: Float, alpha: Int = 255) {
        fill.color = Color.WHITE; fill.alpha = alpha
        path.reset()
        path.moveTo(cx, cy - s)                                    // nose
        path.lineTo(cx + s * 0.13f, cy - s * 0.82f); path.lineTo(cx + s * 0.13f, cy - s * 0.25f)
        path.lineTo(cx + s * 0.95f, cy + s * 0.22f); path.lineTo(cx + s * 0.95f, cy + s * 0.42f)   // right wing
        path.lineTo(cx + s * 0.13f, cy + s * 0.18f); path.lineTo(cx + s * 0.13f, cy + s * 0.68f)
        path.lineTo(cx + s * 0.38f, cy + s * 0.88f); path.lineTo(cx + s * 0.38f, cy + s); path.lineTo(cx, cy + s * 0.9f)   // tail
        path.lineTo(cx - s * 0.38f, cy + s); path.lineTo(cx - s * 0.38f, cy + s * 0.88f); path.lineTo(cx - s * 0.13f, cy + s * 0.68f)
        path.lineTo(cx - s * 0.13f, cy + s * 0.18f); path.lineTo(cx - s * 0.95f, cy + s * 0.42f); path.lineTo(cx - s * 0.95f, cy + s * 0.22f)
        path.lineTo(cx - s * 0.13f, cy - s * 0.25f); path.lineTo(cx - s * 0.13f, cy - s * 0.82f); path.close()
        edge.color = Color.WHITE; edge.alpha = alpha; edge.strokeWidth = s * 0.12f
        c.drawPath(path, fill); c.drawPath(path, edge)
    }

    /** a small controller: a rounded rectangle with a D-pad and two buttons (like WinPlay's icon) */
    fun pad(c: Canvas, cx: Float, cy: Float, u: Float, alpha: Int = 255) {
        fill.color = Color.WHITE; fill.alpha = alpha
        rf.set(cx - 8 * u, cy - 5 * u, cx + 8 * u, cy + 5 * u); c.drawRoundRect(rf, 3.6f * u, 3.6f * u, fill)
        c.save()
        // the cut-outs: cleared through the white so whatever is behind shows (works on any background)
        fill.color = Color.BLACK; fill.alpha = 255; fill.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT)
        val t = 0.65f * u; val l = 2.1f * u; val px = cx - 3.7f * u
        c.drawRect(px - l, cy - t, px + l, cy + t, fill); c.drawRect(px - t, cy - l, px + t, cy + l, fill)
        c.drawCircle(cx + 2.6f * u, cy + 0.9f * u, 1.05f * u, fill); c.drawCircle(cx + 4.6f * u, cy - 1.1f * u, 1.05f * u, fill)
        fill.xfermode = null
        c.restore()
    }

    fun airplaneOn(ctx: Context) = try { Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 } catch (_: Exception) { false }

    /** everything for the row, read now (the quick menu uses this; Home keeps its own live listeners) */
    fun read(ctx: Context, lastPad: Int = -1): Status {
        val s = Status()
        try {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            s.battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY); s.charging = bm.isCharging
        } catch (_: Exception) {}
        s.airplane = airplaneOn(ctx)
        try {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
            val wifiNet = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
            if (wifiNet != null) {
                val rssi = cm.getNetworkCapabilities(wifiNet)?.signalStrength ?: android.net.NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED
                s.wifi = if (rssi == android.net.NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) 3 else {
                    val wm = ctx.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                    val mx = wm.maxSignalLevel.coerceAtLeast(1)
                    ((wm.calculateSignalLevel(rssi) * 3 + mx / 2) / mx).coerceIn(0, 3)
                }
            }
        } catch (_: Exception) {}
        try {
            val tm = ctx.getSystemService(android.telephony.TelephonyManager::class.java)
            if (tm.simState == android.telephony.TelephonyManager.SIM_STATE_READY) {
                s.cell = tm.signalStrength?.level ?: -1
                s.cellType = try {
                    when (tm.dataNetworkType) {
                        android.telephony.TelephonyManager.NETWORK_TYPE_NR -> "5G"
                        android.telephony.TelephonyManager.NETWORK_TYPE_LTE -> "4G"
                        android.telephony.TelephonyManager.NETWORK_TYPE_UNKNOWN -> ""
                        else -> "3G"
                    }
                } catch (_: SecurityException) { "" }
            }
        } catch (_: Exception) {}
        try {
            val ids = (listOf(lastPad) + InputDevice.getDeviceIds().toList()).distinct()
            for (id in ids) {
                val d = InputDevice.getDevice(id) ?: continue
                if ((d.sources and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) continue
                val b = d.batteryState; if (!b.isPresent || b.capacity.isNaN() || b.capacity < 0f) continue
                s.pad = (b.capacity * 100).toInt().coerceIn(0, 100); s.padCharging = b.status == android.hardware.BatteryState.STATUS_CHARGING
                break
            }
        } catch (_: Exception) {}
        if (s.pad < 0) s.pad = Bt.padBattery(ctx)           // as the Bluetooth settings show it
        return s
    }
}
