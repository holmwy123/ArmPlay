package com.armplay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Looks at ArmPlay's GitHub releases now and then. When a newer version is out, a yellow dot shows on the gear and on
 * Settings > Phone > App update; tapping that downloads the APK (checked against the SHA-256 GitHub lists) and hands it to
 * Android's installer, which asks you to confirm. Android only accepts it if it is signed with the same key as the
 * ArmPlay you have, so a builds from anyone else can never replace yours.
 */
object Updates {
    private const val API = "https://api.github.com/repos/holmwy123/armplay/releases/latest"
    private const val EVERY_MS = 6L * 3600 * 1000          // the same rhythm as WinPlay: at start-up, then every 6 hours while it is open

    @Volatile var tag: String? = null            // a newer version than this one, e.g. "1.13" (null = none known)
    @Volatile private var url: String? = null
    @Volatile private var digest: String? = null
    @Volatile private var checked = false
    @Volatile var busy: String = ""              // "Checking…", "Downloading 40%", ...
    var onChange: (() -> Unit)? = null
    var say: ((String) -> Unit)? = null

    fun available() = tag != null
    fun label(): String = when {
        busy.isNotEmpty() -> busy
        tag != null -> "ArmPlay $tag is ready: tap to install"
        checked -> "Up to date (${current(App.ctx)})"
        else -> "Tap to check"
    }

    fun current(ctx: Context): String = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

    private fun parts(v: String): List<Int> = v.trim().trimStart('v', 'V').split('.', '-').mapNotNull { it.toIntOrNull() }
    private fun newer(a: String, b: String): Boolean {            // is a newer than b?
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) { val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }; if (p != q) return p > q }
        return false
    }

    /** remembered from the last look, so the dot shows straight away (and goes once you've installed it) */
    fun init(ctx: Context) {
        App.ctx = ctx.applicationContext
        val t = Prefs.p.getString("updTag", null)
        if (t != null && newer(t, current(ctx))) {
            tag = t; url = Prefs.p.getString("updUrl", null); digest = Prefs.p.getString("updDigest", null)
        } else if (t != null) Prefs.p.edit().remove("updTag").remove("updUrl").remove("updDigest").apply()
        checked = Prefs.p.getLong("updLast", 0) > 0
    }

    /** look if the last look was long enough ago: at start-up (an hour apart at the most), and when you come back after 6 hours */
    fun checkIfDue(ctx: Context, gap: Long = EVERY_MS) { if (System.currentTimeMillis() - Prefs.p.getLong("updLast", 0) > gap) check(ctx, false) }

    fun check(ctx: Context, manual: Boolean) {
        if (busy.isNotEmpty()) return
        busy = "Checking…"; onChange?.invoke()
        Thread {
            var msg: String? = null
            try {
                val c = (URL(API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000; readTimeout = 12000
                    setRequestProperty("Accept", "application/vnd.github+json"); setRequestProperty("User-Agent", "ArmPlay-updater")
                }
                if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val t = j.getString("tag_name").trimStart('v', 'V')
                var u: String? = null; var d: String? = null
                val assets = j.optJSONArray("assets")
                if (assets != null) for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk", true)) { u = a.optString("browser_download_url"); d = a.optString("digest").takeIf { it.startsWith("sha256:") }; break }
                }
                Prefs.p.edit().putLong("updLast", System.currentTimeMillis()).apply()
                checked = true
                if (newer(t, current(ctx))) {
                    if (u.isNullOrEmpty()) msg = "ArmPlay $t is out, but its APK isn’t attached yet"
                    else {
                        tag = t; url = u; digest = d
                        Prefs.p.edit().putString("updTag", t).putString("updUrl", u).putString("updDigest", d).apply()
                        msg = "ArmPlay $t is ready: Settings > Phone > App update"
                    }
                } else {
                    tag = null; Prefs.p.edit().remove("updTag").remove("updUrl").remove("updDigest").apply()
                    msg = "ArmPlay is up to date"
                }
            } catch (e: Exception) { msg = "Couldn’t check for updates" }
            busy = ""
            App.main.post { onChange?.invoke(); if (manual || tag != null && msg?.contains("ready") == true) msg?.let { say?.invoke(it) } }
        }.start()
    }

    /** the tap on Settings > Phone > App update */
    fun tap(ctx: Context) {
        if (busy.isNotEmpty()) return
        if (tag == null) { check(ctx, true); return }
        val u = url ?: return
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            say?.invoke("Allow ArmPlay to install apps, then tap again")
            try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
            return
        }
        busy = "Downloading…"; onChange?.invoke()
        val want = digest?.removePrefix("sha256:")
        Thread {
            var err: String? = null
            try {
                val f = File(ctx.cacheDir, "armplay-update.apk"); f.delete()
                val c = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000; readTimeout = 30000; setRequestProperty("User-Agent", "ArmPlay-updater")
                }
                if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
                val total = c.contentLengthLong; var got = 0L; var lastPct = -1
                val md = MessageDigest.getInstance("SHA-256")
                c.inputStream.use { i -> f.outputStream().use { o ->
                    val b = ByteArray(64 * 1024)
                    while (true) {
                        val n = i.read(b); if (n < 0) break
                        o.write(b, 0, n); md.update(b, 0, n); got += n
                        if (total > 0) { val pct = (got * 100 / total).toInt(); if (pct != lastPct && pct % 5 == 0) { lastPct = pct; busy = "Downloading $pct%"; App.main.post { onChange?.invoke() } } }
                    }
                } }
                val hex = md.digest().joinToString("") { "%02x".format(it) }
                if (want != null && !hex.equals(want, true)) { f.delete(); throw RuntimeException("the download didn’t check out") }
                if (f.length() < 1_000_000) { f.delete(); throw RuntimeException("that isn’t the app") }
                busy = "Installing…"; App.main.post { onChange?.invoke() }
                install(ctx, f)
            } catch (e: Exception) { err = "Couldn’t download the update: " + (e.message ?: "try again later"); busy = "" }
            if (err != null) App.main.post { onChange?.invoke(); say?.invoke(err) }
        }.start()
    }

    private fun install(ctx: Context, f: File) {
        val pi = ctx.packageManager.packageInstaller
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        pi.openSession(id).use { s ->
            f.inputStream().use { i -> s.openWrite("armplay.apk", 0, f.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            val it = Intent(ctx, UpdateReceiver::class.java).setAction("com.armplay.INSTALL_RESULT").setPackage(ctx.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, it, flags).intentSender)
        }
    }

    fun done(ok: Boolean, text: String?) {
        busy = ""
        App.main.post { onChange?.invoke(); if (!ok && text != null) say?.invoke(text) }
    }
}

/** Android's answer to the install: usually "ask the person", which means showing its confirm screen */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) try { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                Updates.done(true, null)
            }
            PackageInstaller.STATUS_SUCCESS -> Updates.done(true, null)
            else -> Updates.done(false, "Couldn’t install the update: " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "it isn’t signed like your ArmPlay"))
        }
    }
}

/** the application context and a main-thread handler, for the helpers above */
object App {
    lateinit var ctx: Context
    val main = android.os.Handler(android.os.Looper.getMainLooper())
}
