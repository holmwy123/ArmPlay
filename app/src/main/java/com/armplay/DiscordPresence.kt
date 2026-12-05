package com.armplay

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread

/**
 * Discord: shows what you're playing on your Discord profile ("Rich Presence"), through Discord's own Social SDK.
 * Off until you connect (Settings > Discord): Discord opens once to ask "Allow ArmPlay to show your activity?".
 * Only the game, how long you've played and (for games ArmPlay can read) a detail line are sent; nothing else.
 * No server of ours is involved: Discord's servers carry it to your friends.
 *
 * Lives in ArmPlay's main process. The built-in emulator (its own :game process) sends its detail lines here by a
 * broadcast (DETAILS). Every call to the SDK happens on one thread, which also runs the SDK's callbacks.
 */
object DiscordPresence {
    const val APP_ID = 1578497346033950852L          // ArmPlay's Discord application (discord.com/developers)
    const val DETAILS = "com.armplay.DISCORD_DETAILS"
    const val PAUSE = "com.armplay.DISCORD_PAUSE"          // the built-in emulator paused (its menu, Home) or carried on: extra "paused"

    // status from the SDK (discordpp::Client::Status): 0 disconnected, 1 connecting, 2 connected, 3 ready, 4 reconnecting
    @Volatile var status = 0; private set
    @Volatile var lastError: String? = null; private set

    private val p get() = Prefs.p
    var enabled: Boolean          // "Show what I'm playing"
        get() = p.getBoolean("discord:on", true)
        set(v) { p.edit().putBoolean("discord:on", v).apply(); if (v) refreshNow() else post { nClear() } }
    var details: Boolean          // "Show game details"
        get() = p.getBoolean("discord:details", true)
        set(v) { p.edit().putBoolean("discord:details", v).apply(); refreshNow() }
    // the sign-in Discord gives back (it changes every time it's used) is kept in its own small file, not in Prefs: the game runs in its
    // own process with its own copy of Prefs, and when it saved anything it wrote that whole older copy back, putting an old sign-in
    // over the new one. Discord then refused the old one and ArmPlay showed "Not connected"
    private val tokenFile get() = java.io.File(App.ctx.filesDir, "discord.token")
    private fun readTok(): Pair<String, String> = try {
        val f = tokenFile
        if (f.exists()) f.readLines().let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
        else (p.getString("discord:refresh", "") ?: "").let { old -> if (old.isNotEmpty()) { writeTok(old, p.getString("discord:user", "") ?: ""); p.edit().remove("discord:refresh").apply() }; old to (p.getString("discord:user", "") ?: "") }
    } catch (_: Exception) { "" to "" }
    @Synchronized private fun writeTok(refresh: String, user: String) = try {
        val t = java.io.File(tokenFile.path + ".tmp"); t.writeText(refresh + "\n" + user); t.renameTo(tokenFile); Unit
    } catch (_: Exception) { }
    val linked get() = readTok().first.isNotEmpty()
    val userName get() = readTok().second
    fun label(): String = when { !linked -> "Not connected"; status == 3 -> "Connected"; else -> "Connecting…" }

    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private var loaded = false
    private fun post(r: () -> Unit) { h?.post { try { r() } catch (_: Throwable) { } } }

    // what's playing (set from the session; detail lines come from the game)
    private var game: Game? = null; private var startMs = 0L; private var detail: String? = null; private var detailState: String? = null

    /** at ArmPlay's start (the SDK needs an Activity once, to load itself). Connects again by itself if you linked before */
    fun init(act: Activity) {
        if (loaded) return
        try {
            com.discord.socialsdk.DiscordSocialSdkInit.setEngineActivity(act)
            System.loadLibrary("armplaydiscord")
            loaded = true
        } catch (t: Throwable) { lastError = "Discord couldn't load: ${t.message}"; return }
        thread = HandlerThread("discord").apply { start() }
        h = Handler(thread!!.looper)
        post { nInit(APP_ID) }
        h?.post(pump)
        // the built-in emulator's detail lines (track, lap, place)
        try {
            act.applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    detail = i.getStringExtra("details"); detailState = i.getStringExtra("state"); refreshNow()
                }
            }, IntentFilter(DETAILS), Context.RECEIVER_NOT_EXPORTED)
            act.applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    if (i.getBooleanExtra("paused", false)) stopped(true) else game?.let { playing(it) }
                }
            }, IntentFilter(PAUSE), Context.RECEIVER_NOT_EXPORTED)
        } catch (_: Exception) { }
        val refresh = readTok().first
        if (refresh.isNotEmpty()) post { nRefresh(refresh) }
    }
    private val pump = object : Runnable { override fun run() { try { nRunCallbacks() } catch (_: Throwable) { }; h?.postDelayed(this, 100) } }

    /** Settings > Discord > Connect: Discord opens to ask; the answer comes back by itself */
    fun connect() { lastError = null; post { nAuthorize() } }
    /** Settings > Discord > Disconnect: forgets the link (Discord's Authorized Apps can remove ArmPlay too) */
    fun disconnect() {
        try { tokenFile.delete() } catch (_: Exception) { }; p.edit().remove("discord:refresh").remove("discord:user").apply()
        status = 0
        post { nDisconnect() }
    }

    // paused: you went Home and the game waits in the background. Discord's timer can't be paused, so while paused it stays at 0:00
    // (with "Paused"), and on your return it starts from how long you'd played before, not from 0
    private var isPaused = false; private var playedMs = 0L
    private val giveUp = Runnable { if (isPaused) { isPaused = false; game = null; detail = null; detailState = null; try { nClear() } catch (_: Throwable) { } } }

    /** a game started (any game ArmPlay opens), or the paused one was picked up again */
    fun playing(g: Game) {
        h?.removeCallbacks(giveUp)
        if (isPaused && game?.id == g.id) { isPaused = false; startMs = System.currentTimeMillis() - playedMs; refreshNow(); return }
        if (game?.id == g.id) { refreshNow(); return }          // (already playing it: the timer carries on)
        isPaused = false
        game = g; startMs = System.currentTimeMillis(); detail = null; detailState = null
        refreshNow()
    }
    /** back in ArmPlay. paused: with the Home button, the game still open behind (it shows as paused; after 30 minutes, as nothing).
     *  Otherwise the game was closed: nothing playing */
    fun stopped(paused: Boolean = false) {
        h?.removeCallbacks(giveUp)
        if (paused && game != null && !isPaused) {
            isPaused = true; playedMs = System.currentTimeMillis() - startMs
            refreshNow(); h?.postDelayed(giveUp, 30 * 60_000L); return
        }
        isPaused = false; game = null; detail = null; detailState = null; post { nClear() }
    }
    /** the paused game was closed while you were in ArmPlay */
    fun closed() { if (isPaused) stopped() }

    private var lastSent = 0L
    private var loggedFor: String? = null
    private var logLeft = 0
    private var statusLogs = 0
    private fun log(s: String) { try { CrashLog.note(App.ctx, "Discord: $s") } catch (_: Throwable) { } }
    private val later = Runnable { send() }
    // Discord takes an update about every 15 seconds: changes close together are sent together
    private fun refreshNow() {
        val hh = h ?: return
        hh.removeCallbacks(later)
        val wait = (lastSent + 15_000L - System.currentTimeMillis()).coerceAtLeast(0L)          // (Discord drops updates closer than about 15 s)
        hh.postDelayed(later, wait)
    }
    private fun send() {
        val g = game
        if (!linked || !enabled || g == null) { try { nClear() } catch (_: Throwable) { }; return }
        lastSent = System.currentTimeMillis()
        // (looking into the timer: every update sent goes in Settings > Party > Party log, the first 12 per game)
        if (g.id != loggedFor) { loggedFor = g.id; logLeft = 12 }
        if (logLeft-- > 0) log("sent ${g.name} (started ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(startMs))})")
        val console = Systems.byId(g.system)?.name ?: ""
        val d = if (details) detail else null
        val st = if (isPaused) "Paused" else if (details) detailState else null          // (how long you've played: Discord's own timer, from the start time)
        try {
            nSetActivity(g.name, d ?: (if (console.isNotEmpty()) console else null), st, if (isPaused) -System.currentTimeMillis() else startMs,          // (paused: the timer stays at 0:00)
               
                picture(g), if (console.isNotEmpty()) "$console · via ArmPlay" else "via ArmPlay")
        } catch (_: Throwable) { }
    }

    // the box art's link, only if it's really there (a wrong link shows as Discord's grey "?"; no link shows ArmPlay's icon instead).
    // Checked once per game (on this thread, which may use the network)
    private val pics = HashMap<String, String>()
    private fun picture(g: Game): String {
        pics[g.id]?.let { return it }
        fun there(url: String) = try {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.requestMethod = "HEAD"; c.connectTimeout = 4000; c.readTimeout = 4000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "ArmPlay/1.0")
            val code = c.responseCode; c.disconnect(); code == 200
        } catch (_: Exception) { false }
        // the square art (box art is cut off by Discord's square frame); without it, ArmPlay's icon (no link sent)
        val found = Art.squareArtUrl(g)?.takeIf { there(it) } ?: ""
        return found.also { pics[g.id] = it }
    }

    // ---------- from the native side (on the discord thread) ----------
    @JvmStatic fun onStatus(s: Int) {
        if (statusLogs++ < 30) log("connection " + (listOf("disconnected", "connecting", "connected", "ready", "reconnecting", "disconnecting", "HTTP wait").getOrNull(s) ?: "$s"))
        status = s; if (s == 3) refreshNow()
    }
    @JvmStatic fun onTokens(access: String, refresh: String, expiresIn: Int) {
        if (refresh.isNotEmpty()) writeTok(refresh, readTok().second)
    }
    @JvmStatic fun onLog(msg: String) { if (logLeft > 0) log(msg) }
    @JvmStatic fun onUser(name: String) { readTok().first.let { r -> if (r.isNotEmpty()) writeTok(r, name) } }
    @JvmStatic fun onError(msg: String) {
        lastError = msg
        try { CrashLog.note(App.ctx, "Discord: $msg") } catch (_: Throwable) { }
        // a refresh token Discord no longer accepts (you removed ArmPlay in Discord, say): the link is forgotten
        if (msg.startsWith("sign-in") && linked) { try { tokenFile.delete() } catch (_: Exception) { }; p.edit().remove("discord:refresh").apply(); status = 0 }
    }

    @JvmStatic private external fun nInit(appId: Long)
    @JvmStatic private external fun nAuthorize()
    @JvmStatic private external fun nRefresh(refresh: String)
    @JvmStatic private external fun nDisconnect()
    @JvmStatic private external fun nSetActivity(name: String, details: String?, state: String?, startMs: Long, image: String, imageText: String)
    @JvmStatic private external fun nClear()
    @JvmStatic private external fun nRunCallbacks()
}
