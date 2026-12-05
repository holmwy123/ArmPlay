package com.armplay

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Play sessions: when you start a game ArmPlay notes the time, battery and achievements; when you come back it saves
 * how long you played, the battery used, the phone's peak temperature and the achievements you unlocked
 * (shown on the game's page). The "live" session sits in Prefs so the Home-button helper can watch it while you play.
 */
object Sessions {
    class S(val start: Long, val minutes: Int, val battery: Int, val peakTemp: Float, val ach: Int, val device: String, val fps: Float,
            val place: String = "", val lat: Double = 0.0, val lon: Double = 0.0)

    fun list(g: Game): List<S> = try {
        val a = JSONArray(Prefs.p.getString("sess:${g.id}", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            S(o.optLong("t"), o.optInt("m"), o.optInt("b", -1), o.optDouble("temp", -1.0).toFloat(), o.optInt("a", -1),
              o.optString("d"), o.optDouble("fps", -1.0).toFloat(), o.optString("pl", ""), o.optDouble("la", 0.0), o.optDouble("lo", 0.0))
        }
    } catch (_: Exception) { emptyList() }

    private fun add(id: String, s: S) {
        val old = try { JSONArray(Prefs.p.getString("sess:$id", "[]")) } catch (_: Exception) { JSONArray() }
        val out = JSONArray()
        out.put(JSONObject().put("t", s.start).put("m", s.minutes).put("b", s.battery).put("temp", s.peakTemp.toDouble())
            .put("a", s.ach).put("d", s.device).put("fps", s.fps.toDouble())
            .apply { if (s.place.isNotEmpty()) put("pl", s.place).put("la", s.lat).put("lo", s.lon) })
        for (i in 0 until min(old.length(), 29)) out.put(old.get(i))       // the last 30
        Prefs.p.edit().putString("sess:$id", out.toString()).apply()
    }

    // ---------------------------------------------------------------- the session being played now
    fun begin(ctx: Context, g: Game, pkg: String?, display: Int = 0) {
        DiscordPresence.playing(g)          // (Discord: "Playing ..." on your profile, if you connected it)
        val bat = battery(ctx)
        Prefs.p.edit().putString("live:id", g.id).putLong("live:start", System.currentTimeMillis())
            .putString("live:name", g.name).putInt("live:display", display)
            .putString("live:pkg", pkg ?: "").putInt("live:bat", bat.first).putFloat("live:peak", bat.second)
            .putInt("live:ach", -1).putString("live:raGame", if (Retro.supports(g)) g.name else "").remove("live:place").apply()
        // where you are (only if you switched "Where you play" on)
        Places.capture(ctx) { name, lat, lon ->
            if (Prefs.p.getString("live:id", null) == g.id)
                Prefs.p.edit().putString("live:place", name).putFloat("live:lat", lat.toFloat()).putFloat("live:lon", lon.toFloat()).apply()
        }
        // achievements before you play (fetched fresh, as you might have unlocked some elsewhere)
        if (Retro.ready() && Retro.supports(g)) Retro.refresh(g) { p ->
            if (p != null && Prefs.p.getString("live:id", null) == g.id) Prefs.p.edit().putInt("live:ach", p.got).apply()
        }
    }
    fun liveId(): String? = Prefs.p.getString("live:id", null)

    /** back in ArmPlay: save the session (if it lasted at least a minute). Returns the minutes played. */
    fun end(ctx: Context, g: Game?, paused: Boolean = false, done: () -> Unit): Int {
        val id = liveId() ?: return 0
        DiscordPresence.stopped(paused)          // (paused: you went Home and the game waits behind ArmPlay)
        val start = Prefs.p.getLong("live:start", 0); val pkg = Prefs.p.getString("live:pkg", "") ?: ""
        val bat0 = Prefs.p.getInt("live:bat", -1); var peak = Prefs.p.getFloat("live:peak", -1f); val ach0 = Prefs.p.getInt("live:ach", -1)
        Prefs.p.edit().remove("live:id").apply()
        val now = System.currentTimeMillis()
        var ms = now - start
        if (pkg.isNotEmpty()) { val fg = Usage.foreground(ctx, pkg, start, now); if (fg >= 0) ms = min(ms, max(fg, 0)) }   // only the time it was on screen
        if (g == null || g.id != id || ms < 60_000 || ms > 24 * 3_600_000L) return 0
        val mins = (ms / 60_000).toInt()
        val bat = battery(ctx); peak = max(peak, bat.second)
        val used = if (bat0 >= 0 && bat.first >= 0 && !bat.third) max(0, bat0 - bat.first) else -1
        val fps = Perf.avg(id)
        val place = Prefs.p.getString("live:place", "") ?: ""
        val lat = Prefs.p.getFloat("live:lat", 0f).toDouble(); val lon = Prefs.p.getFloat("live:lon", 0f).toDouble()
        fun save(ach: Int) { add(id, S(start, mins, used, peak, ach, deviceName(ctx), fps, place, lat, lon)); done() }
        if (Retro.ready() && Retro.supports(g)) Retro.refresh(g) { p -> save(if (p != null && ach0 >= 0) max(0, p.got - ach0) else -1) }
        else save(-1)
        return mins
    }

    /** battery level, temperature (°C) and whether it's charging */
    fun battery(ctx: Context): Triple<Int, Float, Boolean> = try {
        val i: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1; val sc = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val t = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -10) ?: -10) / 10f
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, 0) ?: 0
        Triple(if (lvl >= 0) lvl * 100 / max(1, sc) else -1, t, st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
    } catch (_: Exception) { Triple(-1, -1f, false) }

    /** the name you gave the phone (Settings > About), else its maker and model */
    fun deviceName(ctx: Context): String =
        (try { android.provider.Settings.Global.getString(ctx.contentResolver, "device_name") } catch (_: Exception) { null })
            ?.takeIf { it.isNotBlank() }
            ?: (android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + android.os.Build.MODEL)
}

/**
 * Runs inside the Home-button helper (which stays on while you play): every 20 seconds during a session it notes the
 * phone's temperature, and when you unlock a RetroAchievement it pops up a small banner over the game.
 */
class SessionWatch(private val ctx: Context) {
    private val ui = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private var seenFor: String? = null
    private val seen = HashSet<Int>()
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            val id = Sessions.liveId()
            if (id != null) {
                val t = Sessions.battery(ctx).second
                if (t > Prefs.p.getFloat("live:peak", -1f)) Prefs.p.edit().putFloat("live:peak", t).apply()
                if (Prefs.achPopups && Retro.ready() && (Prefs.p.getString("live:raGame", "") ?: "").isNotEmpty()) poll(id)
            } else seenFor = null
            ui.postDelayed(this, 30_000)          // light: a temperature reading (and achievements, if on) twice a minute
        }
    }
    fun start() { if (!running) { running = true; ui.postDelayed(tick, 5_000) } }
    fun stop() { running = false; ui.removeCallbacks(tick); hide() }

    /** your latest unlocks on RetroAchievements; anything new since the session started gets a banner */
    private fun poll(id: String) {
        val first = seenFor != id
        net.execute {
            val arr = (try {
                val u = "https://retroachievements.org/API/API_GetUserRecentAchievements.php?u=${enc(Prefs.raUser)}&m=30&y=${enc(Prefs.raKey)}"
                val c = URL(u).openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 10000
                JSONArray(c.inputStream.use { String(it.readBytes()) })
            } catch (_: Exception) { null }) ?: return@execute
            val fresh = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i); val aid = o.optInt("AchievementID")
                if (first) seen.add(aid) else if (seen.add(aid)) fresh.add(o)
            }
            ui.post { seenFor = id }
            for (o in fresh.reversed()) {
                val badge = try {
                    val b = URL("https://media.retroachievements.org" + o.optString("BadgeURL")).openStream().use { it.readBytes() }
                    BitmapFactory.decodeByteArray(b, 0, b.size)
                } catch (_: Exception) { null }
                ui.post { banner("Achievement unlocked \u2022 ${o.optInt("Points")} points", o.optString("Title"), o.optString("Description"), badge) }
                Thread.sleep(5200)
            }
        }
    }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------------------------------------------------------------- the banner
    private var view: Banner? = null
    /** a tiny notification in the top-right corner for 3.5 seconds: the app's icon, its name and one line. Never in the way */
    private var miniView: View? = null
    fun mini(app: String, text: String, icon: Bitmap?) {
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return
        miniView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        val d = ctx.resources.displayMetrics.density
        val v = object : View(ctx) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG); private val r = RectF()
            private val t0 = SystemClock.uptimeMillis()
            override fun onDraw(cv: Canvas) {
                val k = ((SystemClock.uptimeMillis() - t0) / 200f).coerceIn(0f, 1f); if (k < 1f) postInvalidateOnAnimation()
                val w = width.toFloat(); val h = 38 * d; val x0 = (1f - k) * 30 * d
                p.alpha = 255; p.color = 0xE61C1F27.toInt(); p.alpha = (0xE6 * k).toInt()
                r.set(x0 + 4 * d, 4 * d, x0 + w - 4 * d, 4 * d + h); cv.drawRoundRect(r, h / 2, h / 2, p)
                var tx = x0 + 18 * d
                if (icon != null) { r.set(x0 + 12 * d, 4 * d + 7 * d, x0 + 36 * d, 4 * d + 31 * d); p.alpha = (255 * k).toInt(); cv.drawBitmap(icon, null, r, p); tx = x0 + 44 * d }
                p.typeface = Typeface.create(Typeface.SANS_SERIF, 700, false); p.textSize = 11.5f * d; p.color = Color.WHITE; p.alpha = (255 * k).toInt()
                val head = "$app  "; cv.drawText(head, tx, 4 * d + 24 * d, p)
                val hw = p.measureText(head)
                p.typeface = Typeface.DEFAULT; p.color = 0xCCFFFFFF.toInt(); p.alpha = (0xCC * k).toInt()
                var s = text; val room = x0 + w - 18 * d - tx - hw
                if (p.measureText(s) > room) { while (s.length > 1 && p.measureText(s + "\u2026") > room) s = s.dropLast(1); s += "\u2026" }
                cv.drawText(s, tx + hw, 4 * d + 24 * d, p)
            }
        }
        val lp = WindowManager.LayoutParams((320 * d).toInt(), (46 * d).toInt(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.END; lp.x = (12 * d).toInt(); lp.y = (6 * d).toInt()
        try { wm.addView(v, lp); miniView = v } catch (_: Exception) { return }
        ui.postDelayed({ if (miniView === v) { try { wm.removeView(v) } catch (_: Exception) {}; miniView = null } }, 3500)
    }

    /** a small banner across the top of the screen for 5 seconds (over the game) */
    fun banner(kicker: String, title: String, desc: String, img: Bitmap?) {
        hide()
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return
        val v = Banner(ctx, kicker, title, desc, img)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        lp.gravity = android.view.Gravity.TOP
        lp.height = (110 * ctx.resources.displayMetrics.density).toInt()
        try { wm.addView(v, lp); view = v } catch (_: Exception) { return }
        try { Rumble.play(ctx, Rumble.Fx.CLICK, -1, true) } catch (_: Exception) {}
        ui.postDelayed({ if (view === v) hide() }, 5000)
    }
    private fun hide() {
        val v = view ?: return; view = null
        try { ctx.getSystemService(WindowManager::class.java)?.removeView(v) } catch (_: Exception) {}
    }

    private class Banner(c: Context, val kicker: String, val title: String, val desc: String, val badge: Bitmap?) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val r = RectF()
        private val t0 = SystemClock.uptimeMillis()
        private val boldTf = Typeface.create(Typeface.SANS_SERIF, 700, false)
        override fun onDraw(cv: Canvas) {
            val k = ((SystemClock.uptimeMillis() - t0) / 260f).coerceIn(0f, 1f)
            val e = 1f - (1f - k) * (1f - k)
            val bw = min(width - 32 * d, 420 * d); val bh = 72 * d
            val x = (width - bw) / 2; val y = 14 * d - (1f - e) * 40 * d
            p.alpha = 255; p.color = 0xF21C1F27.toInt(); r.set(x, y, x + bw, y + bh); cv.drawRoundRect(r, 18 * d, 18 * d, p)
            val isz = 52 * d; val ix = x + 10 * d; val iy = y + (bh - isz) / 2
            val bw0 = if (badge != null && badge.width > badge.height) isz * 1.6f else isz   // a screenshot thumbnail keeps its shape
            if (badge != null) { r.set(ix, iy, ix + bw0, iy + isz); cv.drawBitmap(badge, null, r, p) }
            else { p.color = 0x337C5CFF; r.set(ix, iy, ix + isz, iy + isz); cv.drawRoundRect(r, 10 * d, 10 * d, p) }
            val tx = ix + bw0 + 12 * d; val tw = x + bw - tx - 12 * d
            p.typeface = Typeface.DEFAULT; p.textSize = 11.5f * d; p.color = 0xFFC9BEFF.toInt()
            cv.drawText(fit(kicker, tw), tx, y + 22 * d, p)
            p.typeface = boldTf; p.textSize = 15 * d; p.color = Color.WHITE
            cv.drawText(fit(title, tw), tx, y + 42 * d, p)
            p.typeface = Typeface.DEFAULT; p.textSize = 12 * d; p.color = 0xB3FFFFFF.toInt()
            cv.drawText(fit(desc, tw), tx, y + 60 * d, p)
            if (k < 1f) postInvalidateOnAnimation()
        }
        private fun fit(s: String, w: Float): String {
            if (p.measureText(s) <= w) return s
            var n = s.length; while (n > 1 && p.measureText(s.substring(0, n) + "…") > w) n--
            return s.substring(0, n) + "…"
        }
    }
}
